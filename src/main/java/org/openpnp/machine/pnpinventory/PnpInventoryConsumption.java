package org.openpnp.machine.pnpinventory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;

import org.openpnp.model.Configuration;
import org.openpnp.model.Job;
import org.openpnp.model.Part;
import org.openpnp.spi.Actuator;
import org.openpnp.spi.Feeder;
import org.pmw.tinylog.Logger;
import org.simpleframework.xml.Attribute;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/** Durable accounting for external strip/loose-part pickups. Never commands a backend feed. */
public class PnpInventoryConsumption {
    @Attribute(required = false) private String actuatorId = "";
    @Attribute(required = false) private String containerId = "";
    private transient Feeder owner;
    private transient String checkedBackendPartId;

    PnpInventoryConsumption attach(Feeder feeder) {
        owner = feeder;
        return this;
    }

    public PnpInventoryActuator getInventoryActuator() {
        Actuator actuator = Configuration.get().getMachine().getActuator(actuatorId);
        return actuator instanceof PnpInventoryActuator ? (PnpInventoryActuator) actuator : null;
    }

    public void setInventoryActuator(PnpInventoryActuator actuator) {
        String value = actuator == null ? "" : actuator.getId();
        if (!actuatorId.equals(value)) { guardConfiguration(); }
        actuatorId = value;
    }

    public String getContainerId() { return containerId; }
    public void setContainerId(String value) {
        if (!containerId.equals(value.trim())) { guardConfiguration(); }
        containerId = value.trim();
    }

    private void guardConfiguration() {
        try {
            if (!containerId.isEmpty() && getInventoryActuator() != null && pending()) {
                throw new IOException("Resolve the saved pickup before changing its actuator or container.");
            }
        }
        catch (Exception e) { throw new IllegalStateException(e.getMessage(), e); }
    }

    private PnpInventoryActuator actuator() throws IOException {
        PnpInventoryActuator actuator = getInventoryActuator();
        if (actuator == null) { throw new IOException("Select a PnPInventory actuator for " + owner.getName()); }
        if (containerId.isEmpty()) { throw new IOException("Select the backend container for " + owner.getName()); }
        return actuator;
    }

    private Path journal() throws Exception { return actuator().journal("consumption-" + owner.getId()); }
    public boolean pending() throws Exception {
        if (owner == null || Configuration.get().getConfigurationDirectory() == null || actuatorId.isEmpty()) { return false; }
        Path file = Configuration.get().getConfigurationDirectory().toPath().resolve("pnpinventory-operations")
                .resolve(UUID.nameUUIDFromBytes((actuatorId + ":consumption-" + owner.getId())
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8)) + ".json");
        return Files.exists(file);
    }

    /** Feed/vision setup alone does not consume stock or create a pickup attempt. */
    public void checkReady() throws Exception {
        actuator();
        if (pending()) { throw new IOException("A saved pickup needs recovery. Use the feeder's PnPInventory tab before picking again."); }
    }

    private Part containerPart() throws Exception {
        PnpInventoryActuator actuator = actuator();
        PnpInventoryApi api = actuator.api();
        JsonObject container = api.request("GET", "containers/" + PnpInventoryApi.segment(containerId), null);
        if (!containerId.equals(PnpInventoryApi.required(container, "id"))
                || !"active".equals(PnpInventoryApi.required(container, "status"))) {
            throw new IOException("The selected container is missing, changed or inactive.");
        }
        String partId = PnpInventoryApi.required(container, "partId");
        JsonObject backendPart = api.request("GET", "parts/" + PnpInventoryApi.segment(partId), null);
        String packageId = PnpInventoryApi.required(backendPart, "packageId");
        PnpInventoryMappings mappings = new PnpInventoryMappings(actuator);
        String localPart = mappings.localId("part", partId);
        String localPackage = mappings.localId("package", packageId);
        Part part = Configuration.get().getPart(localPart);
        if (part == null || part.getPackage() == null || !localPackage.equals(part.getPackage().getId())) {
            throw new IOException("Create/sync OpenPnP part '" + localPart + "' with package '" + localPackage + "' first.");
        }
        checkedBackendPartId = partId;
        return part;
    }

    public void syncComponent() throws Exception {
        checkReady();
        owner.setPart(containerPart());
    }

    public void preflight(Job job) throws Exception {
        checkReady();
        if (owner.getPart() != containerPart()) { throw new IOException("Container component differs; use Sync component."); }
        actuator().prepareJob(job);
        verifyExternalAssignment(actuator().api());
    }

    public void beforePick(Job job, String boardId, String placementId) throws Exception {
        checkReady();
        PnpInventoryActuator actuator = actuator();
        if (owner.getPart() == null || owner.getPart() != containerPart()) {
            throw new IOException("Container component differs; use Sync component before picking.");
        }
        PnpInventoryApi api = actuator.api();
        JsonObject inventory = api.request("GET", "containers/" + PnpInventoryApi.segment(containerId) + "/inventory", null);
        if (!containerId.equals(PnpInventoryApi.required(inventory, "containerId"))
                || !checkedBackendPartId.equals(PnpInventoryApi.required(inventory, "partId"))
                || !"confirmed".equals(PnpInventoryApi.required(inventory, "confidence"))
                || PnpInventoryApi.integer(inventory, "available") < 1) {
            throw new IOException("The selected container has no confirmed available stock.");
        }
        JsonObject body = PnpInventoryStock.adjustment(inventory, containerId, checkedBackendPartId,
                job == null ? "OpenPnP manual pick from " + owner.getName() : "OpenPnP job pick from " + owner.getName());
        String id = PnpInventoryApi.required(body, "id");
        String path = "inventory-adjustments";
        if (job != null) { verifyExternalAssignment(api); }
        JsonObject entry = new JsonObject();
        entry.addProperty("endpoint", api.getBaseAddress());
        entry.addProperty("containerId", containerId);
        entry.addProperty("phase", "picking");
        entry.addProperty("path", path);
        entry.add("request", body);
        actuator.persistIntent(journal(), entry);
        Logger.info("PnPInventory prepared external pickup {}", id);
    }

    /** Section 3.9: external feeders have canonical identities and confirmed material assignments. */
    private void verifyExternalAssignment(PnpInventoryApi api) throws Exception {
        String feederId = new PnpInventoryMappings(actuator()).backendId("feeder", owner.getId(), false);
        if (feederId == null) {
            throw new IOException("Use Sync catalog to register this external feeder, then assign its container in PnPInventory.");
        }
        String route = "feeders/" + PnpInventoryApi.segment(feederId);
        JsonObject feeder = api.request("GET", route, null);
        if (!feederId.equals(PnpInventoryApi.required(feeder, "id"))
                || !"external".equals(PnpInventoryApi.required(feeder, "kind"))
                || !"not-required".equals(PnpInventoryApi.required(feeder, "commissioningState"))
                || !PnpInventoryApi.bool(feeder, "enabled")) {
            throw new IOException("The mapped external feeder is disabled or has an incompatible identity.");
        }
        JsonObject assignment = api.request("GET", route + "/assignment", null);
        long revision = PnpInventoryApi.integer(assignment, "revision");
        if (!feederId.equals(PnpInventoryApi.required(assignment, "feederId"))
                || !containerId.equals(PnpInventoryApi.required(assignment, "containerId"))
                || !"confirmed".equals(PnpInventoryApi.required(assignment, "state"))
                || revision <= 0 || PnpInventoryApi.integer(assignment, "appliedRevision") != revision) {
            throw new IOException("Confirm this external feeder's selected container assignment in PnPInventory first.");
        }
    }

    private JsonObject saved() throws Exception {
        JsonObject entry = actuator().readIntent(journal());
        if (!actuator().api().getBaseAddress().equals(PnpInventoryApi.required(entry, "endpoint"))
                || !containerId.equals(PnpInventoryApi.required(entry, "containerId"))) {
            throw new IOException("Restore the original endpoint and container to resolve the saved pickup.");
        }
        return entry;
    }

    public String status() throws Exception {
        return pending() ? PnpInventoryApi.required(saved(), "phase") : "none";
    }

    /** Called only after pickup and any enabled vacuum check succeeded. */
    public void picked() throws Exception {
        JsonObject entry = saved();
        if (!"picking".equals(PnpInventoryApi.required(entry, "phase"))) {
            throw new IOException("This pickup has already been recorded; retry its notification instead.");
        }
        entry.addProperty("phase", "consumed");
        actuator().persistIntent(journal(), entry);
    }

    /** A definite negative vacuum result, or explicit operator confirmation, allows a new attempt. */
    public void notPicked() throws Exception {
        if (!"picking".equals(PnpInventoryApi.required(saved(), "phase"))) {
            throw new IOException("Consumption was already confirmed; retry the notification instead.");
        }
        Files.delete(journal());
    }

    public void flush() throws Exception {
        if (!pending()) { return; }
        JsonObject entry = saved();
        if (!"consumed".equals(PnpInventoryApi.required(entry, "phase"))) {
            throw new IOException("Pickup outcome is unknown. Inspect the nozzle/container and confirm Picked or Not picked in the feeder's PnPInventory tab.");
        }
        JsonObject body = PnpInventoryApi.object(entry.get("request"), "saved consumption");
        String path = PnpInventoryApi.required(entry, "path");
        try {
            if (!"inventory-adjustments".equals(path)) {
                throw new IOException("Legacy job consumption intent retained. Reconcile with the previous backend before migration; v0.15 has no job events.");
            }
            PnpInventoryStock.record(actuator().api(), body);
            Files.delete(journal());
            Logger.info("PnPInventory external pickup {} consumption recorded", PnpInventoryApi.required(body, "id"));
        }
        catch (Exception e) {
            Logger.warn("PnPInventory consumption notification failed; saved request retained. Retry notification without picking again.");
            throw e;
        }
    }
}
