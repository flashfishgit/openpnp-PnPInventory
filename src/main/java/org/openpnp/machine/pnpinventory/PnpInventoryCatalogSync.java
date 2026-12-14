package org.openpnp.machine.pnpinventory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.openpnp.model.Configuration;
import org.openpnp.model.Length;
import org.openpnp.model.LengthUnit;
import org.openpnp.model.Part;
import org.openpnp.spi.Feeder;
import org.pmw.tinylog.Logger;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

/** Backend v0.15 CRUD sync. Individual writes are visible; this is not an atomic import. */
final class PnpInventoryCatalogSync {
    private final PnpInventoryActuator actuator;
    PnpInventoryCatalogSync(PnpInventoryActuator actuator) { this.actuator = actuator; }

    String sync() throws Exception {
        synchronized (PnpInventoryCatalogSync.class) { return syncLocked(); }
    }

    private String syncLocked() throws Exception {
        PnpInventoryApi api = actuator.api();
        if (Files.exists(actuator.journal("catalog-sync"))) {
            throw new IOException("A legacy import intent is pending. Reconcile it against the old backend before migrating; v0.15 has no import API.");
        }
        Path file = actuator.journal("catalog-crud");
        Map<String, JsonObject> pending = pendingWrites(file, api);
        JsonArray items = new JsonArray();
        for (JsonElement entry : snapshot()) {
            JsonObject item = entry.getAsJsonObject();
            JsonObject saved = pending.get(itemKey(item));
            items.add(saved != null && item.get("managed").equals(saved.get("managed")) ? saved : item);
        }
        JsonObject intent = new JsonObject();
        intent.addProperty("endpoint", api.getBaseAddress());
        intent.add("items", items);

        for (JsonElement entry : items) {
            JsonObject item = entry.getAsJsonObject();
            String route = PnpInventoryApi.required(item, "route");
            String id = PnpInventoryApi.required(item, "id");
            String readPath = route + "/" + PnpInventoryApi.segment(id);
            boolean metadata = "feeder-metadata".equals(route);
            if (metadata) { readPath = "feeders/" + PnpInventoryApi.segment(id) + "/metadata"; }
            PnpInventoryApi.Response current = null;
            try { current = api.exchange("GET", readPath, null, null); }
            catch (PnpInventoryApi.HttpFailure e) { if (e.status != 404) { throw e; } }
            if (current != null && !id.equals(PnpInventoryApi.required(current.body, metadata ? "feederId" : "id"))) {
                throw new IOException("Backend returned another catalog resource; saved sync retained.");
            }
            JsonObject managed = item.getAsJsonObject("managed");
            boolean registration = "feeders".equals(route);
            if (current == null && item.has("request") && "PUT".equals(PnpInventoryApi.required(item, "method"))) {
                // A fresh lookup confirmed that the desired record needs to be created again.
                clearWrite(item);
            }
            if (current != null && registration) {
                if (!id.equals(PnpInventoryApi.required(current.body, "id"))
                        || !"external".equals(PnpInventoryApi.required(current.body, "kind"))) {
                    throw new IOException("Mapped feeder identity/type conflict.");
                }
            }
            else if (current == null || !matches(current.body, managed)) {
                if (!item.has("request")) {
                    if (current == null && metadata) { throw new IOException("Registered feeder metadata is missing."); }
                    JsonObject body = current == null ? defaults(route) : writable(route, current.body);
                    for (Map.Entry<String, JsonElement> field : managed.entrySet()) { body.add(field.getKey(), field.getValue()); }
                    if (current == null) { body.addProperty("id", id); }
                    item.addProperty("method", current == null ? "POST" : "PUT");
                    item.addProperty("path", current == null ? route : readPath);
                    if (current != null) {
                        if (current.etag == null || current.etag.isEmpty()) { throw new IOException("Backend omitted the resource ETag."); }
                        item.addProperty("etag", current.etag);
                    }
                    item.add("request", body);
                    actuator.persistIntent(file, intent);
                }
                // Replay a pending replacement with its original ETag.
                if (current != null && "POST".equals(PnpInventoryApi.required(item, "method"))) {
                    throw new IOException("Existing catalog record differs from the saved creation; resolve the conflict.");
                }
                api.exchange(PnpInventoryApi.required(item, "method"), PnpInventoryApi.required(item, "path"),
                        item.getAsJsonObject("request"), item.has("etag") ? PnpInventoryApi.required(item, "etag") : null);
                // If the write response is lost, the next sync checks the resource before retrying.
                PnpInventoryApi.Response verified = api.exchange("GET", readPath, null, null);
                if (!matches(verified.body, item.getAsJsonObject("request"))) {
                    throw new IOException("Backend did not retain the catalog write; saved request retained.");
                }
            }
            if (item.has("request")) {
                clearWrite(item);
                actuator.persistIntent(file, intent);
            }
        }
        Files.deleteIfExists(file);
        Logger.info("PnPInventory catalog CRUD sync completed: {} resources", items.size());
        return "Synced " + items.size() + " catalog resources. Geometry, nozzle tips and profiles stay in OpenPnP.";
    }

    private Map<String, JsonObject> pendingWrites(Path file, PnpInventoryApi api) throws IOException {
        Map<String, JsonObject> pending = new HashMap<>();
        if (!Files.exists(file)) { return pending; }

        JsonObject saved = actuator.readIntent(file);
        if (!api.getBaseAddress().equals(PnpInventoryApi.required(saved, "endpoint"))) {
            throw new IOException("Restore the original backend address to finish catalog sync.");
        }
        JsonArray items = PnpInventoryApi.items(saved);
        // Older journals also stored requests for completed items. Only reuse unfinished writes.
        long start = saved.has("index") ? PnpInventoryApi.integer(saved, "index") : 0;
        if (start < 0 || start > items.size()) { throw PnpInventoryApi.invalid("index"); }
        for (int index = (int) start; index < items.size(); index++) {
            JsonObject item = PnpInventoryApi.object(items.get(index), "catalog item");
            if (item.has("request")) { pending.put(itemKey(item), item); }
        }
        return pending;
    }

    private static String itemKey(JsonObject item) throws IOException {
        return PnpInventoryApi.required(item, "route") + "/" + PnpInventoryApi.required(item, "id");
    }

    private static void clearWrite(JsonObject item) {
        item.remove("method");
        item.remove("path");
        item.remove("etag");
        item.remove("request");
    }

    // Millimetres: tolerate serialization round-off, not meaningful geometry changes.
    private static final java.math.BigDecimal DIMENSION_EPSILON_MM = new java.math.BigDecimal("0.000000001");

    private static boolean matches(JsonObject actual, JsonObject desired) {
        for (Map.Entry<String, JsonElement> field : desired.entrySet()) {
            JsonElement expected = field.getValue();
            JsonElement received = actual.get(field.getKey());
            if (java.util.Arrays.asList("bodyWidthMm", "bodyHeightMm", "heightMm", "defaultFeedPitchMm")
                    .contains(field.getKey()) && expected.isJsonPrimitive() && expected.getAsJsonPrimitive().isNumber()) {
                // Do not coerce strings, missing fields or null into numbers.
                if (received == null || !received.isJsonPrimitive() || !received.getAsJsonPrimitive().isNumber()
                        || !Double.isFinite(expected.getAsDouble()) || !Double.isFinite(received.getAsDouble())) { return false; }
                try {
                    if (expected.getAsBigDecimal().subtract(received.getAsBigDecimal()).abs()
                            .compareTo(DIMENSION_EPSILON_MM) > 0) { return false; }
                }
                catch (NumberFormatException e) { return false; }
            }
            else if (!expected.equals(received)) { return false; }
        }
        return true;
    }

    private static String[] fields(String route) {
        if ("packages".equals(route)) { return new String[] {"name", "description", "bodyWidthMm", "bodyHeightMm", "defaultFeedPitchMm"}; }
        if ("parts".equals(route)) { return new String[] {"packageId", "ownerUserId", "name", "notes", "defaultContainerKind", "manufacturerPartNumber", "heightMm", "stockTracked", "lowStockThreshold"}; }
        return new String[] {"name", "description", "ownerUserId", "enabled"};
    }

    private static JsonObject writable(String route, JsonObject source) throws IOException {
        JsonObject result = new JsonObject();
        for (String field : fields(route)) {
            if (!source.has(field)) { throw PnpInventoryApi.invalid(field); }
            result.add(field, source.get(field));
        }
        return result;
    }

    private static JsonObject defaults(String route) {
        JsonObject result = new JsonObject();
        if ("packages".equals(route)) { result.add("defaultFeedPitchMm", JsonNull.INSTANCE); }
        if ("parts".equals(route)) {
            result.add("ownerUserId", JsonNull.INSTANCE);
            result.add("manufacturerPartNumber", JsonNull.INSTANCE);
            result.addProperty("notes", "");
            result.addProperty("defaultContainerKind", "reel");
            result.addProperty("stockTracked", true);
            result.addProperty("lowStockThreshold", 0);
        }
        return result;
    }

    private JsonArray snapshot() throws Exception {
        Configuration config = Configuration.get();
        PnpInventoryMappings mappings = new PnpInventoryMappings(actuator);
        JsonArray result = new JsonArray();
        for (org.openpnp.model.Package pkg : config.getPackages()) {
            JsonObject data = new JsonObject();
            data.addProperty("name", pkg.getId());
            data.addProperty("description", pkg.getDescription() == null ? "" : pkg.getDescription());
            data.add("bodyWidthMm", JsonNull.INSTANCE);
            data.add("bodyHeightMm", JsonNull.INSTANCE);
            if (pkg.getFootprint() != null && pkg.getFootprint().getUnits() != null) {
                double factor = new Length(1, pkg.getFootprint().getUnits()).convertToUnits(LengthUnit.Millimeters).getValue();
                dimension(data, "bodyWidthMm", pkg.getFootprint().getBodyWidth() * factor);
                dimension(data, "bodyHeightMm", pkg.getFootprint().getBodyHeight() * factor);
            }
            add(result, "packages", mappings.backendId("package", pkg.getId(), true), data);
        }
        for (Part part : config.getParts()) {
            if (part.getPackage() == null || config.getPackage(part.getPackage().getId()) == null) {
                throw new IOException("Assign an existing OpenPnP package to part " + part.getId());
            }
            JsonObject data = new JsonObject();
            data.addProperty("name", part.getName() == null || part.getName().isEmpty() ? part.getId() : part.getName());
            data.addProperty("packageId", mappings.backendId("package", part.getPackage().getId(), true));
            data.add("heightMm", JsonNull.INSTANCE);
            if (!part.isPartHeightUnknown()) { dimension(data, "heightMm", part.getHeight().convertToUnits(LengthUnit.Millimeters).getValue()); }
            add(result, "parts", mappings.backendId("part", part.getId(), true), data);
        }
        for (Feeder feeder : config.getMachine().getFeeders()) {
            if (!(feeder instanceof PnpInventoryPassiveFeeder)
                    || ((PnpInventoryPassiveFeeder) feeder).getInventoryConsumption().getInventoryActuator() != actuator) { continue; }
            String id = mappings.backendId("feeder", feeder.getId(), true);
            JsonObject data = new JsonObject();
            data.addProperty("name", feeder.getName());
            data.addProperty("description", "OpenPnP external feeder");
            data.addProperty("kind", "external");
            data.add("busId", JsonNull.INSTANCE);
            data.add("fbusAddress", JsonNull.INSTANCE);
            add(result, "feeders", id, data);
            JsonObject metadata = new JsonObject();
            metadata.addProperty("name", feeder.getName());
            metadata.addProperty("enabled", feeder.isEnabled());
            add(result, "feeder-metadata", id, metadata);
        }
        return result;
    }

    private static void dimension(JsonObject object, String field, double value) throws IOException {
        if (!Double.isFinite(value) || value < 0) { throw new IOException("Invalid catalog dimension " + field); }
        object.addProperty(field, value);
    }

    private static void add(JsonArray items, String route, String id, JsonObject data) {
        JsonObject item = new JsonObject();
        item.addProperty("route", route);
        item.addProperty("id", id);
        item.add("managed", data);
        items.add(item);
    }
}
