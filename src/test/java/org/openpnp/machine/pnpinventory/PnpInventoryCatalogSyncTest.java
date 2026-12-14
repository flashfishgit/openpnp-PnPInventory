package org.openpnp.machine.pnpinventory;

import static org.junit.jupiter.api.Assertions.*;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.openpnp.machine.reference.ReferenceMachine;
import org.openpnp.model.Configuration;
import org.openpnp.model.Part;
import com.google.gson.*;
import com.sun.net.httpserver.*;

class PnpInventoryCatalogSyncTest {
    @TempDir Path directory;
    HttpServer server;
    PnpInventoryActuator actuator;
    Part part;
    Map<String, JsonObject> records = new HashMap<>();
    Map<String, Integer> revisions = new HashMap<>();
    List<String> writes = new ArrayList<>();
    List<String> tags = new ArrayList<>();
    boolean loseCreate;
    boolean loseUpdate;
    boolean rejectPart;
    boolean conflict;
    boolean roundDimensions;
    double dimensionError;

    @BeforeEach void setup() throws Exception {
        Configuration.initialize(directory.toFile());
        ReferenceMachine machine = new ReferenceMachine();
        Configuration.get().setMachine(machine);
        org.openpnp.model.Package pkg = new org.openpnp.model.Package("0603");
        Configuration.get().addPackage(pkg);
        part = new Part("R10K");
        part.setName("10k resistor");
        part.setPackage(pkg);
        Configuration.get().addPart(part);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/", this::respond);
        server.start();
        actuator = new PnpInventoryActuator();
        actuator.setPort(server.getAddress().getPort());
        machine.addActuator(actuator);
    }

    @AfterEach void stop() { server.stop(0); }

    void respond(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath().substring(8);
        String method = exchange.getRequestMethod();
        int status = 200;
        JsonObject result = new JsonObject();
        if (!(path.startsWith("packages") || path.startsWith("parts") || path.startsWith("feeders"))) { status = 404; }
        else if (method.equals("GET")) {
            if (!records.containsKey(path)) { status = 404; }
            else { result = records.get(path); }
        }
        else {
            JsonObject body = new JsonParser().parse(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
            writes.add(method + " " + path);
            String tag = exchange.getRequestHeaders().getFirst("If-Match");
            tags.add(tag == null ? "" : tag);
            String key = method.equals("POST") ? path + "/" + body.get("id").getAsString() : path;
            if (path.equals("parts")
                    && (rejectPart || !records.containsKey("packages/" + body.get("packageId").getAsString()))) {
                status = 422;
            }
            else if (method.equals("POST") && records.containsKey(key)) { status = 409; }
            else if (method.equals("PUT") && !records.containsKey(key)) { status = 404; }
            else if (method.equals("PUT") && (conflict || !Objects.equals(tag, "\"rev:" + revisions.get(key) + "\""))) { status = 412; }
            else {
                if (method.equals("POST")) { UUID.fromString(body.get("id").getAsString()); }
                result = new JsonParser().parse(body.toString()).getAsJsonObject();
                if (method.equals("PUT")) { result.addProperty(path.endsWith("/metadata") ? "feederId" : "id", path.split("/")[1]); }
                if (roundDimensions) {
                    for (String field : new String[] {"bodyWidthMm", "bodyHeightMm", "heightMm", "defaultFeedPitchMm"}) {
                        if (result.has(field) && !result.get(field).isJsonNull()) {
                            result.addProperty(field, Math.nextUp(result.get(field).getAsDouble()) + dimensionError);
                        }
                    }
                }
                revisions.put(key, revisions.getOrDefault(key, 0) + 1);
                result.addProperty("revision", revisions.get(key));
                records.put(key, result);
                if (path.equals("feeders")) {
                    JsonObject metadata = new JsonObject();
                    metadata.addProperty("feederId", body.get("id").getAsString());
                    metadata.add("name", body.get("name"));
                    metadata.add("description", body.get("description"));
                    metadata.add("ownerUserId", JsonNull.INSTANCE);
                    metadata.addProperty("enabled", true);
                    records.put(key + "/metadata", metadata);
                    revisions.put(key + "/metadata", 1);
                }
                if (method.equals("POST") && loseCreate) { loseCreate = false;
                status = 504; }
                else if (method.equals("PUT") && loseUpdate) { loseUpdate = false;
                status = 504; }
            }
        }
        if (revisions.containsKey(path)) { exchange.getResponseHeaders().set("ETag", "\"rev:" + revisions.get(path) + "\""); }
        byte[] bytes = result.toString().getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    String partPath() throws Exception { return "parts/" + new PnpInventoryMappings(actuator).backendId("part", part.getId(), false); }

    @Test void createsThenReplacesThroughBackendUsingExactEtagAndPreservingBackendFields() throws Exception {
        actuator.syncCatalog();
        assertEquals(2, writes.size());
        String key = partPath();
        records.get(key).addProperty("notes", "Keep inventory notes");
        records.get(key).addProperty("lowStockThreshold", 25);
        part.setName("updated resistor");
        actuator.syncCatalog();
        assertEquals("updated resistor", records.get(key).get("name").getAsString());
        assertEquals("Keep inventory notes", records.get(key).get("notes").getAsString());
        assertEquals(25, records.get(key).get("lowStockThreshold").getAsInt());
        assertEquals("\"rev:1\"", tags.get(2));
        assertEquals("PUT " + key, writes.get(2));
        assertFalse(records.get(key).has("profileSettings"));
        assertFalse(records.get(key).has("sourceId"));
    }

    @Test void lostCreateResponseRecoversByGetAndSyncsCurrentConfiguration() throws Exception {
        loseCreate = true;
        assertThrows(IOException.class, actuator::syncCatalog);
        part.setName("later edit");
        actuator.syncCatalog();
        assertEquals(2, writes.size());
        assertEquals("later edit", records.get(partPath()).get("name").getAsString());
    }

    @Test void restoresPackageSkippedByLegacyJournalBeforeRetryingPart() throws Exception {
        rejectPart = true;
        assertThrows(IOException.class, actuator::syncCatalog);
        String packageId = new PnpInventoryMappings(actuator).backendId("package", "0603", false);
        String packagePath = "packages/" + packageId;
        JsonObject packageRecord = records.remove(packagePath);
        Path journal = actuator.journal("catalog-crud");
        JsonObject saved = actuator.readIntent(journal);
        JsonObject completed = saved.getAsJsonArray("items").get(0).getAsJsonObject();
        JsonObject request = new JsonParser().parse(packageRecord.toString()).getAsJsonObject();
        request.remove("revision");
        completed.add("request", request);
        completed.addProperty("method", "POST");
        completed.addProperty("path", "packages");
        saved.addProperty("index", 1);
        actuator.persistIntent(journal, saved);

        rejectPart = false;
        actuator.syncCatalog();

        assertEquals(Arrays.asList("POST packages", "POST parts", "POST packages", "POST parts"), writes);
        assertEquals(packageId, records.get(partPath()).get("packageId").getAsString());
        assertFalse(java.nio.file.Files.exists(journal));
    }

    @Test void removingLocalItemsLeavesInventoryRecordsInPlace() throws Exception {
        actuator.syncCatalog();
        String key = partPath();
        Configuration.get().removePart(part);
        Configuration.get().removePackage(part.getPackage());

        actuator.syncCatalog();

        assertEquals(2, writes.size());
        assertTrue(records.containsKey(key));
        assertEquals(2, records.size());
    }

    @Test void lostPutResponseIsVerifiedWithoutAnotherWrite() throws Exception {
        actuator.syncCatalog();
        part.setName("updated");
        loseUpdate = true;
        assertThrows(IOException.class, actuator::syncCatalog);
        actuator.syncCatalog();
        assertEquals(3, writes.size());
    }

    @Test void concurrencyConflictRetainsExactEtagAndNeverForceOverwrites() throws Exception {
        actuator.syncCatalog();
        part.setName("updated");
        conflict = true;
        assertThrows(IOException.class, actuator::syncCatalog);
        assertThrows(IOException.class, actuator::syncCatalog);
        assertEquals(tags.get(2), tags.get(3));
        assertEquals("10k resistor", records.get(partPath()).get("name").getAsString());
    }

    @Test void localMappingsSurviveRestartAndAreScopedToBackend() throws Exception {
        actuator.syncCatalog();
        PnpInventoryMappings mappings = new PnpInventoryMappings(actuator);
        String id = mappings.backendId("part", "R10K", false);
        assertEquals("R10K", mappings.localId("part", id));
        assertEquals(id, new PnpInventoryMappings(actuator).backendId("part", "R10K", false));
        actuator.setPort(actuator.getPort() + 1);
        assertNull(new PnpInventoryMappings(actuator).backendId("part", "R10K", false));
    }

    @Test void externalFeederUsesPublicCreationWithNoHardwareAddress() throws Exception {
        PnpInventoryStripFeeder feeder = new PnpInventoryStripFeeder();
        feeder.getInventoryConsumption().setInventoryActuator(actuator);
        Configuration.get().getMachine().addFeeder(feeder);
        actuator.syncCatalog();
        String id = new PnpInventoryMappings(actuator).backendId("feeder", feeder.getId(), false);
        JsonObject data = records.get("feeders/" + id);
        assertEquals("external", data.get("kind").getAsString());
        assertTrue(data.get("busId").isJsonNull());
        assertFalse(data.has("partSourceId"));
        assertFalse(data.has("containerId"));
        actuator.syncCatalog();
        assertEquals(1, writes.stream().filter(s -> s.equals("POST feeders")).count());
    }

    private void configureDimensions() {
        part.getPackage().getFootprint().setUnits(org.openpnp.model.LengthUnit.Millimeters);
        part.getPackage().getFootprint().setBodyWidth(2.5);
        part.getPackage().getFootprint().setBodyHeight(3.0000002000000006);
        part.setHeight(new org.openpnp.model.Length(0.5, org.openpnp.model.LengthUnit.Millimeters));
        roundDimensions = true;
    }

    @Test void dimensionRoundOffPassesReadbackAndAvoidsUnnecessaryUpdates() throws Exception {
        configureDimensions();
        actuator.syncCatalog();
        actuator.syncCatalog();
        assertEquals(2, writes.size());
        String id = new PnpInventoryMappings(actuator).backendId("package", "0603", false);
        assertEquals(3.000000200000001, records.get("packages/" + id).get("bodyHeightMm").getAsDouble());
        assertTrue(records.get("packages/" + id).get("defaultFeedPitchMm").isJsonNull());
    }

    @Test void roundedSavedCreateResumesWithoutDuplicatePost() throws Exception {
        configureDimensions();
        loseCreate = true;
        assertThrows(IOException.class, actuator::syncCatalog);
        actuator.syncCatalog();
        assertEquals(2, writes.size());
    }

    @Test void roundedSavedReplacementResumesWithoutRepeatingPut() throws Exception {
        configureDimensions();
        actuator.syncCatalog();
        part.setHeight(new org.openpnp.model.Length(0.6, org.openpnp.model.LengthUnit.Millimeters));
        loseUpdate = true;
        assertThrows(IOException.class, actuator::syncCatalog);
        actuator.syncCatalog();
        assertEquals(3, writes.size());
    }

    @Test void meaningfulDimensionDifferenceStillBlocksReadbackAndRetry() throws Exception {
        configureDimensions();
        dimensionError = 0.001;
        assertThrows(IOException.class, actuator::syncCatalog);
        assertThrows(IOException.class, actuator::syncCatalog);
        assertEquals(1, writes.size());
    }

    @Test void roundedDimensionDoesNotHideChangedTextOrAcceptNumericStrings() throws Exception {
        configureDimensions();
        loseCreate = true;
        assertThrows(IOException.class, actuator::syncCatalog);
        JsonObject saved = records.values().iterator().next();
        saved.addProperty("description", "Changed by another operator");
        assertThrows(IOException.class, actuator::syncCatalog);
        saved.addProperty("description", "");
        saved.addProperty("bodyHeightMm", "3.000000200000001");
        assertThrows(IOException.class, actuator::syncCatalog);
        assertEquals(1, writes.size());
    }

    @Test void legacyImportCannotBeReplayedOnReducedBackend() throws Exception {
        actuator.persistIntent(actuator.journal("catalog-sync"), new JsonObject());
        assertThrows(IOException.class, actuator::syncCatalog);
        assertTrue(writes.isEmpty());
    }
}
