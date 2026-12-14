package org.openpnp.machine.pnpinventory;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.io.IOException;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.openpnp.machine.reference.ReferenceMachine;
import org.openpnp.model.Configuration;
import org.openpnp.model.Job;
import org.openpnp.model.Part;
import org.openpnp.spi.Nozzle;
import org.openpnp.spi.Head;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

class PnpInventoryIntegrationTest {
    @TempDir Path directory;
    HttpServer server;
    PnpInventoryActuator actuator;
    ReferenceMachine machine;
    List<JsonObject> feeds = new ArrayList<>();
    List<JsonObject> adjustments = new ArrayList<>();
    List<String> routes = new ArrayList<>();
    String state = "succeeded";
    boolean loseFeed;
    boolean loseAdjustment;
    boolean forgetOperation;
    boolean rejectAdjustment;
    boolean empty;
    int operationConflicts;
    String conflictCode = "DUPLICATE_OPERATION_ID";
    int denyFeedStatus;
    int debitCount;
    java.util.Set<String> debits = new java.util.HashSet<>();

    @BeforeEach void setup() throws Exception {
        Configuration.initialize(directory.toFile());
        machine = new ReferenceMachine();
        Configuration.get().setMachine(machine);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/", this::respond);
        server.start();
        actuator = new PnpInventoryActuator();
        actuator.setPort(server.getAddress().getPort());
        actuator.setPollIntervalMilliseconds(1);
        machine.addActuator(actuator);
    }

    @AfterEach void stop() { server.stop(0); }

    void respond(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath().substring(8);
        routes.add(exchange.getRequestMethod() + " " + path);
        JsonObject response = new JsonObject();
        int status = 200;
        String feeder = "{\"id\":\"feeder\",\"kind\":\"fbus\",\"busId\":\"bus\",\"fbusAddress\":7,\"online\":false,\"enabled\":true,\"commissioningState\":\"ready\"}";
        if (path.equals("feeders")) {
            assertNull(exchange.getRequestURI().getQuery());
            response = json("{\"items\":[" + feeder + "],\"nextCursor\":null}");
        }
        else if (path.equals("feeders/feeder")) { response = json(feeder); }
        else if (path.equals("feeders/feeder/assignment")) {
            response = json("{\"containerId\":\"container\",\"revision\":4,\"appliedRevision\":null,\"feedPitchMm\":4,\"state\":\"pending\"}");
        }
        else if (path.equals("containers/container")) { response = json("{\"partId\":\"part\",\"status\":\"active\"}"); }
        else if (path.equals("parts/part")) { response = json("{\"packageId\":\"package\"}"); }
        else if (path.equals("containers/container/inventory")) {
            response = json("{\"containerId\":\"container\",\"partId\":\"part\",\"revision\":2,\"available\":" + (empty ? 0 : 10) + ",\"confidence\":\"confirmed\"}");
        }
        else if (path.equals("operations")) {
            JsonObject body = read(exchange);
            feeds.add(body);
            response.addProperty("id", body.get("id").getAsString());
            response.addProperty("type", body.get("type").getAsString());
            response.addProperty("state", "queued");
            if (loseFeed) { loseFeed = false;
                status = 503; }
            if (operationConflicts > 0) {
                operationConflicts--;
                status = 409;
                exchange.getResponseHeaders().set("Content-Type", "application/problem+json");
                response = new JsonObject();
                response.addProperty("status", status);
                response.addProperty("code", conflictCode);
            }
            if (denyFeedStatus != 0) {
                status = denyFeedStatus;
                denyFeedStatus = 0;
            }
        }
        else if (path.startsWith("operations/")) {
            if (forgetOperation) { status = 404; }
            response.addProperty("id", path.substring(11));
            String type = feeds.isEmpty() ? "feeder.feed" : feeds.get(0).get("type").getAsString();
            response.addProperty("type", type);
            response.addProperty("state", state);
            if ("failed".equals(state)) { response.add("error", json("{\"code\":\"FEEDER_JAMMED\"}")); }
            response.add("result", type.equals("bus.scan") ? json("{\"discoveredFeederIds\":[\"feeder\"],\"offlineFeederIds\":[]}") : new JsonObject());
        }
        else if (path.equals("inventory-adjustments")) {
            JsonObject body = read(exchange);
            adjustments.add(body);
            response = json(body.toString());
            response.addProperty("movementId", "movement");
            response.addProperty("inventoryRevision", 3);
            if (rejectAdjustment) { status = 409; }
            else {
                if (debits.add(body.get("id").getAsString())) { debitCount++; }
                if (loseAdjustment) { loseAdjustment = false;
                status = 504; }
            }
        }
        else { status = 404; }
        byte[] bytes = response.toString().getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    static JsonObject json(String value) { return new JsonParser().parse(value).getAsJsonObject(); }
    static JsonObject read(HttpExchange exchange) throws IOException { return json(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)); }
    void feed() throws Exception { actuator.feed("test", 7, actuator.hasPendingFeed("test") ? null : actuator.getAssignment(7), true, 1000); }

    @Test void reducedFeedThenSeparateDebitNoJobFieldsOrRemovedEndpoints() throws Exception {
        actuator.prepareJob(new Job());
        feed();
        assertEquals(1, debitCount);
        assertEquals(3, feeds.get(0).getAsJsonObject("parameters").entrySet().size());
        assertFalse(feeds.get(0).getAsJsonObject("parameters").has("jobId"));
        assertTrue(routes.indexOf("GET operations/" + feeds.get(0).get("id").getAsString()) < routes.indexOf("POST inventory-adjustments"));
        assertTrue(routes.stream().noneMatch(r -> r.contains("jobs") || r.contains("machines") || r.contains("sync-snapshots")));
    }

    @Test void duplicateOperationIdRetriesWithNewIdAndDebitsOnce() throws Exception {
        operationConflicts = 1;
        feed();
        assertEquals(2, feeds.size());
        String oldId = feeds.get(0).get("id").getAsString();
        String newId = feeds.get(1).get("id").getAsString();
        assertNotEquals(oldId, newId);
        assertFalse(routes.contains("GET operations/" + oldId));
        assertTrue(routes.contains("GET operations/" + newId));
        assertEquals(1, adjustments.size());
    }

    @Test void secondDuplicateStopsAndClearsTheSavedRequest() throws Exception {
        operationConflicts = 2;
        assertThrows(PnpInventoryActuator.ResolvedFeedException.class, this::feed);
        assertEquals(2, feeds.size());
        assertFalse(actuator.hasPendingFeed("test"));
        assertTrue(adjustments.isEmpty());
    }

    @Test void otherOperationConflictDoesNotSubmitAnotherRequest() throws Exception {
        operationConflicts = 1;
        conflictCode = "BUS_BUSY";
        assertThrows(IOException.class, this::feed);
        assertEquals(1, feeds.size());
        assertTrue(actuator.hasPendingFeed("test"));
        assertTrue(adjustments.isEmpty());
    }

    @Test void authorizationRejectionAllowsAnotherFeedAfterLogin() throws Exception {
        denyFeedStatus = 401;
        IOException error = assertThrows(IOException.class, this::feed);
        assertTrue(error.getMessage().contains("Log in"));
        assertFalse(actuator.hasPendingFeed("test"));
        feed();
        assertEquals(2, feeds.size());
        assertEquals(1, debitCount);
    }

    @Test void lostHardwareReplyOnlyPollsAfterXmlReload() throws Exception {
        loseFeed = true;
        assertThrows(IOException.class, this::feed);
        StringWriter xml = new StringWriter();
        Configuration.createSerializer().write(actuator, xml);
        actuator = Configuration.createSerializer().read(PnpInventoryActuator.class, xml.toString());
        feed();
        assertEquals(1, feeds.size());
        assertEquals(1, debitCount);
    }

    @Test void forgottenHardwareOutcomeNeverPostsAgainOrDebits() throws Exception {
        loseFeed = true;
        assertThrows(IOException.class, this::feed);
        forgetOperation = true;
        assertThrows(IOException.class, this::feed);
        assertEquals(1, feeds.size());
        assertEquals(0, debitCount);
        assertTrue(actuator.hasPendingFeed("test"));
    }

    @Test void uncertainAndFailedHardwareNeverDebit() throws Exception {
        state = "uncertain";
        assertThrows(IOException.class, this::feed);
        state = "failed";
        assertThrows(IOException.class, this::feed);
        assertEquals(1, feeds.size());
        assertEquals(0, debitCount);
        assertFalse(actuator.hasPendingFeed("test"));
    }

    @Test void terminalFailureReleasesRequestAndNextFeedUsesNewId() throws Exception {
        for (String terminal : new String[] {"failed", "cancelled", "reconciled"}) {
            state = terminal;
            int before = feeds.size();
            IOException error = assertThrows(IOException.class, this::feed);
            assertTrue(error.getMessage().contains(terminal));
            assertTrue(error.getMessage().contains("Saved request cleared"));
            if ("failed".equals(terminal)) { assertTrue(error.getMessage().contains("FEEDER_JAMMED")); }
            assertFalse(actuator.hasPendingFeed("test"));
            assertEquals(before + 1, feeds.size()); // No automatic second movement in the failed call.
            String failedId = feeds.get(before).get("id").getAsString();
            assertTrue(error.getMessage().contains(failedId));
            state = "succeeded";
            feed();
            assertNotEquals(failedId, feeds.get(before + 1).get("id").getAsString());
            actuator.acknowledgeFeed("test");
        }
        assertEquals(3, debitCount);
    }

    @Test void uncertainOrUnknownOutcomeKeepsOriginalRequest() throws Exception {
        for (String unresolved : new String[] {"uncertain", "unexpected-state"}) {
            state = unresolved;
            assertThrows(IOException.class, this::feed);
            assertTrue(actuator.hasPendingFeed("test"));
        }
        assertEquals(1, feeds.size());
        assertTrue(adjustments.isEmpty());
    }

    @Test void lostAdjustmentReplyReplaysOnlyStockEvenWhenHardwareHistoryLost() throws Exception {
        loseAdjustment = true;
        assertThrows(IOException.class, this::feed);
        forgetOperation = true;
        assertEquals("stock-pending", actuator.pendingFeedState("test", 7));
        feed();
        assertEquals(1, feeds.size());
        assertEquals(adjustments.get(0), adjustments.get(1));
        assertEquals(1, debitCount);
    }

    @Test void stockConflictDoesNotRebaseOrFeedAgain() throws Exception {
        rejectAdjustment = true;
        assertThrows(IOException.class, this::feed);
        assertThrows(IOException.class, this::feed);
        assertEquals(1, feeds.size());
        assertEquals(adjustments.get(0), adjustments.get(1));
        assertTrue(actuator.hasPendingFeed("test"));
    }

    @Test void timeoutRetainsHardwareIdAndOnlyPollsOnRetry() throws Exception {
        state = "running";
        assertThrows(IOException.class, () -> actuator.feed("test", 7, actuator.getAssignment(7), false, 1));
        state = "succeeded";
        feed();
        assertEquals(1, feeds.size());
        assertEquals(1, debitCount);
    }

    @Test void emptyStockStopsBeforeHardware() throws Exception {
        empty = true;
        assertThrows(IOException.class, this::feed);
        assertTrue(feeds.isEmpty());
    }

    @Test void legacyFeedJournalIsPreservedWithoutSendingUnsupportedRequest() throws Exception {
        JsonObject entry = json("{\"id\":\"legacy\",\"slot\":7,\"request\":{\"parameters\":{\"jobId\":\"old-job\"}}}");
        entry.addProperty("endpoint", actuator.api().getBaseAddress());
        actuator.persistIntent(actuator.journal("test"), entry);
        assertThrows(IOException.class, this::feed);
        assertTrue(routes.isEmpty());
    }

    @Test void slotComponentUsesLocalIdsAndReversePickKeepsOriginalOrder() throws Exception {
        org.openpnp.model.Package pkg = new org.openpnp.model.Package("package");
        Configuration.get().addPackage(pkg);
        Part part = new Part("part");
        part.setPackage(pkg);
        Configuration.get().addPart(part);
        PnpInventorySlotFeeder slot = new PnpInventorySlotFeeder() {
            @Override public void assertCalibrated(boolean tapeFeed) { }
        };
        slot.setInventoryActuator(actuator);
        slot.setSlot(7);
        slot.setFeedAfterPick(true);
        machine.addFeeder(slot);
        slot.syncComponent();
        assertSame(part, slot.getPart());
        Nozzle nozzle = mock(Nozzle.class);
        when(nozzle.getHead()).thenReturn(mock(Head.class));
        slot.feedForJob(nozzle, new Job());
        assertTrue(feeds.isEmpty());
        state = "failed";
        assertThrows(PnpInventoryActuator.ResolvedFeedException.class, () -> slot.postPick(nozzle));
        assertFalse(actuator.hasPendingFeed(slot.getId()));
        assertTrue(adjustments.isEmpty());
        state = "succeeded";
        slot.feedForJob(nozzle, new Job());
        assertEquals(1, feeds.size());
        loseAdjustment = true;
        IOException stockError = assertThrows(IOException.class, () -> slot.postPick(nozzle));
        assertTrue(stockError.getMessage().contains("stock update could not be confirmed"));
        slot.feedForTest(nozzle);
        assertEquals(2, feeds.size());
        assertEquals(1, debitCount);
        assertFalse(slot.hasUnfinishedFeed());
    }

    @Test void scanRetryOnlyReadsItsSavedOperation() throws Exception {
        actuator.setBusId("bus");
        PnpInventorySlotFeeder slot = new PnpInventorySlotFeeder();
        slot.setInventoryActuator(actuator);
        slot.setSlot(8);
        machine.addFeeder(slot);
        loseFeed = true;
        assertThrows(IOException.class, actuator::syncAllSlots);
        actuator.syncAllSlots();
        assertEquals(1, feeds.size());
        assertEquals("bus.scan", feeds.get(0).get("type").getAsString());
        assertTrue(adjustments.isEmpty());
    }
}
