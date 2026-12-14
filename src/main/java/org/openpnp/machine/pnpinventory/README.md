# PnpInventory vision feeder

Select `PnpInventoryFeederAutoVision` when adding a feeder. This package contains
independent copies of the Bamboo auto-vision feeder, its vision base class, and
its configuration wizard. Common OpenPnP vision utilities and pipeline resources
remain shared.

Enable **Feed after pick** in **PnpInventory Feed Timing** to pick from already
loaded tape before advancing it. Vision follows the configured calibration
trigger and detects sprocket holes to calculate the part position, as in Bamboo.
The job processor picks and retracts the nozzle, then the feeder advances the tape
when all parts in the current feed cycle have been picked. Part pitch larger than
feed pitch causes multiple actuations. The optional Post Pick actuator runs last.
With the checkbox off, the original feed-before-pick sequence is used.

**Feed delay (ms)** defaults to zero. It waits after each feed actuation, including
between multiple advances, before further vision or the Post Pick actuator. Set
it to the time your feeder needs to complete its movement. This is a fixed wait,
not a hardware ready-signal timeout. Both settings are saved in machine.xml.

Start reverse mode with tape already positioned for a complete pick cycle and
reset the feed count when loading tape. Automatic part return is disabled in
reverse mode because tape may already have advanced after picking. If a deferred
advance fails, retries stop to avoid advancing an uncertain tape position. Check
and restore the tape position and feed count, then apply Feed after pick off and
apply it on again to clear the fault.

## PnPInventory backend REST integration (PDF v0.15)

All HTTP calls go to the **public backend**, normally port 8080 under `/api/v1`.
Never configure the private database service as the actuator endpoint. OpenPnP
sends no SQL or F-Bus frames. See the complete
[REST API usage guide](../../../../../../../doc/PnPInventory_REST_API_Usage.md)
for requests, recovery and migration details.

### Setup

1. Add a **PnpInventoryActuator**, enter the backend address/port and log in.
   Passwords are not saved; the bearer token is reused until expiry/revocation.
2. Define packages and parts in OpenPnP and use **Sync catalog**. Supported fields
   are created or updated through backend CRUD. Every run checks the current
   catalog, creates missing packages before their parts, and uses exact ETags
   for updates. Removing items in OpenPnP leaves their inventory records intact.
   Keep `pnpinventory-mappings/` in your OpenPnP configuration backups.
3. Create containers and receive stock in PnPInventory. Configure assignments and
   verify hardware configuration through the backend. F-Bus assignment rows can
   remain pending; the backend must verify the exact revision before dispatch.
4. For automatic tape feeders, add **PnpInventorySlotFeeder**, choose the actuator
   and slot (0–254), and use **Sync component**. Configure vision and coordinates.
   Set Bus UUID when more than one bus can contain the address.
5. For strips/loose parts, add **PnpInventoryStripFeeder** or
   **PnpInventoryAdvancedLoosePartFeeder**. Select the actuator and container UUID,
   assign the existing local part, and sync the catalog to register the external
   feeder. Confirm its material assignment in PnPInventory for job use.
6. Verify coordinates and component identity before enabling feeders. Use the
   standard Feeders toolbar Feed/Pick actions for manual tests.

The slot **+** button creates a disabled neighboring placeholder with copied
vision/timing, translated pick/hole coordinates and incremented slot. The initial
spacing defaults to 16 mm; check it against your installation. Sync all slots
scans the bus and refreshes existing placeholders, without creating coordinates.
Stored addresses may be stale after hardware moves; v0.15 has no persisted
connection-update route.

### Pickup and stock

Normal slot picking feeds first; reverse mode picks/retracts before feeding.
Feed starts an advance or finishes a saved one, including in reverse mode. Completion timeout and settling
delay remain per feeder. Reverse mode requires consistently accounted prefetched
material. No Post Pick actuator is used by the slot feeder.

Slot feeds use `feeder.feed` with only container ID, assignment revision and
quantity 1. After hardware success, OpenPnP posts a **separate inventory adjustment**
with delta -1. These two stages are not atomic. HTTP success for a hardware command
alone is not proof of stock accounting.

Strip/loose Feed only prepares a pick. After pickup/retraction and any enabled
vacuum verification, manual and job pickups post an inventory adjustment. A
confirmed negative vacuum result does not debit stock. Rework is a fresh physical
removal with a new adjustment ID. Automatic returns are disabled.

Job plans, lifecycle and placement state remain local. There are no server-side
job, allocation, machine registry, source-mapping or import APIs in v0.15, and the
client does not call them. Unsupported footprint/nozzle-tip/profile data stay
in OpenPnP. Catalog sync is a sequence of individual writes, not a transaction.

### Recovery

Save hardware/stock requests before transmission. After uncertain hardware
submission, resume only GETs the original operation; it never automatically
re-POSTs a feed. Backend 404 after restart requires outcome verification.

Once hardware completion is saved, `stock-pending` recovery retries only the
original stock adjustment, even if the backend has forgotten its hardware result.
Lost adjustment responses can be replayed exactly. Revision conflicts are not
silently rebased. Do not delete a journal to force another physical feed.

Passive feeders retain pickup phase and notification body across restart. Use
Confirm picked/Confirm not picked only after inspecting an uncertain pickup, and
Retry notification after a known pickup. Jobs stop while accounting is unresolved.

Resolve old-version pending imports, job events and hardware intents before
migration. Unsupported legacy requests are preserved and blocked. Catalog UUID
mappings are now local; existing backend records are not guessed by display name.
