package org.openpnp.machine.pnpinventory;

import java.io.IOException;
import java.util.UUID;
import com.google.gson.JsonObject;

/** Explicit stock accounting through the public backend, separate from physical movement. */
final class PnpInventoryStock {
    static JsonObject adjustment(JsonObject inventory, String container, String part, String reason) throws Exception {
        long revision = PnpInventoryApi.integer(inventory, "revision");
        if (!container.equals(PnpInventoryApi.required(inventory, "containerId"))
                || !part.equals(PnpInventoryApi.required(inventory, "partId"))) {
            throw new IOException("The inventory container or part no longer matches the feeder assignment.");
        }
        if (!"confirmed".equals(PnpInventoryApi.required(inventory, "confidence")) || revision < 0) {
            throw new IOException("The backend could not confirm the inventory balance. Check the container in PnPInventory.");
        }
        if (PnpInventoryApi.integer(inventory, "available") < 1) {
            throw new IOException("The assigned container has no available stock. Refill or update the container in PnPInventory.");
        }
        JsonObject body = new JsonObject();
        body.addProperty("id", UUID.randomUUID().toString());
        body.addProperty("containerId", container);
        body.addProperty("delta", -1);
        body.addProperty("reason", reason);
        body.addProperty("expectedInventoryRevision", revision);
        return body;
    }

    static void record(PnpInventoryApi api, JsonObject body) throws Exception {
        JsonObject result = api.request("POST", "inventory-adjustments", body);
        for (String field : new String[] {"id", "containerId"}) {
            if (!PnpInventoryApi.required(body, field).equals(PnpInventoryApi.required(result, field))) {
                throw new IOException("Stock adjustment acknowledgement mismatch; saved request retained.");
            }
        }
        if (PnpInventoryApi.integer(result, "delta") != -1
                || PnpInventoryApi.integer(result, "inventoryRevision") <= PnpInventoryApi.integer(body, "expectedInventoryRevision")) {
            throw new IOException("Backend did not confirm the separate stock debit.");
        }
        PnpInventoryApi.required(result, "movementId");
    }
}
