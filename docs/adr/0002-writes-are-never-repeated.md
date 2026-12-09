# 0002 A create, update or delete is never repeated once it may have reached HubSpot
**Status:** Accepted

**Context:** HubSpot has no idempotency key for creates and updates. A create whose answer is lost (a timeout, a dropped
connection, a 5xx from a gateway) may have made the record, and a repeat would make it twice.

**Decision:** Creates are POSTs, updates PATCHes (batches POSTs), through the kit's client, which never sends them again once
they may have reached the service; only a 429 (HubSpot did nothing) is waited out and sent again. Deletes (archives) go
through `batch/archive`, also for one record: one request and one report of what is known done serve one record and a hundred. A request is one batch of
at most 100 records, never several: nothing can be half-sent by the node. When the answer is lost or cannot be read, the error
says that none of the records is known done and that any may have been, and to check HubSpot before sending them again. When
HubSpot answers but names failures, the error says which records are known done (their ids). Rejected: retrying creates
(duplicates cannot be taken back quietly); splitting more than 100 records into several requests (a failure in the middle
would need a report of what was sent, and the flow can split with its own loop); a key of our own in a property (it needs a
property in every account).

**Consequences:** A lost answer is an error, not a duplicate. A flow that must make sure looks (HubSpot Search or Get by a
unique value) and sends again on its own terms. Linking two records (HubSpot Associate) is a PUT that changes nothing the
second time, so it is marked idempotent and sent again after a lost answer.
