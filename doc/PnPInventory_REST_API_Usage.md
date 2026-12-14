# PnPInventory backend REST API used by OpenPnP

Contract: [System Architecture and Interfaces, Version 0.15 Draft](System_Architecture_and_Interfaces.pdf),
dated 2026-11-03. This document describes the implemented OpenPnP client against
sections 2–4, 6, and **7: Backend REST API**.

## Backend boundary

All requests below go to the actuator's configured **public backend**:
`http://<backend-address>:<port>/api/v1/`, or HTTPS when configured.
The default is `http://127.0.0.1:8080/api/v1/`.

OpenPnP does not connect to SQL, open a database file, contact the private database
HTTP service, or construct F-Bus commands. The backend forwards resource writes
and performs hardware operations. Shared resource DTOs do not mean clients should
use the private service. Do not configure the database's development ports
5256/7253 as the actuator destination.

## Changes from the previous API

Version 0.15 removes imports, server-side source mappings, machine registry,
profiles, nozzle-tip/footprint resources, jobs, allocations, snapshots, and job
events. The client no longer calls those endpoints or submits `import.apply`.

- **Sync catalog** uses individual package/part creates and ETag-protected updates.
  It also registers linked external feeders and updates their metadata.
- OpenPnP-to-backend UUID mappings are kept locally and scoped to the backend URL.
- Jobs, placements and rework stay in OpenPnP. Job and manual feeds use the same
  reduced hardware request. Machine discovery fields were removed from the UI.
- A successful hardware feed does **not** prove a stock debit. OpenPnP sends a
  separate `inventory-adjustments` request after confirmed feed completion.
- A hardware retry only reads the retained operation. It never automatically
  retransmits POST after a lost response, timeout, restart, or missing record.
- Stored F-Bus assignments can remain pending even after backend configuration.
  The backend must verify usable configuration for the exact requested revision.

## Transport and errors

Requests use UTF-8 JSON, `Accept: application/json`, and `Content-Type:
application/json` when there is a body. Authenticated calls use the saved user
`Authorization: Bearer <accessToken>`; no shared administrator credential is
substituted. GET and DELETE have no body. Redirects are not followed.

Successful responses must be JSON objects, except logout's empty `204`. PUT uses
the exact ETag returned by GET, including quotation marks; OpenPnP does not derive
an ETag from a revision number. No `Idempotency-Key` header is sent.

The feeder list is unpaginated. The client sends only the documented optional
`busId` filter, never `limit` or `cursor`; a non-null `nextCursor` is rejected.

HTTP errors stop the current action and are logged. 401 requests login; 403
requires permission correction; 409/412/428 require conflict/precondition
resolution. 503/504 and transport timeouts can occur after acceptance. An operation
GET returning 404 is **not** proof that hardware never moved. Malformed JSON,
identity mismatches, unsupported states and invalid field types also stop work.

Logs use OpenPnP's normal logger: request category/status/duration at DEBUG,
lifecycle at INFO, errors at WARN. Tokens, passwords, raw bodies and query values
are not logged. ProblemDetails can contribute recognized problem codes and a
validated UUID request ID, but arbitrary error details are not echoed. Numeric
`Retry-After` is reported for 429; requests are not automatically rescheduled.

## Endpoint inventory

These are the 20 method/path combinations used by this client. Paths are relative
to the configured backend's `/api/v1`.

| Method | Path | Purpose |
| --- | --- | --- |
| GET | `/health` | Test backend/API/database/bus connectivity. |
| POST | `/sessions` | Log in. |
| DELETE | `/sessions/{sessionId}` | Log out and revoke the session. |
| GET | `/packages/{id}` | Read catalog target and ETag; recover a previous write. |
| POST | `/packages` | Create a mapped package. |
| PUT | `/packages/{id}` | Replace supported package fields using If-Match. |
| GET | `/parts/{id}` | Read catalog target/ETag or resolve a container's package. |
| POST | `/parts` | Create a mapped part. |
| PUT | `/parts/{id}` | Replace supported part fields using If-Match. |
| GET | `/feeders` | Resolve stored slot identity or infer a single bus. |
| GET | `/feeders/{id}` | Validate scanned or external feeder identity. |
| POST | `/feeders` | Register an external feeder only. |
| GET | `/feeders/{id}/metadata` | Read external feeder metadata and its ETag. |
| PUT | `/feeders/{id}/metadata` | Update external feeder name/enabled state using If-Match. |
| GET | `/feeders/{id}/assignment` | Read selected container, pitch and assignment revision. |
| GET | `/containers/{id}` | Verify active container and part. |
| GET | `/containers/{id}/inventory` | Read confirmed availability and inventory revision before motion. |
| POST | `/inventory-adjustments` | Record one separately confirmed physical removal. |
| POST | `/operations` | Submit `feeder.feed` or `bus.scan` once. |
| GET | `/operations/{id}` | Poll/read the original hardware result. |

## Login and health

`POST /sessions`:

```json
{"username":"operator1","password":"example-password"}
```

The creation response supplies `id`, `accessToken`, `expiresAt`, and `revoked`.
The client rejects expired/revoked sessions, saves the token/session metadata,
and does not save the password or automatically retry an ambiguous login. Login
lifetime comes from backend policy. Log in again after expiration or revocation.
Logout calls `DELETE /sessions/{id}`; a manually supplied token without a session
ID can only be cleared locally.

Health and login are sent without a bearer token. Health reads `status`
(`ok`/`degraded`), `apiVersion` (`v1`), `database`, and `fbus`
(`connected`/`unavailable`). Catalog access does not require a connected bus.

## Catalog synchronization

OpenPnP persists a snapshot of the supported fields and UUID mappings before
writing. Packages are processed before dependent parts. Each target is read by
its mapped UUID. A missing target is created with POST; an existing target is
updated with PUT and its exact current ETag. PUT never creates a missing record.

### Packages

Creation sends these writable fields plus `id`; replacement omits `id`:

```json
{
  "id":"00000003-1111-4111-8111-000000000003",
  "name":"0603",
  "description":"Chip resistor",
  "bodyWidthMm":1.6,
  "bodyHeightMm":0.8,
  "defaultFeedPitchMm":null
}
```

Name is the OpenPnP package ID. Description and body dimensions come from OpenPnP;
lengths are converted to millimetres. Existing backend `defaultFeedPitchMm` is
preserved; a new record defaults it to null. Unknown body dimensions are null.
Footprint pads, SVG paths, compatibility lists and machine profiles are not sent.

### Parts

```json
{
  "id":"00000004-1111-4111-8111-000000000004",
  "packageId":"00000003-1111-4111-8111-000000000003",
  "ownerUserId":null,
  "name":"10 kOhm resistor",
  "notes":"",
  "defaultContainerKind":"reel",
  "manufacturerPartNumber":null,
  "heightMm":0.5,
  "stockTracked":true,
  "lowStockThreshold":0
}
```

OpenPnP updates name, mapped package ID, and height. It reads and preserves the
other writable backend fields when replacing an existing part. New parts use the
defaults shown. Unknown height is null. No quantities are catalog fields.

### External feeders

PnPInventory strip/loose feeders linked to the actuator are registered with:

```json
{
  "id":"00000006-1111-4111-8111-000000000006",
  "name":"Strip feeder 1",
  "kind":"external",
  "description":"OpenPnP external feeder",
  "busId":null,
  "fbusAddress":null
}
```

Existing registered identities are verified, then name/enabled are synchronized
through the metadata endpoint. Metadata replacement preserves backend description
and owner. OpenPnP never publicly creates an F-Bus feeder: the backend registers
verified hardware during discovery. Catalog sync does not create containers or
assign material to feeders.

### Mapping and recovery

Mappings live under `<OpenPnP configuration>/pnpinventory-mappings/`, keyed by
backend base URL, resource kind and OpenPnP ID. Keep these files in configuration
backups. UUIDs are generated and saved before creation and reused on later syncs.
Component lookup maps backend UUIDs back to existing local part/package IDs;
matching local UUID IDs can also resolve directly. Display names are not used to
guess identity. Changing backend address/port selects a different mapping scope.

Catalog progress and exact requests are saved in `pnpinventory-operations/`.
After an ambiguous create/update, retry first GETs the target. If the saved fields
are already present, it continues without another write. Otherwise it retains the
original create identity or PUT ETag. Dimension comparisons (`bodyWidthMm`,
`bodyHeightMm`, `heightMm`, `defaultFeedPitchMm`) allow an absolute epsilon of
`1e-9 mm` for floating-point round-off in readback and retry checks. Other fields
remain exact; null/missing values and numeric strings are not coerced. A conflict is not silently rebased and a PUT
404 is never changed to a POST. Correct conflicts against the saved intent before
continuing; newer local edits are uploaded in a subsequent sync.

Unlike old imports, **catalog synchronization is not atomic**. Earlier successful
writes remain visible if a later item fails. Missing local items do not delete
backend records. Nozzle tips and unsupported geometry/settings remain local.

## Slot feeders and hardware

A new feed resolves the configured slot (0–254) using the stored feeder list and
optional bus ID. Duplicate slot matches, disabled/uncommissioned identities,
inactive containers, unsupported assignments, or invalid pitch stop the action.
The stored `online` flag is not treated as a live observation.

F-Bus assignments may have `state: "pending"` and `appliedRevision: null` under
v0.15. The client passes the desired revision to the backend; only the backend can
authorize feeding based on verified hardware configuration for that same device
and revision. The client does not pretend to confirm assignments in persistence.

Before dispatch, OpenPnP reads inventory and requires matching container/part,
`confidence: "confirmed"`, `available >= 1`, and a nonnegative revision. It saves
both the hardware request and the separate stock adjustment before sending:

```json
{
  "id":"00000022-1111-4111-8111-000000000022",
  "type":"feeder.feed",
  "feederId":"00000006-1111-4111-8111-000000000006",
  "parameters":{
    "containerId":"00000005-1111-4111-8111-000000000005",
    "expectedAssignmentRevision":4,
    "quantity":1
  }
}
```

Job and manual feeds use this same shape. `jobId`, `cycleId`, and allocation
revision are never sent. The backend must reject an unusable assignment rather
than return success based solely on its stored pending state.

The client polls queued/dispatched/running operations until `succeeded`, validating
operation ID/type. Hardware success does not require or imply `movementId`,
`consumed`, or `inventoryRevision` in the operation result. OpenPnP then durably
marks hardware complete and posts the saved stock adjustment described below.
Only after both stages succeed does normal settling/vision continuation occur.

The feeder completion timeout defaults to 30 seconds; HTTP timeout defaults to
5 seconds per exchange and polling to 200 ms. Direct numeric actuator use has a
30-second completion timeout. The feeder's settling delay remains local.

Use **Feed** in the Feeders tab to start an advance or finish a saved one. This
also applies to a saved advance after a reverse Pick. Normal Pick feeds before
picking. Reverse Pick picks and retracts before feeding and requires correctly
accounted prefetched material.

### Hardware recovery

When a feed returns a confirmed terminal `failed`, `cancelled`, or
backend-`reconciled` state, OpenPnP stops that attempt and clears its local saved
request automatically. The error identifies the slot, operation ID and terminal
state, plus the backend error code when supplied. The backend keeps its operation
history. Stock adjustment starts only
after a successful feed.
Check/correct the feeder, tape position and any stock consequences before trying
again. The next Feed attempt checks assignment and stock afresh and submits a
new operation ID. During a job, OpenPnP pauses and shows the failure even if
the feeder has automatic retries configured.
An old saved failed operation is released the same way when retried. Post-pick
failures also release the deferred local action; restore the prefetched material
before another reverse Pick, or use Feed to advance it explicitly.

| Outcome | Behavior on the next attempt |
| --- | --- |
| Confirmed failed/cancelled/reconciled hardware | New operation after the error has cleared the saved request |
| Confirmed duplicate UUID rejection on submission | Immediately retry once with a fresh UUID |
| Permission denied on submission (401 or 403) | Log in or correct the account permissions, then use Feed to start a new operation |
| Lost response, timeout, other HTTP error, missing operation, uncertain or unknown state | Keep the saved request and query the original operation |
| Hardware succeeded, stock adjustment failed | Use Feed to retry the same stock adjustment only |
| Hardware and stock succeeded, settling or vision failed | Correct the reported problem and use Feed to finish the saved advance |
| Stock/assignment check failed before dispatch | Correct the reported problem and try again |

For feeds and scans, a duplicate UUID rejection is HTTP 409 with an
`application/problem+json` body containing numeric `status: 409` and
`code: "DUPLICATE_OPERATION_ID"`. The backend must use this code only if it
rejected the submitted command before dispatch. OpenPnP saves the replacement
UUID before posting once more. A second explicit duplicate rejection stops the
attempt and clears the local request. Other conflicts keep the saved request.

On a lost POST response, restart or timeout, the saved ID is queried with GET.
**The client does not re-POST the hardware operation.** A 404, unknown state or
uncertain result retains the intent and requires inspection/reconciliation. It
cannot authorize another movement, even if the backend lost its command history.

After hardware completion has been saved, a failed accounting request retries
only the inventory adjustment. A revision conflict blocks continuation and keeps
the original adjustment; it does not fetch a newer revision and silently debit it.
A feed and stock write are separate actions and are not atomic or reserved
across services. Other stock changes can therefore cause a conflict after motion.

### Sync all slots

The actuator submits:

```json
{
  "id":"00000020-1111-4111-8111-000000000020",
  "type":"bus.scan",
  "busId":"00000021-1111-4111-8111-000000000021",
  "parameters":{}
}
```

It polls the original operation (60-second completion limit) and validates
`discoveredFeederIds`/`offlineFeederIds`, then reads discovered feeder records and
assignments. Existing local placeholders are refreshed; empty scanned slots or
assignment 404 clear their part only after the complete refresh validates. Other
API errors preserve existing components. While a scan is pending, retrying reads
its original operation ID and feeds remain blocked. A confirmed terminal scan
failure clears the saved scan and reports its state and ID. **Sync all** can then
start a new scan. Scans do not adjust stock.

The PDF explicitly limits stored address/connection updates. Scan IDs are live,
but mirrored feeder addresses may be old after moving hardware. Verify physical
slot coordinates/addresses before enabling feeders; the API cannot supply an
invented live address projection.

## Strip/loose feeder consumption

These feeders retain their reference pickup/vision behaviour. Feed alone prepares
a pickup and does not debit stock. Sync component reads the configured active
container and resolves its part/package through local mappings.

For production, Sync catalog first registers the external feeder. Configure its
container assignment through the backend/UI. Before a job pick, OpenPnP validates
the mapped external identity (`kind: external`, `commissioningState: not-required`,
enabled) and the matching confirmed assignment/revisions. There is no backend job
lookup or placement plan validation. Manual pickup does not require that production
assignment check.

Before motion, the client saves phase `picking` and the inventory-adjustment body.
After pickup/retraction and any enabled vacuum check succeed, it persists phase
`consumed` and sends the adjustment. A definite negative vacuum check permits a
retry without debit. An ambiguous pickup blocks another attempt until the operator
confirms Picked or Not picked in the recovery UI. With vacuum checks disabled,
successful machine commands are the available pickup evidence.

Manual and job pickups both use:

```json
{
  "id":"00000008-1111-4111-8111-000000000008",
  "containerId":"00000005-1111-4111-8111-000000000005",
  "delta":-1,
  "reason":"OpenPnP job pick from Strip feeder 1",
  "expectedInventoryRevision":12
}
```

Slot feeders use the same adjustment fields with a slot-feed reason, after
hardware completion. Acknowledgements must match `id`, `containerId`, and `delta`,
provide `movementId`, and advance `inventoryRevision`. The backend supports exact
adjustment replay; the client retains the identical request after failure. A new
physical removal gets a new ID, including repeated picks for the same placement.
Retrying notification never repeats the pick. Take-back remains disabled.

## Migration and unsupported features

Resolve pending physical operations and stock notifications before switching
backend versions. Legacy feed journals without separate accounting and legacy
job-event journals are retained and blocked, not reinterpreted as new stock
requests. Legacy import journals block catalog sync until reconciled against the
previous backend. This avoids silently doubling stock changes or hardware moves.

Restore local mapping backups when moving an OpenPnP installation. If existing
backend records predate these local mappings, establish/recover the matching
identities before publishing replacements; the client does not adopt records by
similar display names. Otherwise a new mapping creates new catalog records.

Old machine/job XML attributes remain readable for configuration compatibility
but are not sent to the backend. The removed machine controls and server job
status are no longer required. There is no server job lifecycle or
placement/discard reporting in this API version; OpenPnP owns that state locally.
No assignment writes, stock transfers, automatic returns, user administration,
SSE, direct database endpoints or raw hardware transport are used by this client.

## Source references

- [REST transport](../src/main/java/org/openpnp/machine/pnpinventory/PnpInventoryApi.java)
- [Actuator and hardware journal](../src/main/java/org/openpnp/machine/pnpinventory/PnpInventoryActuator.java)
- [Catalog CRUD sync](../src/main/java/org/openpnp/machine/pnpinventory/PnpInventoryCatalogSync.java)
- [Local mappings](../src/main/java/org/openpnp/machine/pnpinventory/PnpInventoryMappings.java)
- [Separate stock adjustment](../src/main/java/org/openpnp/machine/pnpinventory/PnpInventoryStock.java)
- [Passive feeder consumption](../src/main/java/org/openpnp/machine/pnpinventory/PnpInventoryConsumption.java)
- [Slot feeder](../src/main/java/org/openpnp/machine/pnpinventory/PnpInventorySlotFeeder.java)

## OpenAPI specification

[Download the OpenAPI 3.0 specification](PnPInventory_OpenAPI.yaml) for all 20
backend interfaces used by this integration, including schemas, authentication,
ETag requirements and hardware/stock recovery semantics. It describes the client
usage subset of the public backend API, not private database endpoints.
