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
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openpnp.machine.reference.ReferenceMachine;
import org.openpnp.model.Configuration;
import org.openpnp.model.Job;
import org.openpnp.model.Part;
import org.openpnp.spi.Nozzle;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

class PnpInventoryConsumptionTest {
    @TempDir Path directory;
    private HttpServer server;
    private PnpInventoryActuator actuator;
    private PnpInventoryStripFeeder feeder;
    private PnpInventoryConsumption consumption;
    private final List<JsonObject> sent = new ArrayList<>();
    private final List<String> paths = new ArrayList<>();
    private final AtomicBoolean loseResponse = new AtomicBoolean();
    private boolean wrongPart;
    private boolean empty;
    private String externalId;

    @BeforeEach void setup() throws Exception {
        Configuration.initialize(directory.toFile());
        ReferenceMachine machine = new ReferenceMachine();
        Configuration.get().setMachine(machine);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/", this::respond);
        server.start();
        actuator = new PnpInventoryActuator();
        actuator.setPort(server.getAddress().getPort());
        actuator.setMachineId("machine");
        machine.addActuator(actuator);
        org.openpnp.model.Package pkg = new org.openpnp.model.Package("0603");
        Configuration.get().addPackage(pkg);
        Part part = new Part("R10K");
        part.setPackage(pkg);
        Configuration.get().addPart(part);
        feeder = new PnpInventoryStripFeeder();
        feeder.setPart(part);
        feeder.setVisionEnabled(false);
        machine.addFeeder(feeder);
        consumption = feeder.getInventoryConsumption();
        consumption.setInventoryActuator(actuator);
        consumption.setContainerId("container");
        externalId = new PnpInventoryMappings(actuator).backendId("feeder", feeder.getId(), true);
    }

    @AfterEach void stop() { server.stop(0); }

    private boolean wrongAssignment;

    private void respond(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath().substring("/api/v1/".length());
        paths.add(path);
        String body;
        int status = 200;
        if (path.equals("containers/container")) {
            body = "{\"id\":\"container\",\"status\":\"active\",\"partId\":\"" + (wrongPart ? "wrong-part" : "R10K") + "\"}";
        }
        else if (path.startsWith("parts/")) { body = "{\"packageId\":\"0603\"}"; }
        else if (path.equals("feeders/" + externalId)) {
            body = "{\"id\":\"" + externalId + "\",\"kind\":\"external\",\"commissioningState\":\"not-required\",\"enabled\":true}";
        }
        else if (path.equals("feeders/" + externalId + "/assignment")) {
            body = "{\"feederId\":\"" + externalId + "\",\"containerId\":\"" + (wrongAssignment ? "other" : "container")
                    + "\",\"state\":\"confirmed\",\"revision\":1,\"appliedRevision\":1}";
        }
        else if (path.equals("containers/container/inventory")) {
            body = "{\"containerId\":\"container\",\"partId\":\"R10K\",\"available\":" + (empty ? 0 : 10)
                    + ",\"confidence\":\"confirmed\",\"revision\":2}";
        }
        else if (path.equals("inventory-adjustments")) {
            JsonObject request = new JsonParser().parse(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
            sent.add(request);
            if (loseResponse.getAndSet(false)) {
                status = 503;
                body = "{}";
            }
            else if (path.equals("inventory-adjustments")) {
                body = "{\"id\":\"" + request.get("id").getAsString()
                        + "\",\"containerId\":\"container\",\"delta\":-1,\"movementId\":\"movement\",\"inventoryRevision\":3}";
            }
            else {
                body = "{\"id\":\"" + request.get("id").getAsString()
                        + "\",\"jobId\":\"job\",\"type\":\"part.consumed\",\"recorded\":true,\"inventoryChanged\":true}";
            }
        }
        else {
            status = 404;
            body = "{}";
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @Test void stripFeedKeepsOriginalCountAndDoesNotConsumeUntilSuccessfulPick() throws Exception {
        feeder.feed(mock(Nozzle.class));
        assertEquals(1, feeder.getFeedCount());
        assertTrue(sent.isEmpty());
        assertFalse(consumption.pending());
        consumption.beforePick(null, null, null);
        assertTrue(sent.isEmpty());
        consumption.picked();
        consumption.flush();
        assertEquals(-1, sent.get(0).get("delta").getAsInt());
        assertEquals(2, sent.get(0).get("expectedInventoryRevision").getAsLong());
        consumption.flush();
        assertEquals(1, sent.size());
        assertFalse(paths.contains("operations"));
    }

    @Test void negativeVacuumResultAllowsRetryWithoutConsumptionAndUnknownOutcomeBlocks() throws Exception {
        consumption.beforePick(null, null, null);
        assertThrows(IOException.class, consumption::flush);
        assertThrows(IOException.class, () -> consumption.beforePick(null, null, null));
        consumption.notPicked();
        consumption.beforePick(null, null, null);
        assertTrue(sent.isEmpty());
        consumption.picked();
        assertThrows(IOException.class, consumption::notPicked);
        consumption.flush();
        assertEquals(1, sent.size());
    }

    @Test void lostResponseReplaysSameNotificationAfterXmlReloadWithoutPickingAgain() throws Exception {
        consumption.beforePick(null, null, null);
        consumption.picked();
        loseResponse.set(true);
        assertThrows(IOException.class, consumption::flush);
        assertThrows(IOException.class, () -> feeder.feed(mock(Nozzle.class)));
        assertThrows(IllegalStateException.class, () -> consumption.setContainerId("other"));
        StringWriter xml = new StringWriter();
        Configuration.createSerializer().write(feeder, xml);
        PnpInventoryStripFeeder restored = Configuration.createSerializer().read(PnpInventoryStripFeeder.class, xml.toString());
        restored.getInventoryConsumption().flush();
        assertEquals(sent.get(0), sent.get(1));
        assertFalse(restored.getInventoryConsumption().pending());
        assertEquals(0, restored.getFeedCount());
    }

    @Test void jobPicksUseIndependentAdjustmentsWithoutServerJobApi() throws Exception {
        Job job = job();
        consumption.beforePick(job, "board-1", "R1");
        consumption.picked();
        consumption.flush();
        JsonObject first = sent.get(0);
        assertEquals(-1, first.get("delta").getAsInt());
        assertFalse(first.has("jobId"));
        assertFalse(first.has("type"));
        consumption.beforePick(job, "board-1", "R1");
        consumption.picked();
        consumption.flush();
        assertNotEquals(first.get("id"), sent.get(1).get("id"));
        assertTrue(paths.stream().noneMatch(path -> path.startsWith("jobs") || path.startsWith("machines")));
        assertFalse(paths.contains("operations"));
    }

    private Job job() {
        Job job = new Job();
        job.setFile(directory.resolve("Board.job.xml").toFile());
        actuator.setJobName("Board");
        actuator.setJobId("job");
        return job;
    }

    @Test void wrongComponentEmptyStockTargetOrAllocationRejectBeforePickup() throws Exception {
        wrongPart = true;
        assertThrows(IOException.class, () -> consumption.beforePick(null, null, null));
        wrongPart = false;
        empty = true;
        assertThrows(IOException.class, () -> consumption.beforePick(null, null, null));
        empty = false;
        assertTrue(sent.isEmpty());
        assertFalse(consumption.pending());
    }

    @Test void jobPickRequiresConfirmedExternalAssignmentBeforeMotion() throws Exception {
        wrongAssignment = true;
        assertThrows(IOException.class, () -> consumption.beforePick(job(), "board-1", "R1"));
        assertFalse(consumption.pending());
        assertTrue(sent.isEmpty());
    }

    @Test void looseFeederRetainsOriginalWizardPipelinesAndSerializesAccounting() throws Exception {
        PnpInventoryAdvancedLoosePartFeeder loose = new PnpInventoryAdvancedLoosePartFeeder();
        loose.getInventoryConsumption().setInventoryActuator(actuator);
        loose.getInventoryConsumption().setContainerId("container");
        loose.getInventoryConsumption().syncComponent();
        assertSame(feeder.getPart(), loose.getPart());
        assertNotNull(loose.getPipeline());
        assertNotNull(loose.getTrainingPipeline());
        StringWriter xml = new StringWriter();
        Configuration.createSerializer().write(loose, xml);
        PnpInventoryAdvancedLoosePartFeeder restored = Configuration.createSerializer().read(PnpInventoryAdvancedLoosePartFeeder.class, xml.toString());
        assertEquals("container", restored.getInventoryConsumption().getContainerId());
        assertSame(actuator, restored.getInventoryConsumption().getInventoryActuator());
        assertFalse(restored.canTakeBackPart());
        assertTrue(sent.isEmpty());
    }

    @Test void unconfiguredUnusedFeederDoesNotBlockOtherJobs() throws Exception {
        PnpInventoryStripFeeder unused = new PnpInventoryStripFeeder();
        unused.getInventoryConsumption().flush();
        assertFalse(unused.getInventoryConsumption().pending());
        assertThrows(IOException.class, () -> unused.feed(mock(Nozzle.class)));
    }
}
