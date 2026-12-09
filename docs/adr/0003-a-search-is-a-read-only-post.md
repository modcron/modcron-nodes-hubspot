# 0003 A search is a POST marked read-only
**Status:** Accepted

**Context:** HubSpot's search is a POST with the filters in its body, though it changes nothing. The kit's HTTP client sends a
POST at most once after it may have reached the service.

**Decision:** The search request is marked read-only in the kit, which then sends it again after a lost connection or a
gateway error as it does a GET, and says plain words when it fails. Linking two records (a PUT that does the same the second
time) is marked idempotent likewise. Creates, updates and archives carry no mark.

**Consequences:** A search survives a dropped connection. The mark must stay off any request that changes anything.
