// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.hubspot;

import com.modcron.kit.Page;
import com.modcron.kit.PollingTrigger;
import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.NodeError;
import com.modcron.node.NodeType;
import com.modcron.node.Problem;
import com.modcron.node.TriggerHost;
import java.time.Duration;
import java.time.Instant;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * HubSpot In: the records of an object type that are new or changed, one Modcron message per record,
 * found by asking HubSpot's search for the records whose last-modified time is not before the saved
 * place (see {@link Place}). The saved place moves on only after the messages of a page were sent, so
 * a restart or an upgrade loses and repeats nothing.
 */
@NodeType(
    id = "hubspot-in",
    name = "HubSpot In",
    category = "hubspot",
    icon = "brand-hubspot",
    takesOutsideInput = true,
    description =
        "Sends a Modcron message for each HubSpot record (contact, company, deal, ticket or custom "
            + "object) that is new or has changed, found by polling: it searches for the records whose "
            + "last modified time is newer than where it read to. Each Modcron message is {id, "
            + "objectType, properties, createdAt, updatedAt, archived, change (created or updated), "
            + "modifiedTime}. A record that changed several times between two polls is sent once, as it "
            + "is then. A change is sent once and none is skipped, also across a restart or an upgrade: "
            + "the saved place moves on only after the Modcron messages were sent. HubSpot's search shows "
            + "a change a few seconds after it was made, so the place keeps a window of the last 30 "
            + "seconds, and a change shown later than that is not sent. On its first start it sends "
            + "nothing that is already there (or, if asked, every record first). HubSpot allows 5 "
            + "searches a second to an account: the node keeps to it. A trigger has no error output, so "
            + "it says what is wrong in the node's alarm. While HubSpot cannot be reached or answers \"not "
            + "now\", it keeps trying: at most a minute after the last try, or at most 15 minutes for \"not "
            + "now\". When HubSpot refuses what the node asks for (403, 404, a wrong property name, say) "
            + "or a setting cannot be used, it keeps trying at most every 5 minutes until that is put "
            + "right. A longer interval of the node wins over these times. Only a refused token (401) can make it end its polling. While the same token is refused it "
            + "tries less often, and after at least 5 refused sign-ins over a time that grows with the "
            + "node's interval (about 22 minutes at 60 seconds) it ends its polling, with its alarm raised, because "
            + "trying again can do harm. With an interval of 150 seconds or more it does not end its polling at all: it "
            + "tries at each interval. The node still shows as Enabled when it has ended its polling. Put the "
            + "token right: the node sees the change at its next look and goes on by itself, with no "
            + "reset. A reset of the node, a deploy that changes it, an enable, a server restart or an "
            + "update of the plugin starts it again too: while the token is still refused, it counts "
            + "from the start. Triggered by hand, it looks at once."
            + Help.NOT_TRIED)
public class HubSpotIn extends PollingTrigger<HubSpotIn.Config> {

  static final String NEW_AND_CHANGED = "new and changed";
  static final String NEW = "new";
  static final String CHANGED = "changed";

  static final String FROM_NOW = "from now on";
  static final String FROM_START = "every record first";

  static final int DEFAULT_SECONDS = 60;

  public record Config(
      @Field(
              label = "Account",
              kind = FieldKind.SERVICE,
              serviceType = "hubspot-account",
              required = true,
              help = Help.ACCOUNT)
          String account,
      @Field(
              label = "Object type",
              kind = FieldKind.SELECT,
              required = true,
              options = {Objects.CONTACTS, Objects.COMPANIES, Objects.DEALS, Objects.TICKETS, Objects.CUSTOM},
              defaultValue = "\"" + Objects.CONTACTS + "\"",
              help = Help.OBJECT_TYPE)
          String objectType,
      @Field(
              label = "Custom object",
              showWhen = "objectType=" + Objects.CUSTOM,
              help =
                  "The custom object's name (such as pets), its API name (p_pets, or p12345678_pets with the"
                      + " account's number) or its object type id (2-12345678).")
          String customObject,
      @Field(
              label = "Properties",
              kind = FieldKind.LIST,
              help =
                  "Optional. The internal names of the properties to send with each record (firstname,"
                      + " email, ...). Empty sends HubSpot's standard few for the object type.")
          List<String> properties,
      @Field(
              label = "Send",
              kind = FieldKind.SELECT,
              options = {NEW_AND_CHANGED, NEW, CHANGED},
              defaultValue = "\"" + NEW_AND_CHANGED + "\"",
              help =
                  "Which records: new ones (created since the node last read), changed ones (that existed"
                      + " before), or both. The Modcron message says which in change. A record created and"
                      + " changed between two polls is new.")
          String send,
      @Field(
              label = "Start",
              kind = FieldKind.SELECT,
              options = {FROM_NOW, FROM_START},
              defaultValue = "\"" + FROM_NOW + "\"",
              help =
                  "On the first start only (and when the object type or the changed-time property is"
                      + " changed): from now on sends nothing that is already there; every record first"
                      + " sends each record there is (as new), oldest change first, then goes on from"
                      + " there.")
          String start,
      @Field(
              label = "Changed-time property",
              help =
                  "Optional. The internal name of the property that holds when a record last changed."
                      + " Empty: lastmodifieddate for contacts, hs_lastmodifieddate for every other object"
                      + " type, which is what HubSpot keeps. It must be a date and time property.")
          String modifiedProperty,
      @Field(
              label = "Check every (seconds)",
              kind = FieldKind.NUMBER,
              defaultValue = "60",
              help =
                  "How often to ask HubSpot, 5 to 86,400 seconds. Each look costs at least one search, of the"
                      + " 5 a second HubSpot allows an account.")
          Integer pollSeconds) {}

  private volatile HubSpotApi api;

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    Integer s = c.pollSeconds();
    if (s != null && (s < 5 || s > 86_400)) {
      problems.add(Problem.error("pollSeconds", "From 5 to 86,400 seconds."));
    }
    Objects.check("objectType", c.objectType(), c.customObject(), "customObject", problems);
    return problems;
  }

  @Override
  protected Duration interval(Config c) {
    return Duration.ofSeconds(c.pollSeconds() == null ? DEFAULT_SECONDS : c.pollSeconds());
  }

  @Override
  protected String serviceName(Config c) {
    return HubSpotApi.SERVICE;
  }

  @Override
  protected void stopping(TriggerHost<Config> host) {
    HubSpotApi a = api;
    if (a != null) {
      a.close();
    }
  }

  @Override
  protected String describe(JsonNode place) {
    Place p = Place.read(place);
    return p == null
        ? "the first run"
        : p.from() == null ? "the start of the object type" : "changes from " + Place.format(p.from());
  }

  /** HubSpot reads a time given as milliseconds since 1970. */
  private static String millis(Instant t) {
    return Long.toString(t.toEpochMilli());
  }

  /** The search body: records not changed before the window's start, oldest change first. */
  static ObjectNode body(String property, Instant from, List<String> properties, boolean ascending) {
    ObjectNode b = Support.F.objectNode();
    if (from != null) {
      b.putArray("filterGroups")
          .addObject()
          .putArray("filters")
          .addObject()
          .put("propertyName", property)
          .put("operator", "GTE")
          .put("value", millis(from));
    }
    b.putArray("sorts")
        .addObject()
        .put("propertyName", property)
        .put("direction", ascending ? "ASCENDING" : "DESCENDING");
    ArrayNode ps = b.putArray("properties");
    ps.add(property);
    for (String p : properties) {
      if (!p.equals(property)) {
        ps.add(p);
      }
    }
    b.put("limit", HubSpotApi.PAGE);
    return b;
  }

  /** The time a record's change carries: the changed-time property, else updatedAt. */
  private static Instant changed(JsonNode rec, String property) {
    Instant t = Place.parse(rec.path("properties").path(property));
    return t != null ? t : Place.parse(rec.path("updatedAt"));
  }

  // what the next poll signs in with: current() makes a new client when these settings differ
  @Override
  protected Record signsInWith(TriggerHost<Config> host) throws Exception {
    return HubSpotApi.settings(host, host.config().account());
  }

  @Override
  protected String credentialName(Config c) {
    return "private app access token";
  }

  @Override
  protected Trouble trouble(Throwable e) {
    return e instanceof Unusable ? Trouble.OPERATOR_MUST_CHANGE : super.trouble(e);
  }

  @Override
  protected Page poll(Poll<Config> poll) throws Exception {
    TriggerHost<Config> host = poll.host();
    Config c = poll.config();
    // made here and not at start: an account that cannot be used must not fail the start
    HubSpotApi a = HubSpotApi.current(api, host, c.account(), waits());
    if (a != api) {
      api = a; // the service's token or server changed
    }
    String type = Objects.api(c.objectType(), c.customObject());
    String property = Support.blank(c.modifiedProperty()) ? Objects.modifiedProperty(type) : c.modifiedProperty().strip();
    List<String> properties =
        c.properties() == null ? List.of() : c.properties().stream().filter(p -> !Support.blank(p)).map(String::strip).toList();
    String scope = type + "/" + property;
    Place place = poll.firstRun() ? null : Place.read(poll.place());
    if (place != null && !place.scope().equals(scope)) {
      host.log().info("The object type or changed-time property changed: reading from the start again, as on a first run");
      place = null;
    } else if (place == null && !poll.firstRun()) {
      host.log().warn("The saved place is not one this version understands: reading from the start again");
    }
    if (place == null) {
      if (!FROM_START.equals(c.start())) {
        return catchUp(a, type, property, scope);
      }
      place = Place.empty(scope);
    }
    return read(poll, a, type, property, properties, place);
  }

  /** From now on: finds the newest change there is, sends nothing, and saves the place at it. */
  private Page catchUp(HubSpotApi a, String type, String property, String scope) throws NodeError {
    List<Map.Entry<String, Instant>> newest = new ArrayList<>();
    String after = null;
    Instant top = null;
    for (int pages = 0; pages < 20; pages++) { // until the window below the newest change is covered
      ObjectNode body = body(property, null, List.of(), false);
      if (after != null) {
        body.put("after", after);
      }
      JsonNode page = a.search(type, body, Objects.doing(type, false));
      Instant last = null;
      for (JsonNode r : page.path("results")) {
        Instant t = changed(r, property);
        if (t != null) {
          newest.add(new AbstractMap.SimpleEntry<>(r.path("id").asString(), t));
          top = top == null || t.isAfter(top) ? t : top;
          last = t;
        }
      }
      after = page.path("paging").path("next").path("after").asString(null);
      if (after == null || last == null || top == null || last.isBefore(top.minus(Place.SLACK))) {
        break;
      }
    }
    // The newest change is the first of the sort, so the place is made from them all: those inside
    // its window are remembered as sent.
    return Page.last(List.of(), Place.empty(scope).after(newest).toJson());
  }

  private Page read(
      Poll<Config> poll, HubSpotApi a, String type, String property, List<String> properties, Place place)
      throws Exception {
    TriggerHost<Config> host = poll.host();
    Config c = poll.config();
    // Every poll asks from the saved place and holds no page token of HubSpot's between polls (a
    // token can go stale, and records changed meanwhile move in the sort and shift a token's pages).
    // Within a poll, pages are followed by asking again from the time the last page ended at (a
    // lower bound), not by a token, unless a whole page shares one time.
    Instant lower = place.from();
    String after = null;
    List<JsonNode> news = new ArrayList<>();
    List<Instant> times = new ArrayList<>();
    int noTime = 0;
    boolean more = false;
    while (true) {
      poll.checkNotStopped();
      ObjectNode body = body(property, lower, properties, true);
      if (after != null) {
        body.put("after", after);
      }
      JsonNode page = a.search(type, body, Objects.doing(type, false));
      Instant last = null;
      for (JsonNode rec : page.path("results")) {
        Instant t = changed(rec, property);
        if (t == null) {
          noTime++;
          continue;
        }
        last = t;
        if (place.emits(rec.path("id").asString(), t)) {
          news.add(rec);
          times.add(t);
        }
      }
      String next = page.path("paging").path("next").path("after").asString(null);
      if (next == null) {
        break;
      }
      if (!news.isEmpty()) {
        more = true; // the next poll goes on from the place this page leaves, at once
        break;
      }
      if (last != null && (lower == null || last.isAfter(lower))) {
        lower = last; // a page of what was sent already: ask again from where it ended
        after = null;
      } else {
        after = next; // the whole page shares one time: only a token can go on
      }
    }
    if (noTime > 0) {
      host.log()
          .warn(
              Support.count(noTime, "record")
                  + " had no time in '"
                  + property
                  + "' and were left out: is it a date and time property of this object type?");
    }
    List<Page.Item> items = new ArrayList<>();
    List<Map.Entry<String, Instant>> sent = new ArrayList<>();
    for (int i = 0; i < news.size(); i++) {
      JsonNode rec = news.get(i);
      String id = rec.path("id").asString();
      Instant t = times.get(i);
      sent.add(new AbstractMap.SimpleEntry<>(id, t));
      boolean created = !place.seen().containsKey(id) && isNew(rec, place);
      if (wanted(c.send(), created)) {
        ObjectNode p = Support.F.objectNode();
        p.put("id", id);
        p.put("objectType", type);
        p.set("properties", rec.path("properties"));
        p.set("createdAt", rec.path("createdAt"));
        p.set("updatedAt", rec.path("updatedAt"));
        p.set("archived", rec.path("archived"));
        p.put("change", created ? "created" : "updated");
        p.put("modifiedTime", Place.format(t));
        items.add(Page.Item.of(id + "@" + Place.format(t), p));
      }
    }
    JsonNode saved = sent.isEmpty() ? null : place.after(sent).toJson();
    return more ? Page.more(items, saved) : Page.last(items, saved);
  }

  /** A record not sent before is new if it was made inside the window (or the window is all of time). */
  private static boolean isNew(JsonNode rec, Place place) {
    if (place.from() == null) {
      return true;
    }
    Instant made = Place.parse(rec.path("createdAt"));
    return made != null && !made.isBefore(place.from());
  }

  private static boolean wanted(String send, boolean created) {
    if (NEW.equals(send)) {
      return created;
    }
    if (CHANGED.equals(send)) {
      return !created;
    }
    return true;
  }
}
