// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.hubspot;

import com.modcron.kit.KitAnswer;
import com.modcron.kit.KitHttp;
import com.modcron.kit.KitRequest;
import com.modcron.kit.Sleeper;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The HubSpot CRM API for one account, through the kit's {@link KitHttp}, so the house rules hold: a
 * create, update or archive (always a POST or a PATCH here) is never sent again once it may have
 * reached HubSpot, a 429 is waited out before anything is sent again, answers are read under the
 * node's working memory, errors are in words ({@link Words}), and the token is blanked in every
 * text. Every failure is the kit's {@code CallFailed}, whose kind says what happened. Searches take
 * their turn at the account's {@link Gate}: HubSpot allows 5 of them a second.
 *
 * <p>Records are archived through {@code batch/archive}, also for one record, so that one request
 * and one report ("known done") serve one record and a hundred, and an archive is never resent.
 *
 * <p>A search is a POST that changes nothing: it is marked read-only, so the kit may send it again
 * after a lost answer, as it does a GET. Linking two records is a PUT that does the same the second time:
 * it is marked idempotent.
 */
final class HubSpotApi implements AutoCloseable {

  /**
   * The most bytes of one answer that are read. Measured on a 512 MB server: a single answer up to
   * 75 MB was delivered 3 of 3; 60 MB leaves room for other work. The parser's working copy of a
   * long text is not counted, so a larger answer could end the server.
   */
  static final long ANSWER_STOP_BYTES = 60L * 1024 * 1024;
  /** The service's name in errors and log lines. */
  static final String SERVICE = "HubSpot";

  /** The most records one batch request takes. */
  static final int BATCH = 100;

  /** The most records a search gives a page. */
  static final int PAGE = 100;

  /** The most a search can ever give: HubSpot's own limit on the records of one search. */
  static final int SEARCH_LIMIT = 10_000;

  /** The most bytes of request HubSpot takes. */
  static final int REQUEST_BYTES = 1_000_000;

  static final Pattern ID = Pattern.compile("[0-9]{1,20}");

  private final KitHttp http;
  private final HubSpotAccount settings; // what it was made from: the token and the API server
  private final Sleeper waits;
  private final String gateKey;

  /** What HubSpot answered a batch with: the HTTP status and the body. */
  record Batch(int status, JsonNode body) {
    JsonNode results() {
      return body.path("results");
    }

    JsonNode errors() {
      return body.path("errors");
    }
  }

  private HubSpotApi(KitHttp http, HubSpotAccount settings, Sleeper waits) {
    this.http = http;
    this.settings = settings;
    this.waits = waits;
    this.gateKey = Gate.keyOf(settings.server(), settings.token().strip());
  }

  /**
   * The API of the account a node names.
   *
   * @param waits the waits a stop ends: a trigger's own, or null for the host's (a processing
   *     node's)
   * @throws NodeError in words if there is no such service, no token, or an unusable one
   */
  static HubSpotApi of(NodeHost<?> host, String service, Sleeper waits) throws NodeError {
    return of(host, service, settings(host, service), waits, KitHttp.MAX_TRIES);
  }

  /** As above, with at most this many tries a call (1: each call is sent once, with no wait). */
  static HubSpotApi of(NodeHost<?> host, String service, Sleeper waits, int tries) throws NodeError {
    return of(host, service, settings(host, service), waits, tries);
  }

  /**
   * The service's settings as they are now: the server fills in its secret fields at each call, so
   * a token changed in the server's encrypted secrets file (which restarts no node) is seen here at once.
   */
  static HubSpotAccount settings(NodeHost<?> host, String service) throws NodeError {
    if (service == null || service.isBlank()) {
      throw new Unusable("Choose a HubSpot account service");
    }
    HubSpotAccount a = host.service(service, HubSpotAccount.class);
    if (a == null) {
      throw new Unusable("There is no HubSpot account service named '" + service + "'");
    }
    return a;
  }

  /** Whether this client was made from these settings (the same token and API server). */
  boolean uses(HubSpotAccount now) {
    return settings.equals(now);
  }

  /**
   * This client if the service's settings are still the ones it was made from, else a new one made
   * from them (and this one closed): a token changed on a running service is used from the next
   * poll or Modcron message on, with no reset.
   */
  static HubSpotApi current(HubSpotApi now, NodeHost<?> host, String service, Sleeper waits)
      throws NodeError {
    HubSpotAccount a = settings(host, service);
    if (now != null && now.uses(a)) {
      return now;
    }
    HubSpotApi fresh = of(host, service, a, waits, KitHttp.MAX_TRIES);
    if (now != null) {
      now.close();
      host.log()
          .info("The HubSpot account service '" + service + "' changed: its new settings are used from now on");
    }
    return fresh;
  }

  private static HubSpotApi of(
      NodeHost<?> host, String service, HubSpotAccount a, Sleeper waits, int tries)
      throws NodeError {
    String token = a.token() == null ? "" : a.token().strip();
    if (token.isEmpty()) {
      throw new Unusable("The HubSpot account service '" + service + "' has no private app access token");
    }
    if (token.chars().anyMatch(c -> c <= ' ' || c == 127)) {
      // never the token itself, nor a part of it
      throw new Unusable(
          "The access token of the HubSpot account service '"
              + service
              + "' has a space or a control character in it: paste the token alone");
    }
    KitHttp.Builder kit;
    try {
      kit = KitHttp.of(host, a.server());
    } catch (IllegalArgumentException e) {
      throw new Unusable("The API server of the HubSpot account service '" + service + "': " + e.getMessage());
    }
    kit.service(SERVICE)
        .secretHeader("Authorization", "Bearer " + token)
        .secret(token)
        .maxTries(tries)
        .retryAfterFrom(Words::retryAfter)
        .errorWords(Words::of)
        .answerCap(ANSWER_STOP_BYTES);
    if (waits != null) {
      kit.waits(waits);
    }
    Sleeper turn = waits != null ? waits : host::sleep;
    return new HubSpotApi(kit.build(), a, turn); // the settings as given, so that uses() compares like with like
  }

  /** Whether the node is simulated: the client makes one try and never waits. */
  boolean simulating() {
    return http.simulating();
  }

  /** The text with the token blanked. */
  String scrub(String text) {
    return http.scrub(text);
  }

  // ---------------------------------------------------------------- addresses

  /** Percent-encodes a text for a path segment or a query part. */
  static String enc(String s) {
    return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
  }

  /** The path of an object type's records: /crm/v3/objects/{type}. */
  static String objects(String type) {
    return "/crm/v3/objects/" + enc(type);
  }

  /** A record id, checked: digits only. */
  static String recordId(String id) throws NodeError {
    String r = id == null ? "" : id.strip();
    if (!ID.matcher(r).matches()) {
      throw new NodeError(
          "'" + Support.cut(r, 40) + "' is not a record id (a HubSpot record id is a number)");
    }
    return r;
  }

  // ---------------------------------------------------------------- the account

  /** The account's details: a read that needs no CRM scope (it tells a good token from a bad one). */
  JsonNode details() throws NodeError {
    return call(KitRequest.get("/account-info/v3/details"), null);
  }

  // ---------------------------------------------------------------- reading

  /**
   * One record, by its id or, with {@code idProperty}, by the value of a unique property (an
   * e-mail address, say).
   */
  JsonNode get(
      String type,
      String idOrValue,
      String idProperty,
      List<String> properties,
      boolean archived,
      Words.Doing doing)
      throws NodeError {
    KitRequest r = KitRequest.get(objects(type) + "/" + enc(idOrValue));
    if (idProperty != null && !idProperty.isBlank()) {
      r.query("idProperty", idProperty.strip());
    }
    if (properties != null && !properties.isEmpty()) {
      r.query("properties", String.join(",", properties));
    }
    if (archived) {
      r.query("archived", "true");
    }
    return call(r, doing);
  }

  /** One page of a search: {total, results, paging?}. Takes the account's turn first. A read-only POST. */
  JsonNode search(String type, ObjectNode body, Words.Doing doing) throws NodeError {
    return search(type, body, doing, false);
  }

  /**
   * As above; {@code holding}: the caller holds the records gathered so far, so the read never waits
   * for working memory (refused at once as {@code Overloaded}).
   */
  JsonNode search(String type, ObjectNode body, Words.Doing doing, boolean holding)
      throws NodeError {
    try {
      Gate.of(gateKey).pass(waits);
    } catch (InterruptedException stopped) {
      throw new NodeError("Stopped while waiting for the turn at HubSpot's limit of 5 searches a second");
    }
    KitRequest r = KitRequest.post(objects(type) + "/search").readOnly().json(body);
    if (holding) {
      r.holding();
    }
    return call(r, doing);
  }

  // ---------------------------------------------------------------- writing

  /** Creates one record (a POST, never repeated once it may have been received). */
  JsonNode create(String type, ObjectNode body) throws NodeError {
    return call(KitRequest.post(objects(type)).json(checked(body)), new Words.Doing(List.of(kind(type)), true));
  }

  /** Updates the properties given of one record (a PATCH, never repeated). */
  JsonNode update(String type, String idOrValue, String idProperty, ObjectNode body) throws NodeError {
    KitRequest r = KitRequest.patch(objects(type) + "/" + enc(idOrValue)).json(checked(body));
    if (idProperty != null && !idProperty.isBlank()) {
      r.query("idProperty", idProperty.strip());
    }
    return call(r, new Words.Doing(List.of(kind(type)), true));
  }

  /** Creates up to 100 records in one request: {@code inputs} are {properties} objects. */
  Batch batchCreate(String type, ArrayNode inputs) throws NodeError {
    return batch(type, "create", inputs);
  }

  /** Updates up to 100 records in one request: {@code inputs} are {id, properties, idProperty?}. */
  Batch batchUpdate(String type, ArrayNode inputs) throws NodeError {
    return batch(type, "update", inputs);
  }

  /** Archives up to 100 records in one request (also one record: see the class comment). */
  Batch batchArchive(String type, ArrayNode inputs) throws NodeError {
    return batch(type, "archive", inputs);
  }

  private Batch batch(String type, String what, ArrayNode inputs) throws NodeError {
    ObjectNode body = Support.F.objectNode();
    body.set("inputs", inputs);
    KitRequest r = KitRequest.post(objects(type) + "/batch/" + what).json(checked(body));
    try (KitAnswer a = send(r, new Words.Doing(List.of(kind(type)), true))) {
      return new Batch(a.status(), a.json());
    }
  }

  /** Links two records with HubSpot's default association between their object types. */
  JsonNode associate(String fromType, String fromId, String toType, String toId) throws NodeError {
    // A PUT: linking twice is the same as linking once, so the kit may send it again.
    return call(
        KitRequest.put(
            "/crm/v4/objects/" + enc(fromType) + "/" + enc(fromId) + "/associations/default/" + enc(toType) + "/" + enc(toId))
            .idempotent(),
        new Words.Doing(List.of(kind(fromType), kind(toType)), true));
  }

  /** Links two records with a labelled association (a category and a type id). */
  JsonNode associate(
      String fromType, String fromId, String toType, String toId, String category, int typeId)
      throws NodeError {
    ArrayNode body = Support.F.arrayNode();
    body.addObject().put("associationCategory", category).put("associationTypeId", typeId);
    return call(
        KitRequest.put(
                "/crm/v4/objects/" + enc(fromType) + "/" + enc(fromId) + "/associations/" + enc(toType) + "/" + enc(toId))
            .idempotent()
            .json(body),
        new Words.Doing(List.of(kind(fromType), kind(toType)), true));
  }

  /** The kind of object for a scope's name: contacts, companies, deals, tickets, else custom. */
  static String kind(String type) {
    return switch (type) {
      case "contacts", "companies", "deals", "tickets" -> type;
      default -> "custom";
    };
  }

  /** A body that is not larger than HubSpot takes, said in words before anything is sent. */
  private static JsonNode checked(JsonNode body) throws NodeError {
    int bytes = Support.JSON.writeValueAsBytes(body).length;
    if (bytes > REQUEST_BYTES) {
      throw new NodeError(
          "The request would be "
              + Support.mib(bytes)
              + ", more than HubSpot takes (about 1 MB): send fewer records, or fewer properties. Nothing was sent");
    }
    return body;
  }

  /** Makes the call, and returns the answer's JSON (a missing node for an answer with no body). */
  private JsonNode call(KitRequest r, Words.Doing doing) throws NodeError {
    try (KitAnswer a = send(r, doing)) {
      return a.json();
    }
  }

  private KitAnswer send(KitRequest r, Words.Doing doing) throws NodeError {
    Words.DOING.set(doing);
    try {
      return http.send(r);
    } finally {
      Words.DOING.remove();
    }
  }

  @Override
  public void close() {
    http.close();
  }
}
