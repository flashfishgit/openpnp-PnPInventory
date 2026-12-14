package org.openpnp.machine.pnpinventory;

import java.io.IOException;
import org.pmw.tinylog.Logger;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.UUID;
import java.util.HashSet;
import java.util.Set;
import java.time.Instant;

import org.openpnp.gui.support.Wizard;
import org.openpnp.machine.reference.ReferenceActuator;
import org.openpnp.model.Configuration;
import org.openpnp.model.Job;
import org.simpleframework.xml.Attribute;
import org.simpleframework.xml.Element;

import com.google.gson.JsonObject;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;

/** Public backend connection with locally journaled hardware and separate stock accounting. */
public class PnpInventoryActuator extends ReferenceActuator {
    @Attribute(required = false)
    private String address = "127.0.0.1";
    @Attribute(required = false)
    private int port = 8080;
    @Element(required = false)
    private String accessToken = "";
    @Attribute(required = false)
    private String busId = "";
    @Attribute(required = false)
    private String machineId = "";
    @Attribute(required = false)
    private String machineName = "";
    @Attribute(required = false)
    private int requestTimeoutMilliseconds = 5000;
    // Read older machine.xml files; completion timing now belongs to each slot feeder.
    @Attribute(name = "operationTimeoutMilliseconds", required = false)
    private Integer legacyOperationTimeoutMilliseconds;
    @Attribute(required = false)
    private int pollIntervalMilliseconds = 200;
    @Attribute(required = false)
    private String username = "";
    @Attribute(required = false)
    private String sessionId = "";
    @Attribute(required = false)
    private String sessionExpiresAt = "";
    @Attribute(required = false)
    private String jobName = "";
    // Compatibility fields from older XML; v0.15 never sends these to the backend.
    @Attribute(required = false)
    private String jobId = "";
    private transient long allocationRevision = 1;

    public PnpInventoryActuator() {
        setValueType(ActuatorValueType.Double);
    }

    public String getAddress() { return address; }
    public void setAddress(String value) {
        if (!address.equals(value.trim())) {
            clearConnectionContext();
        }
        address = value.trim();
    }
    public int getPort() { return port; }
    public void setPort(int value) {
        if (value < 1 || value > 65535) {
            throw new IllegalArgumentException("Port must be between 1 and 65535.");
        }
        if (port != value) {
            clearConnectionContext();
        }
        port = value;
    }
    public String getAccessToken() { return accessToken; }
    public void setAccessToken(String value) {
        if (!accessToken.equals(value.trim())) {
            sessionId = "";
            sessionExpiresAt = "";
        }
        String old = accessToken;
        accessToken = value.trim();
        firePropertyChange("accessToken", old, accessToken);
    }
    public String getBusId() { return busId; }
    public void setBusId(String value) { busId = value.trim(); }
    public String getMachineId() { return machineId; }
    public void setMachineId(String value) {
        if (!machineId.equals(value.trim())) {
            setJobId("");
        }
        machineId = value.trim();
    }
    public String getMachineName() { return machineName; }
    public void setMachineName(String value) {
        if (!machineName.equals(value.trim())) {
            setJobId("");
        }
        machineName = value.trim();
    }

    public static final class MachineChoice {
        public final String id;
        public final String name;
        MachineChoice(JsonObject value) throws IOException {
            id = PnpInventoryApi.required(value, "id");
            name = PnpInventoryApi.required(value, "name");
        }
        @Override public String toString() { return name + " (" + id + ")"; }
    }

    /** Read-only discovery, also available with the machine disabled. */
    private java.util.List<JsonObject> collection(String path) throws Exception {
        JsonObject page = api().request("GET", path, null);
        if (page.has("nextCursor") && !page.get("nextCursor").isJsonNull()) {
            throw new IOException("Unexpected pagination in backend v0.15 response.");
        }
        java.util.List<JsonObject> result = new java.util.ArrayList<>();
        for (JsonElement value : PnpInventoryApi.items(page)) {
            result.add(PnpInventoryApi.object(value, "items entry"));
        }
        return result;
    }

    /** Compatibility for older scripts; no machine registry exists in backend v0.15. */
    public java.util.List<MachineChoice> discoverMachines() throws Exception {
        throw new IOException("Backend v0.15 has no machine registry; jobs remain local to OpenPnP.");
    }

    public String testConnection() throws Exception {
        // Health is intentionally usable before authentication or with an expired session.
        JsonObject health = new PnpInventoryApi(address, port, "", requestTimeoutMilliseconds)
                .request("GET", "health", null);
        String version = PnpInventoryApi.required(health, "apiVersion");
        if (!"v1".equals(version)) {
            throw new IOException("Unsupported backend API version. This integration requires v1.");
        }
        String state = PnpInventoryApi.required(health, "status");
        String database = PnpInventoryApi.required(health, "database");
        String fbus = PnpInventoryApi.required(health, "fbus");
        if (!("ok".equals(state) || "degraded".equals(state))
                || !("connected".equals(database) || "unavailable".equals(database))
                || !("connected".equals(fbus) || "unavailable".equals(fbus))) {
            throw PnpInventoryApi.invalid("health");
        }
        return "Connected; API v1 supported; service " + state + "; database " + database + "; bus " + fbus;
    }

    public String authenticationStatus() {
        if (accessToken.isEmpty()) { return "Not logged in"; }
        if (sessionExpiresAt.isEmpty()) { return "Manual token configured; expiry unknown"; }
        try {
            return (parseExpiry(sessionExpiresAt).isAfter(Instant.now()) ? "Logged in; expires " : "Login expired: ")
                    + sessionExpiresAt;
        }
        catch (IOException e) { return "Invalid session expiry; log in again"; }
    }

    /** Reconcile OpenPnP-owned definitions with the mapped backend records. */
    public synchronized String syncCatalog() throws Exception {
        try {
            return new PnpInventoryCatalogSync(this).sync();
        }
        catch (Exception e) {
            Logger.warn("PnPInventory catalog sync stopped ({}); retry resumes any saved request", e.getClass().getSimpleName());
            throw e;
        }
    }

    /** Scan first; update configured physical slot placeholders only after all reads validate. */
    public synchronized String syncAllSlots() throws Exception {
        java.util.List<PnpInventorySlotFeeder> slots = new java.util.ArrayList<>();
        for (org.openpnp.spi.Feeder feeder : Configuration.get().getMachine().getFeeders()) {
            if (feeder instanceof PnpInventorySlotFeeder
                    && ((PnpInventorySlotFeeder) feeder).getInventoryActuator() == this) {
                PnpInventorySlotFeeder slot = (PnpInventorySlotFeeder) feeder;
                slot.checkSyncAllowed(this);
                slots.add(slot);
            }
        }
        if (slots.isEmpty()) { throw new IOException("No slot feeders use this actuator. Configure the physical slots first."); }
        String scanBus = busId;
        if (scanBus.isEmpty()) {
            Set<String> buses = new HashSet<>();
            for (JsonObject value : collection("feeders")) {
                if ("fbus".equals(PnpInventoryApi.required(value, "kind"))
                        && value.has("busId") && !value.get("busId").isJsonNull()) {
                    buses.add(PnpInventoryApi.required(value, "busId"));
                }
            }
            if (buses.size() != 1) { throw new IOException("Set the actuator Bus UUID before scanning; a unique bus could not be determined."); }
            scanBus = buses.iterator().next();
        }
        PnpInventoryApi connection = api();
        JsonObject result = scanBus(connection, scanBus);
        JsonElement discovered = result.get("discoveredFeederIds");
        JsonElement offline = result.get("offlineFeederIds");
        if (discovered == null || !discovered.isJsonArray() || offline == null || !offline.isJsonArray()) {
            throw PnpInventoryApi.invalid("scan result");
        }
        java.util.Map<Integer, JsonObject> detected = new java.util.HashMap<>();
        Set<String> ids = new HashSet<>();
        for (JsonElement value : discovered.getAsJsonArray()) {
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()
                    || value.getAsString().isEmpty() || !ids.add(value.getAsString())) {
                throw PnpInventoryApi.invalid("discoveredFeederIds");
            }
            JsonObject device = connection.request("GET", "feeders/" + PnpInventoryApi.segment(value.getAsString()), null);
            if (!value.getAsString().equals(PnpInventoryApi.required(device, "id"))
                    || !scanBus.equals(PnpInventoryApi.required(device, "busId"))
                    || !"fbus".equals(PnpInventoryApi.required(device, "kind"))) {
                throw new IOException("Scan observations changed or are inconsistent. Retry Sync all.");
            }
            int slot = Math.toIntExact(PnpInventoryApi.integer(device, "fbusAddress"));
            validateSlot(slot);
            if (detected.put(slot, device) != null) { throw new IOException("Multiple detected feeders occupy slot " + slot); }
        }
        Set<String> offlineIds = new HashSet<>();
        for (JsonElement value : offline.getAsJsonArray()) {
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()
                    || value.getAsString().isEmpty() || ids.contains(value.getAsString())
                    || !offlineIds.add(value.getAsString())) {
                throw PnpInventoryApi.invalid("offlineFeederIds");
            }
        }
        java.util.List<PnpInventorySlotFeeder.ComponentSync> updates = new java.util.ArrayList<>();
        java.util.List<PnpInventorySlotFeeder> empty = new java.util.ArrayList<>();
        java.util.List<String> failures = new java.util.ArrayList<>();
        for (PnpInventorySlotFeeder slot : slots) {
            try {
                JsonObject device = detected.get(slot.getSlot());
                if (device == null) {
                    empty.add(slot);
                    continue;
                }
                String id = PnpInventoryApi.required(device, "id");
                JsonObject assignment;
                try { assignment = connection.request("GET", "feeders/" + PnpInventoryApi.segment(id) + "/assignment", null); }
                catch (PnpInventoryApi.HttpFailure e) {
                    if (e.status != 404) { throw e; }
                    empty.add(slot);
                    continue;
                }
                JsonObject container = connection.request("GET", "containers/"
                        + PnpInventoryApi.segment(PnpInventoryApi.required(assignment, "containerId")), null);
                updates.add(slot.previewAssignment(this, new Assignment(id, assignment, container)));
            }
            catch (Exception e) { failures.add(slot.getName() + ": " + e.getMessage()); }
        }
        if (!failures.isEmpty()) { throw new IOException(String.join("\n", failures)); }
        for (PnpInventorySlotFeeder slot : slots) { slot.checkSyncAllowed(this); }
        // The machine queue serialises this operation with feeding; validate all updates before clearing empties.
        PnpInventorySlotFeeder.applySync(updates);
        for (PnpInventorySlotFeeder slot : empty) { slot.clearSlotComponent(this); }
        Logger.info("PnPInventory slot sync completed: {} assigned, {} empty", updates.size(), empty.size());
        return "Synced " + updates.size() + " slots; cleared " + empty.size() + " empty slots.";
    }

    private JsonObject scanBus(PnpInventoryApi connection, String scanBus) throws Exception {
        Path file = journal("bus-scan");
        boolean resumed = Files.exists(file);
        JsonObject entry;
        if (Files.exists(file)) {
            entry = readIntent(file);
            if (!connection.getBaseAddress().equals(PnpInventoryApi.required(entry, "endpoint"))
                    || !scanBus.equals(PnpInventoryApi.required(entry, "busId"))) {
                throw new IOException("Restore the original endpoint and bus to finish the pending scan.");
            }
        }
        else {
            entry = new JsonObject();
            entry.addProperty("id", UUID.randomUUID().toString());
            entry.addProperty("endpoint", connection.getBaseAddress());
            entry.addProperty("busId", scanBus);
            persistIntent(file, entry);
        }
        String id = PnpInventoryApi.required(entry, "id");
        JsonObject request = new JsonObject();
        request.addProperty("id", id);
        request.addProperty("type", "bus.scan");
        request.addProperty("busId", scanBus);
        request.add("parameters", new JsonObject());
        JsonObject operation = resumed ? connection.request("GET", "operations/" + PnpInventoryApi.segment(id), null)
                : postOperation(connection, file, entry, request);
        id = PnpInventoryApi.required(entry, "id");
        long deadline = System.nanoTime() + 60_000_000_000L;
        while (true) {
            if (!id.equals(PnpInventoryApi.required(operation, "id"))
                    || !"bus.scan".equals(PnpInventoryApi.required(operation, "type"))) { throw new IOException("Scan operation identity mismatch."); }
            String state = PnpInventoryApi.required(operation, "state");
            if ("succeeded".equals(state)) {
                JsonObject result = PnpInventoryApi.object(operation.get("result"), "scan result");
                Files.delete(file);
                return result;
            }
            if (java.util.Arrays.asList("failed", "cancelled", "reconciled").contains(state)) {
                Files.delete(file);
                throw new IOException("Bus scan " + state + " (operation " + id
                        + "). Saved request cleared. Check PnPInventory, then use Sync all to start a new scan.");
            }
            if (!java.util.Arrays.asList("queued", "dispatched", "running").contains(state)) {
                throw new IOException("Bus scan outcome is uncertain. Resolve it in the backend and retry Sync all.");
            }
            if (System.nanoTime() >= deadline) { throw new IOException("Bus scan timed out. Retry Sync all to resume the saved scan."); }
            try { Thread.sleep(pollIntervalMilliseconds); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            }
            operation = connection.request("GET", "operations/" + PnpInventoryApi.segment(id), null);
        }
    }

    public static final class SlotChoice {
        public final int slot;
        public final String description;
        SlotChoice(int slot, String description) {
            this.slot = slot;
            this.description = description;
        }
        @Override public String toString() { return "Slot " + slot + " — " + description; }
    }

    public java.util.List<SlotChoice> discoverSlots() throws Exception {
        java.util.List<SlotChoice> result = new java.util.ArrayList<>();
        for (JsonObject value : collection("feeders" + (busId.isEmpty() ? "" : "?busId=" + PnpInventoryApi.segment(busId)))) {
            if (!"fbus".equals(PnpInventoryApi.required(value, "kind"))) { continue; }
            int slot = Math.toIntExact(PnpInventoryApi.integer(value, "fbusAddress"));
            validateSlot(slot);
            String description = (PnpInventoryApi.bool(value, "online") ? "online" : "offline")
                    + (PnpInventoryApi.bool(value, "enabled") ? "" : ", disabled");
            try {
                JsonObject assignment = api().request("GET", "feeders/"
                        + PnpInventoryApi.segment(PnpInventoryApi.required(value, "id")) + "/assignment", null);
                String container = PnpInventoryApi.required(assignment, "containerId");
                JsonObject contents = api().request("GET", "containers/" + PnpInventoryApi.segment(container), null);
                description += "; part " + PnpInventoryApi.required(contents, "partId") + "; container " + container;
            }
            catch (IOException e) {
                description += "; assignment unavailable (use Sync component for details)";
            }
            result.add(new SlotChoice(slot, description));
        }
        return result;
    }

    /** Inspect the existing operation without creating or replaying anything. */
    public synchronized String pendingFeedState(String caller, int slot) throws Exception {
        Path file = journal(caller);
        if (!Files.exists(file)) { return "none"; }
        JsonObject entry = readIntent(file);
        PnpInventoryApi connection = api();
        if (!connection.getBaseAddress().equals(PnpInventoryApi.required(entry, "endpoint"))
                || slot != PnpInventoryApi.integer(entry, "slot")) {
            throw new IOException("Restore the saved feed's original endpoint and slot before recovery.");
        }
        if (!entry.has("adjustment")) { return "legacy"; }
        if (PnpInventoryApi.bool(entry, "hardwareComplete")) { return "stock-pending"; }
        String id = PnpInventoryApi.required(entry, "id");
        JsonObject operation = connection.request("GET", "operations/" + PnpInventoryApi.segment(id), null);
        if (!id.equals(PnpInventoryApi.required(operation, "id"))) {
            throw new IOException("Backend returned a different operation ID.");
        }
        String state = PnpInventoryApi.required(operation, "state");
        return java.util.Arrays.asList("queued", "dispatched", "running", "succeeded", "failed", "cancelled",
                "reconciled", "uncertain").contains(state) ? state : "unknown";
    }

    /** Legacy XML fields remain readable but are never used in backend requests. */
    public synchronized String resolveMachineId() { return ""; }

    public synchronized void resetJobContext() { setJobId(""); }

    public synchronized void prepareJob(Job job) {
        setJobId("");
        jobName = job == null || job.getFile() == null ? "" : job.getFile().getName();
    }

    public String getJobId() { return jobId; }
    public void setJobId(String value) {
        String old = jobId;
        jobId = value.trim();
        firePropertyChange("jobId", old, jobId);
    }
    public String getUsername() { return username; }
    public void setUsername(String value) { username = value.trim(); }
    public String getSessionExpiresAt() { return sessionExpiresAt; }
    public String getJobName() { return jobName; }
    public void setJobName(String value) {
        if (!jobName.equals(value)) {
            setJobId("");
        }
        jobName = value;
    }

    private void clearConnectionContext() {
        setAccessToken("");
        setJobId("");
    }

    /** Password is used once and never retained or serialized. No automatic login retries. */
    public synchronized void login(String password) throws Exception {
        JsonObject credentials = new JsonObject();
        credentials.addProperty("username", username);
        credentials.addProperty("password", password);
        JsonObject session = new PnpInventoryApi(address, port, "", requestTimeoutMilliseconds)
                .request("POST", "sessions", credentials);
        String id = PnpInventoryApi.required(session, "id");
        String expiresAt = PnpInventoryApi.required(session, "expiresAt");
        String token = PnpInventoryApi.required(session, "accessToken");
        if (!parseExpiry(expiresAt).isAfter(Instant.now()) || PnpInventoryApi.bool(session, "revoked")) {
            throw new IOException("The backend returned an expired or revoked session.");
        }
        setAccessToken(token);
        sessionId = id;
        sessionExpiresAt = expiresAt;
        Logger.info("PnPInventory login succeeded");
    }

    public synchronized void logout() throws Exception {
        if (!sessionId.isEmpty()) {
            // Allow revocation even when our cached expiry time has passed.
            new PnpInventoryApi(address, port, accessToken, requestTimeoutMilliseconds)
                    .request("DELETE", "sessions/" + PnpInventoryApi.segment(sessionId), null);
        }
        setAccessToken("");
        setJobId("");
    }

    public synchronized void selectJobByName() throws Exception {
        throw new IOException("Backend v0.15 has no jobs or allocations; OpenPnP owns job execution.");
    }

    public synchronized void refreshJobContext() { /* Job state is local only. */ }

    public long getAllocationRevision() { return allocationRevision; }
    public void setAllocationRevision(long value) {
        positive(value);
        long old = allocationRevision;
        allocationRevision = value;
        firePropertyChange("allocationRevision", old, value);
    }
    public int getRequestTimeoutMilliseconds() { return requestTimeoutMilliseconds; }
    public void setRequestTimeoutMilliseconds(int value) {
        positive(value);
        requestTimeoutMilliseconds = value;
    }
    public int getPollIntervalMilliseconds() { return pollIntervalMilliseconds; }
    public void setPollIntervalMilliseconds(int value) {
        positive(value);
        pollIntervalMilliseconds = value;
    }
    private static void positive(long value) {
        if (value <= 0) {
            throw new IllegalArgumentException("Value must be greater than zero.");
        }
    }

    private static Instant parseExpiry(String value) throws IOException {
        try {
            return Instant.parse(value);
        }
        catch (java.time.format.DateTimeParseException e) {
            throw PnpInventoryApi.invalid("expiresAt");
        }
    }

    PnpInventoryApi api() throws Exception {
        if (!sessionExpiresAt.isEmpty() && !parseExpiry(sessionExpiresAt).isAfter(Instant.now())) {
            throw new IOException("PnPInventory login expired. Use Log in in the actuator settings.");
        }
        return new PnpInventoryApi(address, port, accessToken, requestTimeoutMilliseconds);
    }

    public static class Assignment {
        public final String feederId;
        public final String containerId;
        public final String partId;
        public final long revision;
        public final double pitchMm;

        Assignment(String feederId, JsonObject assignment, JsonObject container) throws Exception {
            this.feederId = feederId;
            containerId = PnpInventoryApi.required(assignment, "containerId");
            partId = PnpInventoryApi.required(container, "partId");
            revision = PnpInventoryApi.integer(assignment, "revision");
            pitchMm = PnpInventoryApi.number(assignment, "feedPitchMm");
            if (!java.util.Arrays.asList("pending", "confirmed").contains(PnpInventoryApi.required(assignment, "state"))
                    || !"active".equals(PnpInventoryApi.required(container, "status"))
                    || revision <= 0 || !Double.isFinite(pitchMm) || pitchMm <= 0) {
                throw new IOException("Slot needs an active container and a supported assignment with positive pitch; backend verifies hardware configuration.");
            }
        }
    }

    public Assignment getAssignment(int slot) throws Exception {
        validateSlot(slot);
        PnpInventoryApi api = api();
        String id = PnpInventoryApi.required(api.findSlot(slot, busId), "id");
        JsonObject assignment = api.request("GET", "feeders/" + PnpInventoryApi.segment(id) + "/assignment", null);
        JsonObject container = api.request("GET", "containers/"
                + PnpInventoryApi.segment(PnpInventoryApi.required(assignment, "containerId")), null);
        return new Assignment(id, assignment, container);
    }

    static void validateSlot(int slot) {
        if (slot < 0 || slot > 254) {
            throw new IllegalArgumentException("Slot (F-Bus address) must be between 0 and 254.");
        }
    }

    /** Stable file per caller, persisted before transmission, retained across timeout and restart. */
    Path journal(String caller) throws IOException {
        if (Configuration.get().getConfigurationDirectory() == null) {
            throw new IOException("A configuration directory is required for durable feed requests.");
        }
        Path directory = Configuration.get().getConfigurationDirectory().toPath().resolve("pnpinventory-operations");
        Files.createDirectories(directory);
        return directory.resolve(UUID.nameUUIDFromBytes((getId() + ":" + caller)
                .getBytes(StandardCharsets.UTF_8)) + ".json");
    }

    public synchronized boolean hasPendingFeed(String caller) throws Exception {
        return Files.exists(journal(caller));
    }

    /** Retries inspect saved hardware outcomes and replay only the separate stock adjustment. */
    public synchronized void feed(String caller, int slot, Assignment assignment, boolean jobFeed) throws Exception {
        feed(caller, slot, assignment, jobFeed, 30000);
    }

    public synchronized void feed(String caller, int slot, Assignment assignment, boolean jobFeed,
            int completionTimeoutMilliseconds) throws Exception {
        Logger.info("PnPInventory feed requested for slot {} (job feed: {})", slot, jobFeed);
        try {
            performFeed(caller, slot, assignment, jobFeed, completionTimeoutMilliseconds);
            Logger.info("PnPInventory feed completed for slot {}; awaiting local acknowledgement", slot);
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            Logger.warn("PnPInventory feed interrupted for slot {}; any saved request is retained", slot);
            throw e;
        }
        catch (Exception e) {
            Logger.warn("PnPInventory feed stopped for slot {} ({})", slot, e.getClass().getSimpleName());
            throw e;
        }
    }

    private void performFeed(String caller, int slot, Assignment assignment, boolean jobFeed,
            int completionTimeoutMilliseconds) throws Exception {
        positive(completionTimeoutMilliseconds);
        if (Files.exists(journal("bus-scan"))) {
            throw new IOException("Slot " + slot + " cannot feed while a saved bus scan is pending. Use Sync all to finish the scan, then press Feed.");
        }
        Path file = journal(caller);
        PnpInventoryApi api = api();
        boolean resumed = Files.exists(file);
        JsonObject entry;
        if (resumed) {
            entry = readIntent(file);
            if (!api.getBaseAddress().equals(PnpInventoryApi.required(entry, "endpoint"))
                    || slot != PnpInventoryApi.integer(entry, "slot")) {
                throw new IOException("Restore the original endpoint and slot for the saved feed.");
            }
            if (!entry.has("adjustment")) {
                throw new IOException("Legacy feed intent retained. Reconcile its hardware and stock outcome before migration; no command was resent.");
            }
        }
        else {
            // Read stock before motion, and save its separate adjustment before dispatch.
            JsonObject adjustment;
            try {
                JsonObject inventory = api.request("GET", "containers/" + PnpInventoryApi.segment(assignment.containerId) + "/inventory", null);
                adjustment = PnpInventoryStock.adjustment(inventory, assignment.containerId,
                        assignment.partId, "OpenPnP slot feed " + slot);
            }
            catch (IOException e) {
                throw new IOException("Slot " + slot + " could not verify stock before feeding. No advance was requested. "
                        + e.getMessage() + " Correct the problem and press Feed.", e);
            }
            JsonObject parameters = new JsonObject();
            parameters.addProperty("containerId", assignment.containerId);
            parameters.addProperty("expectedAssignmentRevision", assignment.revision);
            parameters.addProperty("quantity", 1);
            JsonObject request = new JsonObject();
            String id = UUID.randomUUID().toString();
            request.addProperty("id", id);
            request.addProperty("type", "feeder.feed");
            request.addProperty("feederId", assignment.feederId);
            request.add("parameters", parameters);
            entry = new JsonObject();
            entry.addProperty("id", id);
            entry.addProperty("endpoint", api.getBaseAddress());
            entry.addProperty("slot", slot);
            entry.add("request", request);
            entry.add("adjustment", adjustment);
            entry.addProperty("hardwareComplete", false);
            persistIntent(file, entry);
        }
        if (!PnpInventoryApi.bool(entry, "hardwareComplete")) {
            String id = PnpInventoryApi.required(entry, "id");
            JsonObject request = PnpInventoryApi.object(entry.get("request"), "saved request");
            // No backend restart-safe replay guarantee. Even 404 on recovery must stop, never resubmit.
            JsonObject operation = resumed ? readFeedOperation(api, slot, id)
                    : submitFeedOperation(api, file, entry, request, slot);
            id = PnpInventoryApi.required(entry, "id");
            long deadline = System.nanoTime() + completionTimeoutMilliseconds * 1_000_000L;
            while (true) {
                if (!id.equals(PnpInventoryApi.required(operation, "id"))) { throw new IOException("Operation ID mismatch."); }
                PnpInventoryApi.validateFeedResult(operation, request);
                String state = PnpInventoryApi.required(operation, "state");
                if ("succeeded".equals(state)) { break; }
                if (java.util.Arrays.asList("failed", "cancelled", "reconciled").contains(state)) {
                    Files.delete(file);
                    Logger.warn("PnPInventory slot {} operation {} ended as {}; saved request cleared", slot, id, state);
                    throw new ResolvedFeedException("Slot " + slot + " feed ended as " + state + " (operation " + id
                            + ")." + api.operationErrorCode(operation)
                            + " Saved request cleared. Check the feeder and tape position, then press Feed to start a new operation.");
                }
                if (!java.util.Arrays.asList("queued", "dispatched", "running").contains(state)) {
                    throw new IOException("Slot " + slot + " feed outcome is uncertain or unrecognized. Operation: " + id
                            + "." + api.operationErrorCode(operation)
                            + " Verify the tape position and resolve the operation in PnPInventory. Feed will check the saved operation.");
                }
                if (System.nanoTime() >= deadline) {
                    throw new IOException("Slot " + slot + " feed is still " + state + " after the wait limit (operation "
                            + id + "). Press Feed to check the saved operation without requesting another advance.");
                }
                Thread.sleep(pollIntervalMilliseconds);
                operation = readFeedOperation(api, slot, id);
            }
            entry.addProperty("hardwareComplete", true);
            persistIntent(file, entry);
            Logger.info("PnPInventory slot {} hardware completed; recording separate stock adjustment", slot);
        }
        try {
            PnpInventoryStock.record(api, PnpInventoryApi.object(entry.get("adjustment"), "saved stock adjustment"));
        }
        catch (IOException e) {
            throw new IOException("Slot " + slot + " advanced (operation " + PnpInventoryApi.required(entry, "id")
                    + "), but the stock update could not be confirmed. " + e.getMessage()
                    + " Check stock in PnPInventory, then press Feed to retry the saved stock update without advancing tape.", e);
        }
        // Caller acknowledges only after settling/vision; adjustment replay remains exactly-once.
    }

    public static final class ResolvedFeedException extends IOException {
        ResolvedFeedException(String message) { super(message); }
    }

    private JsonObject submitFeedOperation(PnpInventoryApi api, Path file, JsonObject entry, JsonObject request, int slot)
            throws Exception {
        try {
            return postOperation(api, file, entry, request);
        }
        catch (ResolvedFeedException e) {
            throw e;
        }
        catch (PnpInventoryApi.HttpFailure e) {
            if (e.status == 401 || e.status == 403) {
                Files.delete(file);
                throw new ResolvedFeedException("PnPInventory denied permission to start the feed for slot " + slot
                        + " (HTTP " + e.status + "). "
                        + (e.status == 401 ? "Log in from the actuator settings." : "Check the account's feed permissions.")
                        + " Then press Feed to start a new operation.");
            }
            throw unconfirmedFeedSubmission(entry, slot, e);
        }
        catch (IOException e) {
            throw unconfirmedFeedSubmission(entry, slot, e);
        }
    }

    private IOException unconfirmedFeedSubmission(JsonObject entry, int slot, IOException cause) throws IOException {
        return new IOException("Slot " + slot + " feed submission could not be confirmed (operation "
                + PnpInventoryApi.required(entry, "id") + "). " + cause.getMessage()
                + " Press Feed to check the saved operation before another advance.", cause);
    }

    private JsonObject readFeedOperation(PnpInventoryApi api, int slot, String id) throws Exception {
        try {
            return api.request("GET", "operations/" + PnpInventoryApi.segment(id), null);
        }
        catch (IOException e) {
            if (e instanceof PnpInventoryApi.HttpFailure && ((PnpInventoryApi.HttpFailure) e).status == 404) {
                throw new IOException("PnPInventory has no record of the saved feed for slot " + slot + " (operation "
                        + id + "). The tape may have moved. Verify the outcome with the backend before trying another feed.", e);
            }
            throw new IOException("Could not check the saved feed for slot " + slot + " (operation " + id + "). "
                    + e.getMessage() + " Press Feed to check again.", e);
        }
    }

    private JsonObject postOperation(PnpInventoryApi api, Path file, JsonObject entry, JsonObject request)
            throws Exception {
        try {
            return api.request("POST", "operations", request);
        }
        catch (PnpInventoryApi.HttpFailure e) {
            if (!e.duplicateOperationId) { throw e; }
        }

        String previousId = PnpInventoryApi.required(entry, "id");
        String newId = UUID.randomUUID().toString();
        entry.addProperty("id", newId);
        request.addProperty("id", newId);
        persistIntent(file, entry);
        Logger.info("PnPInventory operation {} rejected as a duplicate. Retrying once as {}", previousId, newId);
        try {
            return api.request("POST", "operations", request);
        }
        catch (PnpInventoryApi.HttpFailure e) {
            if (!e.duplicateOperationId) { throw e; }
            Files.delete(file);
            throw new ResolvedFeedException("PnPInventory also rejected replacement operation " + newId
                    + " as a duplicate UUID. Saved request cleared. Try the action again.");
        }
    }

    JsonObject readIntent(Path file) throws IOException {
        try {
            return PnpInventoryApi.object(new JsonParser().parse(Files.readString(file)), "saved feed");
        }
        catch (RuntimeException e) {
            Logger.warn("PnPInventory saved feed is invalid; it has been preserved for recovery");
            throw new IOException("Saved PnPInventory feed is invalid. Restore the journal from backup or reconcile with the backend before feeding.");
        }
    }

    void persistIntent(Path file, JsonObject entry) throws Exception {
        Path temporary = Files.createTempFile(file.getParent(), "operation-", ".tmp");
        try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
            ByteBuffer bytes = StandardCharsets.UTF_8.encode(entry.toString());
            while (bytes.hasRemaining()) {
                channel.write(bytes);
            }
            channel.force(true);
        }
        Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    public synchronized void clearResolvedFeed(String caller, int slot) throws Exception {
        Path file = journal(caller);
        if (!Files.exists(file)) {
            throw new IOException("There is no saved feed request.");
        }
        JsonObject entry = readIntent(file);
        PnpInventoryApi api = api();
        if (!api.getBaseAddress().equals(PnpInventoryApi.required(entry, "endpoint"))
                || slot != PnpInventoryApi.integer(entry, "slot")) {
            throw new IOException("Restore the original endpoint and slot before resolving this request.");
        }
        String id = PnpInventoryApi.required(entry, "id");
        JsonObject operation = api.request("GET", "operations/" + PnpInventoryApi.segment(id), null);
        String state = PnpInventoryApi.required(operation, "state");
        if (!id.equals(PnpInventoryApi.required(operation, "id"))
                || !("failed".equals(state) || "cancelled".equals(state) || "reconciled".equals(state))) {
            throw new IOException("Only a failed, cancelled or backend-reconciled operation can be cleared. Current state: " + state);
        }
        Files.delete(file);
        Logger.info("PnPInventory resolved feed cleared for slot {}", slot);
    }

    synchronized void acknowledgeFeed(String caller) throws Exception {
        Files.deleteIfExists(journal(caller));
    }

    @Override
    public boolean isDriverless() { return true; }

    @Override
    protected void driveActuation(double value) throws Exception {
        if (!Double.isFinite(value) || value != Math.rint(value)) {
            throw new IllegalArgumentException("Actuator value must be an integer slot number.");
        }
        validateSlot((int) value);
        String caller = "manual-slot-" + (int) value;
        Assignment assignment = hasPendingFeed(caller) ? null : getAssignment((int) value);
        feed(caller, (int) value, assignment, false);
        acknowledgeFeed(caller);
    }

    @Override
    protected void driveActuation(String value) throws Exception { driveActuation(Double.parseDouble(value)); }

    @Override
    protected void driveActuation(boolean value) throws Exception {
        throw new IllegalArgumentException("Use a numeric slot number, not a Boolean actuation.");
    }

    @Override
    public Wizard getConfigurationWizard() { return new PnpInventoryActuatorConfigurationWizard(this); }
}
