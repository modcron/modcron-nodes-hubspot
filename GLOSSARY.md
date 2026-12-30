# Glossary

The words the HubSpot plugin uses in its code, help texts, errors and docs. Modcron's own words (node, trigger, flow,
service, alarm, simulated, working memory) mean what the Modcron Node API says they mean. The plugin kit's words (saved
place, outage, refused sign-in, operator must change something, no resend once sent, answer cap, try) mean what the [plugin kit's
glossary](https://github.com/modcron/modcron-plugin-kit/blob/main/GLOSSARY.md) says.

**Account** — A HubSpot account service (`hubspot-account`): a private app's access token and the API server it is
reached through. Nodes name the service and hold no token. _Avoid_: connection, login, API key (HubSpot's old API keys no
longer work), portal (HubSpot's older word for an account).

**API server** — Where the calls go: HubSpot's own (`https://api.hubapi.com`) unless a gateway stands in front of it.
_Avoid_: base URL, endpoint, host.

**Association** — A link between two records of any two object types (a contact and a company, a deal and a contact).
HubSpot Associate makes one: HubSpot's default association between the two object types, or one named by an association
type id. Making a link that exists already changes nothing. _Avoid_: relation, connection.

**Association type id** — The number HubSpot gives a kind of association (1 is contact to company, 3 is deal to contact),
with its category (`HUBSPOT_DEFINED`, `USER_DEFINED`, `INTEGRATOR_DEFINED`). _Avoid_: label id.

**Batch** — Up to 100 records in one create, update or delete request: HubSpot may make some and refuse others, and the
error says which are known done. More than 100 are refused before anything is sent. _Avoid_: bulk, chunk.

**Change** — What HubSpot In says about a record it sends: `created` (a record it had not sent, made inside the window)
or `updated` (any other). _Avoid_: event, kind.

**Changed-time property** — The property that says when a record last changed: `lastmodifieddate` for contacts,
`hs_lastmodifieddate` for every other object type. HubSpot In searches on it. _Avoid_: timestamp field, updated-at.

**Custom object** — An object type the account made, named by its name (`pets`), its API name (`p_pets`,
`p12345678_pets`) or its object type id (`2-12345678`). _Avoid_: custom entity.

**Delete** — HubSpot's delete, which is an archive: the record leaves the CRM's lists and searches, and HubSpot can
restore it for a while. The node is HubSpot Delete; words that say what happened say *archived*. _Avoid_: remove, purge.

**Largest record count** — The most records one search returns (1 to 10,000, which is all HubSpot gives to one search). The
result says `truncated: true` only when HubSpot had more. _Avoid_: limit, page size (a page is 100).

**Object type** — A kind of CRM record: contacts, companies, deals, tickets, or a custom object. _Avoid_: entity, table,
resource.

**Place (HubSpot In)** — The saved place: a window, not one time. `from` is the start of the window (nothing older is ever
sent) and `seen` lists the records already sent whose change lies inside it, with the time of the change sent. It reaches
30 s back from the newest change sent, so a change that HubSpot's search shows a little late is still sent, and holds at
most 1,000 records. It belongs to one object type and changed-time property (its scope); a place of another is not used.
_Avoid_: cursor, offset (HubSpot's word for a page's token only: `after`).

**Property** — A named value of a record (`email`, `firstname`), by its internal name. A record is `{id, properties,
createdAt, updatedAt, archived}`. _Avoid_: field, column, attribute.

**Rate limit** — HubSpot's limits on calls. The nodes keep to the one they can see before HubSpot has to say so: 5
searches a second to an account (a turn every 225 ms, shared by all the nodes of the server). The others (calls in 10
seconds by tier, calls a day) are met with HubSpot's 429 and the wait it asks for; a daily limit is not waited for.
_Avoid_: throttle (alone), quota.

**Record** — One contact, company, deal, ticket or custom object, with an id (a number). _Avoid_: object (that is the
object type), row, entry.

**Search** — HubSpot's search of an object type: filters on properties (all of them, or any one), a text, a sort, pages.
It shows a record a few seconds after it was made or changed. _Avoid_: query (alone), find, list.

**Unique property** — A property whose values are unique (`email` for contacts, `domain` for companies by convention, or a
custom property made unique). HubSpot Get and Update can find a record by it instead of by id; a create that repeats a
unique value is refused as a duplicate, and the error names the id that is there. _Avoid_: key, natural key.
