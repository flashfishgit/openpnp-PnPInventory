package org.openpnp.machine.pnpinventory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.openpnp.model.Configuration;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/** Client-owned source identities scoped to the configured public backend URL. */
final class PnpInventoryMappings {
    private final PnpInventoryActuator actuator;
    private final Path file;

    PnpInventoryMappings(PnpInventoryActuator actuator) throws Exception {
        this.actuator = actuator;
        Path directory = Configuration.get().getConfigurationDirectory().toPath().resolve("pnpinventory-mappings");
        Files.createDirectories(directory);
        String key = UUID.nameUUIDFromBytes(actuator.api().getBaseAddress().getBytes(StandardCharsets.UTF_8)).toString();
        file = directory.resolve(key + ".json");
    }

    synchronized String backendId(String kind, String source, boolean create) throws Exception {
        synchronized (PnpInventoryMappings.class) {
            JsonObject root = Files.exists(file) ? actuator.readIntent(file) : new JsonObject();
            JsonObject entries = root.has(kind) ? PnpInventoryApi.object(root.get(kind), kind) : new JsonObject();
            if (entries.has(source)) { return PnpInventoryApi.required(entries, source); }
            if (!create) { return null; }
            String id = UUID.randomUUID().toString();
            entries.addProperty(source, id);
            root.add(kind, entries);
            actuator.persistIntent(file, root);
            return id;
        }
    }

    String localId(String kind, String backendId) throws Exception {
        synchronized (PnpInventoryMappings.class) {
            if (!Files.exists(file)) { return backendId; }
            JsonObject root = actuator.readIntent(file);
            if (!root.has(kind)) { return backendId; }
            String found = null;
            for (java.util.Map.Entry<String, JsonElement> entry : root.getAsJsonObject(kind).entrySet()) {
                if (backendId.equals(entry.getValue().getAsString())) {
                    if (found != null) { throw new IOException("Ambiguous local PnPInventory mapping."); }
                    found = entry.getKey();
                }
            }
            return found == null ? backendId : found;
        }
    }
}
