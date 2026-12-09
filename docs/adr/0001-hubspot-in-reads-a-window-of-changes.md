# 0001 HubSpot In reads a window of changes, not one time
**Status:** Accepted

**Context:** HubSpot In finds changes by searching for records whose last-modified time is not before a saved time. Many
records can share one millisecond, and HubSpot's search is built from an index that shows a record a little after it was
made or changed. A saved single time would either repeat the records that share it or lose the ones that appear late.

**Decision:** The saved place is a window: its start, 30 s before the newest change sent, and the records already sent
inside it, with the time of the change sent (at most 1,000; a larger burst narrows the window from the old end, never past
the newest change). Each poll asks for changes from the window's start, oldest first, and sends the records not seen at that
very time. Pages are followed by asking again from the time the last page ended at, and with HubSpot's `after` token only
when a whole page shares one millisecond. Rejected: one saved time (repeats or loses); asking in a window of fixed length
(loses what a long outage left behind); `after` tokens kept between polls (they go stale as records move in the sort).

**Consequences:** A change that HubSpot's search shows more than 30 s late is not sent. Each poll reads again the last 30 s
of changes before the news, so a sustained burst of many changes a second costs several searches per poll, within the 5 a
second HubSpot allows an account. A restart or an upgrade loses and repeats nothing, because the place is saved only after
the Modcron messages of a page were sent.
