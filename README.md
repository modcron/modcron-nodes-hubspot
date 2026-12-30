# modcron-nodes-hubspot

HubSpot nodes for [Modcron](https://github.com/modcron): **HubSpot In** (the new and changed records of an object type) and **HubSpot Get**, **Search**, **Create**, **Update**, **Delete** and **Associate** (contacts, companies, deals, tickets and custom objects of HubSpot's CRM). Plugin id `modcron-nodes-hubspot`. The words the plugin uses are in [GLOSSARY.md](GLOSSARY.md), and the decisions behind its less obvious rules are in [docs/adr/](docs/adr/).

| Node type | Name | What it is |
|---|---|---|
| `hubspot-in` | HubSpot In | a trigger: one Modcron message per record that is new or has changed |
| `hubspot-get` | HubSpot Get | one record, by its id or by a unique property such as an e-mail address |
| `hubspot-search` | HubSpot Search | records that match filters, with chosen properties, sorted, in pages |
| `hubspot-create` | HubSpot Create | one record, or a batch of up to 100 |
| `hubspot-update` | HubSpot Update | change properties of one record, or of a batch of up to 100 |
| `hubspot-delete` | HubSpot Delete | archive one record, or a batch of up to 100 |
| `hubspot-associate` | HubSpot Associate | link two records |
| `hubspot-account` | HubSpot account | the service: a private app's access token |

**Status: beta.** The plugin has **not yet been tried against the real HubSpot**. Its tests run against a stand-in for HubSpot's CRM API (a local server answering with the shapes HubSpot documents), and `api.hubapi.com` is never called by them. Try it with an account of your own (a developer test account is free) and tell us what you find.

**Not in this version:** signing in with **OAuth** (the account is a private app's access token only), webhooks as a way for HubSpot In to hear of changes (it polls), removing a link between records, other HubSpot APIs than the CRM objects and their associations (engagements, lists, workflows ...).

## How it is built

- **On the plugin kit.** Every call goes through [modcron-plugin-kit](https://github.com/modcron/modcron-plugin-kit)'s `KitHttp` (proxy, trust, timeouts, answer caps, secrets blanked, **no resend once sent**), and HubSpot In is a kit `PollingTrigger` (saved place, outage / refused sign-in / stuck handling, alarms). The kit is shaded into the jar and relocated under `com.modcron.nodes.hubspot.kit`. No other library is bundled: the Node API and Jackson come from the server.
- **Needs** Node API 0.7 (`host.httpClient`, `host.simulating()`, `host.memory()`) and a kit that says a request that was sent and whose answer cannot be read **may have been carried out** (`CallFailed.sentButUnread`).
- **Build:** Java 26 or newer, Maven, the Node API and the plugin kit in your local Maven repository (`mvn install` in a checkout of the kit). `mvn verify` runs the tests, which need Modcron's engine and test harness (not public yet).

## The account (`hubspot-account`)

In HubSpot, under **Settings, Integrations, Private Apps**, create a private app and give it the scopes the nodes need, then copy its **access token** (it starts with `pat-`):

| To | Scope |
|---|---|
| read contacts, companies, deals | `crm.objects.contacts.read`, `crm.objects.companies.read`, `crm.objects.deals.read` |
| create, update, delete and link them | the same with `.write` |
| tickets | `tickets` |
| custom objects | `crm.objects.custom.read`, `crm.objects.custom.write` |

Under Services create a **HubSpot account** service and pick it in each node's *Account* field. Nodes hold no token.

| Field | Meaning |
|---|---|
| Private app access token | `pat-…`. A secret field: kept in the server's encrypted secrets file, never shown again, never in a log line, an error, an alarm or a Modcron message. A new token is used from the next poll or Modcron message on, with no reset (also by a trigger that had ended its polling because the old one was refused). |
| API server | `https://api.hubapi.com` unless something stands in front of it |

Each processing node checks the token with HubSpot's account details when it starts; a token HubSpot refuses (401) raises the node's alarm.

**Object type.** Every node takes *Object type*: `contacts`, `companies`, `deals`, `tickets` or `custom object`. A custom object is named in *Custom object* by its name (`pets`), its API name (`p_pets`, or `p12345678_pets` with the account's number) or its object type id (`2-12345678`).

## HubSpot In

One Modcron message per record that is **new or changed**, found by polling (HubSpot cannot call a server that cannot be reached from outside): it searches for the records whose last-modified time is not before the saved place.

| Field | Meaning |
|---|---|
| Object type, Custom object | which records |
| Properties | the properties to send with each record (empty: HubSpot's standard few) |
| Send | `new and changed` (default), `new`, `changed` |
| Start | `from now on` (default: nothing that is already there is sent) or `every record first` (each record there is, oldest change first, as new) |
| Changed-time property | empty: `lastmodifieddate` for contacts, `hs_lastmodifieddate` for the other object types |
| Check every (seconds) | 5 to 86,400, default 60 |

```json
{ "id": "512", "objectType": "contacts",
  "properties": { "email": "ann@example.com", "firstname": "Ann", "lastmodifieddate": "2026-12-08T10:03:00.000Z" },
  "createdAt": "2026-12-08T10:00:00.000Z", "updatedAt": "2026-12-08T10:03:00.000Z", "archived": false,
  "change": "updated", "modifiedTime": "2026-12-08T10:03:00.000Z" }
```

- **A change is sent once, and none is skipped,** also across a restart or an upgrade. The saved place is a *window* of recent changes, not one time, so records that share a millisecond are all sent, and a change that HubSpot's search shows a little late (up to **30 seconds** after the time it carries) is still sent. A change shown later than that is not. The place is saved in the node's context, only after the Modcron messages of a page were sent, and an upgrade keeps it. ([ADR 0001](docs/adr/0001-hubspot-in-reads-a-window-of-changes.md))
- **Paging.** Every poll asks from the saved place and keeps no page token of HubSpot's between polls. Within a poll, pages (100 records) are followed by asking again from the time the last page ended at; only a page whose records all share one millisecond is followed with HubSpot's `after` token. A first start "from now on" reads back until the 30 s window below the newest change is covered.
- **Cost of a burst.** Each poll re-reads the last 30 s of changes before the news. HubSpot allows an account 5 searches a second; the nodes of a server keep to it.
- A record that changed several times between two polls is sent once, as it is then. One made and changed between two polls is `created`. An archived record is not found by a search, so HubSpot In does not send deletions.
- If the object type or the changed-time property is changed, the node reads as on a first run.
- A trigger has no error output, so it says what is wrong in the node's alarm. While HubSpot cannot be reached or answers "not now", it keeps trying: at most a minute after the last try, or at most 15 minutes for "not now". When HubSpot refuses what the node asks for (403, 404, a wrong property name, say) or a setting cannot be used, it keeps trying at most every 5 minutes until that is put right. A longer interval of the node wins over these times. Only a refused token (401) can make it end its polling. While the same token is refused it tries less often, and after at least 5 refused sign-ins over a time that grows with the node's interval (about 22 minutes at 60 seconds) it ends its polling, with its alarm raised, because trying again can do harm. With an interval of 150 seconds or more it does not end its polling at all: it tries at each interval. The node still shows as Enabled when it has ended its polling. Put the token right: the node sees the change at its next look and goes on by itself, with no reset. A reset of the node, a deploy that changes it, an enable, a server restart or an update of the plugin starts it again too: while the token is still refused, it counts from the start. Triggered by hand, it looks at once.

## HubSpot Get

One record by *Record id* (default `{{payload.id}}`), or, with *Find by property* (`email`, say), by the value of that unique property. *Properties* names the properties to return; *Archived records* finds an archived record. The record is written to *Result path* (default `payload.hubspot`) as HubSpot gives it: `{id, properties, createdAt, updatedAt, archived}`. A record that is not there goes to the error output in words.

## HubSpot Search

Filters on properties (`EQ`, `NEQ`, `LT`, `LTE`, `GT`, `GTE`, `BETWEEN`, `IN`, `NOT_IN`, `HAS_PROPERTY`, `NOT_HAS_PROPERTY`, `CONTAINS_TOKEN`, `NOT_CONTAINS_TOKEN`), *A record matches* **all of the filters** (at most 6) or **any one of the filters** (at most 5), a *Text* HubSpot looks for in its searchable properties, *Properties*, one *Sort by*. Result: `{records, count, total, truncated}`.

- **Largest record count** 100 by default, at most 10,000 (all HubSpot gives to one search). `truncated` is `true` only when the count was reached and HubSpot had more. A result over about 4 MB is refused in words, never cut. Parsed records take about 12 times their text in working memory, so on a 128 MB server (16 MB of working memory for a node) about 1.2 MB of answer text fits alone, and about 1 MB beside another search: a larger one is refused in words, never an exit. A search that already holds records never waits for room to read the next page: it asks for fewer records per request, and if even one has no room it is refused in words saying how much it holds. A bigger server holds more.
- **Rate limit.** HubSpot answers 5 searches a second to an account; the nodes of a server share one gate per account (a search every 225 ms). Other limits are met with HubSpot's 429 and its wait.
- HubSpot's search shows a record a few seconds after it was made or changed.
- A search is a POST that changes nothing: it is marked read-only, so after a lost connection or a gateway error it is sent again, as a GET would be. ([ADR 0003](docs/adr/0003-a-search-is-a-read-only-post.md))
- Get and Search read: they run for real also when simulated.

## HubSpot Create, Update, Delete

| Node | Records from | Result |
|---|---|---|
| Create | `payload.properties` (or another path): an object of properties (one record) or a list of 1 to 100 | the record, or `{records, count}` |
| Update | an object of properties (one record, the one in *Record id*) or a list of 1 to 100 `{id, properties}` | the record, or `{records, count}` |
| Delete | empty: the one in *Record id*; or a list of 1 to 100 ids (or objects with an id) | `{records, count}`, each `{id, archived: true}` |

Update finds records by id, or with *Find by property* by a unique property's value. A property not given is left as it is; an empty value clears it. Delete is HubSpot's **archive**: the record leaves the CRM's lists and searches and HubSpot can restore it for a while.

- **A batch is one request**, of at most 100 records. More are refused before anything is sent, in words. HubSpot may make some of a batch and refuse others; the error says how many were done, **which records are known done** (their ids) and why each of the others failed.
- **A write whose answer is lost "may have been carried out", and is never sent again.** If the connection breaks, the time runs out, a gateway answers 5xx or the answer cannot be read, the error says that none of the records is known done and that any may have been, and to check HubSpot before sending them again. Only a 429 (HubSpot did nothing) is waited out, as long as HubSpot asks (`Retry-After`), and sent again, before anything is sent. A daily limit is not waited for. Delete goes through HubSpot's batch archive, also for one record, so that it is never sent again either. ([ADR 0002](docs/adr/0002-writes-are-never-repeated.md))
- **Duplicates.** HubSpot refuses a create that repeats a unique value (an e-mail address). The error names the id of the record that is there: `HubSpot answered 409 (CONFLICT): a record with the same unique value exists already: its id is 301. Update that record (with its id) instead of creating another, or change the value.`
- **Simulated:** nothing is sent. The result shows the operation, the number of records and requests and the first records.

## HubSpot Associate

Links *From record id* of one object type to *To record id* of another (`contacts` to `companies`, `deals` to `contacts` ...). With no *Association type id*, HubSpot's default association between the two object types; with one (and its *Association category*), that association. Linking records that are linked already changes nothing: the request is marked idempotent, so it is sent again if its answer is lost. Simulated: nothing is sent.

## Errors in words

Every failure is said in a sentence that says what to do, with HubSpot's own message after it:

- **401:** the access token was not accepted (wrong, rotated, deleted, or its app switched off): copy it again from the private app.
- **403:** the private app lacks a scope, **named** from HubSpot's answer (`crm.objects.contacts.write`); when HubSpot names none, the scope HubSpot's documentation gives for that object type and call, said to be a guess.
- **404:** no such object type or record. **409:** a duplicate, with the existing id. **400:** HubSpot's message (a property that does not exist, a value of the wrong type). **429:** by HubSpot's policy: the second, the rolling 10 seconds, the day. **5xx:** HubSpot is having trouble.

The access token is blanked in every error, log line and alarm.

## Checked against a stand-in; to be confirmed on a real account

The tests use a stand-in written from HubSpot's documentation, so these points are not yet confirmed on a real account:

- the names of the last-modified properties (`lastmodifieddate` for contacts, `hs_lastmodifieddate` for the others), that a search can filter and sort on them, and that they come back as ISO times with milliseconds;
- that the search index shows a change within 30 s of its time (otherwise HubSpot In would not send it);
- that `GET /account-info/v3/details` works for a private app's token without a scope of its own (it is only used to check the token at start; a 403 or 404 is only logged);
- the shapes of a **batch**'s answers: 201 with `results`, 207 with `results` and `errors` (and that an error of a batch update or archive names the failed ids in `context.ids`), 204 for an archive; what `batch/archive` answers for an id that is not there;
- the 409 message (`... Existing ID: 123`) for a contact whose e-mail exists, in a single create and in a batch;
- the 403 answer's `errors[].context.requiredGranularScopes`, and the scope names (`tickets` for tickets, `crm.objects.custom.*` for custom objects);
- the 429 answers: `policyName` (`SECONDLY`, `TEN_SECONDLY_ROLLING`, `DAILY`) and `Retry-After`, and 5 searches a second;
- custom objects by `p_name`, and the default association endpoint `PUT /crm/v4/objects/{from}/{id}/associations/default/{to}/{toId}`, and the association type ids in the help text;
- that a search over 10,000 records is refused as HubSpot documents (the node never asks past it).

## Tests

`mvn verify` runs, against a stand-in HubSpot API (never the real one): reads (id, unique property, filters, sort, paging, custom objects), creates, updates and archives of one record and of batches (a batch that half worked, duplicates, a lost answer that is never sent again, a 429 that is waited out and a daily limit that is not), links, simulating, the errors in words, the saved place over a restart and an upgrade, ties in one millisecond, late changes, a place saved by an earlier version, the kit's poller matrix, and the **limit test** on a 128 MB heap (`-Xmx128m -XX:+ExitOnOutOfMemoryError`, working memory sized as a server sizes it): HubSpot In reading 10,000 records while a search of 10,000 (refused in words) and a search over about 0.7 MB of text, some 370 records of 1.6 KB (given, or refused in words for want of room while the big one is held) run at once, and again alone, and two searches at once of just under the cap (each refused in words) or of what the share holds alone (one given, the other given or refused in words, never stalled). None ends in an exit.

## Licence

Apache-2.0. © Luumo Factory Limited.
