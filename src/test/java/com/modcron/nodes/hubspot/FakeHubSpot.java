// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.hubspot;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * A stand-in for the HubSpot CRM API: a local server that answers as HubSpot documents it, with the
 * same shapes. It keeps records of object types (contacts, companies, deals, tickets, and custom
 * ones) and answers:
 *
 * <ul>
 *   <li>{@code GET /account-info/v3/details};
 *   <li>{@code GET /crm/v3/objects/{type}/{id}} with {@code idProperty}, {@code properties},
 *       {@code archived};
 *   <li>{@code POST /crm/v3/objects/{type}/search}: filterGroups (the operators), query, one sort,
 *       limit (200 at most), after (an offset; none past 10,000), properties; {total, results,
 *       paging.next.after};
 *   <li>{@code POST} (create), {@code PATCH} (update), {@code DELETE}, and {@code POST
 *       batch/create|update|archive} (100 at most; 207 with {results, errors} when some fail);
 *   <li>{@code PUT /crm/v4/objects/{from}/{id}/associations/[default/]{to}/{toId}};
 *   <li>HubSpot's errors: 401 INVALID_AUTHENTICATION, 403 MISSING_SCOPES (naming the scope, or not),
 *       404 OBJECT_NOT_FOUND, 409 CONFLICT with "Existing ID", 400 VALIDATION_ERROR, 429 (a limit of
 *       5 searches a second), 5xx.
 * </ul>
 *
 * A record's last-modified time is set by the stand-in, to the millisecond, from its own clock,
 * which a test moves with {@link #at}. The real HubSpot is never called.
 */
final class FakeHubSpot implements AutoCloseable {
  /** A token of the shape HubSpot gives; not a real one. */
  static final String TOKEN = "pat-na1-TESTNOTREAL-0000-1111-2222-333344445555";

  /** What of the token is secret: all of it. */
  static final String KEY = "TESTNOTREAL-0000-1111-2222-333344445555";

  static final JsonNodeFactory F = JsonNodeFactory.instance;
  static final JsonMapper JSON = JsonMapper.builder().build();

  static final java.time.format.DateTimeFormatter TIME =
      java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
          .withZone(java.time.ZoneOffset.UTC);

  /** One request as the stand-in saw it. */
  record Seen(String method, String path, String query, String body, long nanos) {
    List<String> all(String name) {
      List<String> out = new ArrayList<>();
      for (String pair : query.isEmpty() ? new String[0] : query.split("&")) {
        int eq = pair.indexOf('=');
        String k = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
        if (k.equals(name)) {
          out.add(eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
        }
      }
      return out;
    }

    String q(String name) {
      List<String> a = all(name);
      return a.isEmpty() ? null : a.getFirst();
    }

    JsonNode json() {
      return JSON.readTree(body);
    }
  }

  /** What the stand-in answers: a status and a body, or a dropped connection. */
  record Reply(int status, String body, boolean drop, Map<String, String> headers) {
    static Reply json(int status, JsonNode body) {
      return new Reply(status, body.toString(), false, Map.of());
    }

    static Reply empty(int status) {
      return new Reply(status, "", false, Map.of());
    }

    static Reply dropped() {
      return new Reply(0, "", true, Map.of());
    }

    static Reply error(int status, String category, String message) {
      ObjectNode e = F.objectNode();
      e.put("status", "error").put("message", message).put("correlationId", "00000000-0000-0000-0000-000000000000").put("category", category);
      return json(status, e);
    }

    Reply header(String k, String v) {
      Map<String, String> h = new HashMap<>(headers);
      h.put(k, v);
      return new Reply(status, body, drop, h);
    }

    static Reply rateLimit(String policy) {
      ObjectNode e = F.objectNode();
      e.put("status", "error").put("message", "You have reached your " + policy.toLowerCase() + " limit.").put("errorType", "RATE_LIMIT")
          .put("correlationId", "00000000-0000-0000-0000-000000000000").put("policyName", policy);
      return json(429, e);
    }
  }

  static final class Rec {
    final String id;
    final Instant created;
    Instant updated;
    boolean archived;
    final ObjectNode props = F.objectNode();
    /** Not shown by a search before the stand-in's clock reaches this (HubSpot's search lags). */
    Instant visibleAt;

    Rec(String id, Instant created) {
      this.id = id;
      this.created = created;
      this.updated = created;
    }
  }

  /** Records by object type (the API's name for it), by id. */
  final Map<String, Map<String, Rec>> objects = new LinkedHashMap<>();

  /** The links made: "contacts/1>companies/2". */
  final Set<String> links = new java.util.concurrent.ConcurrentSkipListSet<>();

  final List<Seen> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
  private final Deque<Reply> faults = new ArrayDeque<>();
  private final Deque<Long> recentSearches = new ArrayDeque<>();
  private final AtomicLong ids = new AtomicLong(1000);
  private final AtomicInteger loseAnswers = new AtomicInteger();
  private volatile Instant clock = Instant.parse("2026-12-08T10:00:00.000Z");
  private final HttpServer server;

  /** Whether the stand-in enforces its limit of 5 searches a second (a test of the limit turns it on). */
  volatile boolean enforceRate;

  /** Scopes the token lacks: "contacts/read", "contacts/write"; the value says whether the 403 names it. */
  final Map<String, Boolean> denied = new java.util.concurrent.ConcurrentHashMap<>();

  /** Called after each search is answered (a test changes records while a poll pages on). */
  volatile java.util.function.Consumer<Seen> afterSearch = x -> {};

  private FakeHubSpot() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 100);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.createContext("/", this::serve);
    server.start();
  }

  static FakeHubSpot start() throws IOException {
    return new FakeHubSpot();
  }

  String base() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  HubSpotAccount account() {
    return new HubSpotAccount(TOKEN, base());
  }

  @Override
  public void close() {
    server.stop(0);
  }

  // ---------------------------------------------------------------- building the data

  synchronized void at(String instant) {
    clock = Instant.parse(instant);
  }

  synchronized void tick(long millis) {
    clock = clock.plusMillis(millis);
  }

  synchronized Instant now() {
    return clock;
  }

  static String createdProperty(String type) {
    return type.equals("contacts") ? "createdate" : "hs_createdate";
  }

  static String modifiedProperty(String type) {
    return type.equals("contacts") ? "lastmodifieddate" : "hs_lastmodifieddate";
  }

  /** Adds a record now, as a person does in HubSpot. */
  synchronized Rec add(String type, String propertiesJson) {
    Rec r = new Rec(Long.toString(ids.incrementAndGet()), clock);
    ObjectNode p = (ObjectNode) JSON.readTree(propertiesJson);
    r.props.setAll(p);
    objects.computeIfAbsent(type, t -> new LinkedHashMap<>()).put(r.id, r);
    stamp(type, r);
    return r;
  }

  /** Changes a record now. */
  synchronized void change(String type, String id, String propertiesJson) {
    Rec r = objects.get(type).get(id);
    r.props.setAll((ObjectNode) JSON.readTree(propertiesJson));
    r.updated = clock;
    stamp(type, r);
  }

  private void stamp(String type, Rec r) {
    r.props.put(createdProperty(type), TIME.format(r.created));
    r.props.put(modifiedProperty(type), TIME.format(r.updated));
    r.props.put("hs_object_id", r.id);
  }

  synchronized Rec record(String type, String id) {
    return objects.getOrDefault(type, Map.of()).get(id);
  }

  synchronized int count(String type) {
    return objects.getOrDefault(type, Map.of()).size();
  }

  /** The next requests are answered with these, in order, before anything else (and not carried out). */
  synchronized void failNext(Reply... replies) {
    faults.addAll(List.of(replies));
  }

  /** The next {@code n} CRM requests are carried out and then the connection is dropped: the answer is lost. */
  void loseNextAnswers(int n) {
    loseAnswers.set(n);
  }

  List<Seen> requests(String method) {
    return seen.stream().filter(s -> s.method().equals(method)).toList();
  }

  List<Seen> searches() {
    return seen.stream().filter(s -> s.path().endsWith("/search")).toList();
  }

  /** The most searches in any one second, by the times they arrived. */
  int mostSearchesInASecond() {
    List<Long> times = searches().stream().map(Seen::nanos).sorted().toList();
    int most = 0;
    for (int i = 0; i < times.size(); i++) {
      int n = 0;
      for (int j = i; j < times.size() && times.get(j) - times.get(i) < 1_000_000_000L; j++) {
        n++;
      }
      most = Math.max(most, n);
    }
    return most;
  }

  // ---------------------------------------------------------------- the server

  private void serve(HttpExchange x) throws IOException {
    byte[] body = x.getRequestBody().readAllBytes();
    Seen s =
        new Seen(
            x.getRequestMethod(),
            x.getRequestURI().getRawPath(),
            x.getRequestURI().getRawQuery() == null ? "" : x.getRequestURI().getRawQuery(),
            new String(body, StandardCharsets.UTF_8),
            System.nanoTime());
    seen.add(s);
    Reply r;
    try {
      r = handle(s, x.getRequestHeaders().getFirst("Authorization"));
    } catch (RuntimeException e) {
      r = Reply.error(500, "INTERNAL_ERROR", "The stand-in failed: " + e);
    }
    if (r.drop()) {
      x.close();
      return;
    }
    if (r.status() < 300 && !s.path().startsWith("/account-info/") && loseAnswers.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
      x.close(); // carried out, answer lost
      return;
    }
    x.getResponseHeaders().add("Content-Type", "application/json;charset=utf-8");
    r.headers().forEach((k, v) -> x.getResponseHeaders().add(k, v));
    byte[] out = r.body().getBytes(StandardCharsets.UTF_8);
    x.sendResponseHeaders(r.status(), out.length == 0 ? -1 : out.length);
    try (var o = x.getResponseBody()) {
      o.write(out);
    } catch (IOException gone) {
      // the caller stopped reading
    }
  }

  /** The stand-in's answer to one request (also used by tests that run it on another server). */
  synchronized Reply handle(Seen s, String auth) {
    if (!faults.isEmpty() && !s.path().startsWith("/account-info/")) {
      return faults.poll();
    }
    if (!("Bearer " + TOKEN).equals(auth)) {
      return Reply.error(
          401,
          "INVALID_AUTHENTICATION",
          "Authentication credentials not found. This API supports OAuth 2.0 authentication and you can find more details at https://developers.hubspot.com/docs/methods/auth/oauth-overview");
    }
    String[] p = s.path().substring(1).split("/");
    String m = s.method();
    if (s.path().equals("/account-info/v3/details") && m.equals("GET")) {
      return Reply.json(200, F.objectNode().put("portalId", 12345678).put("timeZone", "Europe/London"));
    }
    if (p.length >= 8 && p[0].equals("crm") && p[1].equals("v4") && m.equals("PUT")) {
      return associate(p, s);
    }
    if (p.length < 4 || !p[0].equals("crm") || !p[1].equals("v3") || !p[2].equals("objects")) {
      return notFound();
    }
    String type = URLDecoder.decode(p[3], StandardCharsets.UTF_8);
    if (!knownType(type)) {
      return Reply.error(404, "OBJECT_NOT_FOUND", "Unable to infer object type from: " + type);
    }
    boolean writes = !(m.equals("GET") || p.length == 5 && p[4].equals("search"));
    String scoped = type.startsWith("p_") ? "custom" : type;
    Boolean named = denied.get(type + "/" + (writes ? "write" : "read"));
    if (named != null) {
      String scope = scoped.equals("tickets") ? "tickets" : "crm.objects." + scoped + "." + (writes ? "write" : "read");
      ObjectNode e = F.objectNode();
      e.put("status", "error").put("message", "This app hasn't been granted all required scopes to make this call. Read more about required scopes here: https://developers.hubspot.com/scopes.")
          .put("correlationId", "00000000-0000-0000-0000-000000000000").put("category", "MISSING_SCOPES");
      if (named) {
        e.putArray("errors").addObject().put("message", "One or more of the following scopes are required.").putObject("context").putArray("requiredGranularScopes").add(scope);
      }
      return Reply.json(403, e);
    }
    if (p.length == 4 && m.equals("POST")) {
      return create(type, s);
    }
    if (p.length == 5 && p[4].equals("search") && m.equals("POST")) {
      return search(type, s);
    }
    if (p.length == 6 && p[4].equals("batch") && m.equals("POST")) {
      return batch(type, p[5], s);
    }
    if (p.length == 5) {
      String key = URLDecoder.decode(p[4], StandardCharsets.UTF_8);
      return switch (m) {
        case "GET" -> get(type, key, s);
        case "PATCH" -> update(type, key, s);
        case "DELETE" -> delete(type, key);
        default -> notFound();
      };
    }
    return notFound();
  }

  private static Reply notFound() {
    return Reply.error(404, "NOT_FOUND", "resource not found");
  }

  private boolean knownType(String type) {
    return Set.of("contacts", "companies", "deals", "tickets", "p_pets", "2-12345678").contains(type);
  }

  // ---------------------------------------------------------------- records

  static final List<String> DEFAULT_CONTACT = List.of("createdate", "email", "firstname", "lastmodifieddate", "lastname", "hs_object_id");
  static final List<String> DEFAULT_OTHER = List.of("hs_createdate", "hs_lastmodifieddate", "hs_object_id", "name");

  private ObjectNode view(String type, Rec r, List<String> asked) {
    ObjectNode o = F.objectNode();
    o.put("id", r.id);
    ObjectNode p = o.putObject("properties");
    List<String> names = new ArrayList<>(type.equals("contacts") ? DEFAULT_CONTACT : DEFAULT_OTHER);
    for (String a : asked) {
      if (!names.contains(a)) {
        names.add(a);
      }
    }
    for (String n : names) {
      JsonNode v = r.props.get(n);
      if (v != null) {
        p.set(n, v);
      } else if (asked.contains(n)) {
        p.putNull(n);
      }
    }
    o.put("createdAt", TIME.format(r.created));
    o.put("updatedAt", TIME.format(r.updated));
    o.put("archived", r.archived);
    return o;
  }

  private Rec find(String type, String key, String idProperty) {
    Map<String, Rec> all = objects.getOrDefault(type, Map.of());
    if (idProperty == null || idProperty.isEmpty() || idProperty.equals("hs_object_id")) {
      return all.get(key);
    }
    for (Rec r : all.values()) {
      if (key.equalsIgnoreCase(r.props.path(idProperty).asString(""))) {
        return r;
      }
    }
    return null;
  }

  private Reply get(String type, String key, Seen s) {
    Rec r = find(type, key, s.q("idProperty"));
    boolean wantArchived = "true".equals(s.q("archived"));
    if (r == null || r.archived != wantArchived) {
      return Reply.error(404, "OBJECT_NOT_FOUND", "resource not found");
    }
    List<String> asked = s.q("properties") == null ? List.of() : List.of(s.q("properties").split(","));
    return Reply.json(200, view(type, r, asked));
  }

  private String bad(ObjectNode props) {
    for (String k : props.propertyNames()) {
      if (k.startsWith("bad")) {
        return k;
      }
    }
    return null;
  }

  private Reply invalidProperty(String name) {
    return Reply.error(
        400,
        "VALIDATION_ERROR",
        "Property values were not valid: [{\"isValid\":false,\"message\":\"Property \\\"" + name + "\\\" does not exist\",\"error\":\"PROPERTY_DOESNT_EXIST\",\"name\":\"" + name + "\"}]");
  }

  /** The id of a record with the same unique value (an e-mail address for contacts), or null. */
  private String duplicate(String type, ObjectNode props, String exceptId) {
    if (!type.equals("contacts") || !props.has("email")) {
      return null;
    }
    for (Rec r : objects.getOrDefault(type, Map.of()).values()) {
      if (!r.id.equals(exceptId) && r.props.path("email").asString("").equalsIgnoreCase(props.path("email").asString())) {
        return r.id;
      }
    }
    return null;
  }

  private Reply create(String type, Seen s) {
    JsonNode in = s.json();
    ObjectNode props = (ObjectNode) in.path("properties");
    String badName = bad(props);
    if (badName != null) {
      return invalidProperty(badName);
    }
    String dup = duplicate(type, props, null);
    if (dup != null) {
      return Reply.error(409, "CONFLICT", "Contact already exists. Existing ID: " + dup);
    }
    Rec r = new Rec(Long.toString(ids.incrementAndGet()), clock);
    r.props.setAll(props);
    objects.computeIfAbsent(type, t -> new LinkedHashMap<>()).put(r.id, r);
    stamp(type, r);
    return Reply.json(201, view(type, r, List.copyOf(props.propertyNames())));
  }

  private Reply update(String type, String key, Seen s) {
    Rec r = find(type, key, s.q("idProperty"));
    if (r == null || r.archived) {
      return Reply.error(404, "OBJECT_NOT_FOUND", "resource not found");
    }
    ObjectNode props = (ObjectNode) s.json().path("properties");
    String badName = bad(props);
    if (badName != null) {
      return invalidProperty(badName);
    }
    String dup = duplicate(type, props, r.id);
    if (dup != null) {
      return Reply.error(409, "CONFLICT", "Contact already exists. Existing ID: " + dup);
    }
    r.props.setAll(props);
    r.updated = clock;
    stamp(type, r);
    return Reply.json(200, view(type, r, List.copyOf(props.propertyNames())));
  }

  private Reply delete(String type, String key) {
    Rec r = find(type, key, null);
    if (r != null) {
      r.archived = true;
      r.updated = clock;
      stamp(type, r);
    }
    return Reply.empty(204);
  }

  // ---------------------------------------------------------------- batches

  private Reply batch(String type, String what, Seen s) {
    JsonNode inputs = s.json().path("inputs");
    if (!inputs.isArray() || inputs.isEmpty() || inputs.size() > 100) {
      return Reply.error(400, "VALIDATION_ERROR", "inputs must hold 1 to 100 items, not " + inputs.size());
    }
    ArrayNode results = F.arrayNode();
    ArrayNode errors = F.arrayNode();
    for (JsonNode in : inputs) {
      switch (what) {
        case "create" -> {
          ObjectNode props = (ObjectNode) in.path("properties");
          String badName = bad(props);
          String dup = duplicate(type, props, null);
          if (badName != null) {
            errors.addObject().put("status", "error").put("category", "VALIDATION_ERROR").put("message", "Property \"" + badName + "\" does not exist");
          } else if (dup != null) {
            errors.addObject().put("status", "error").put("category", "CONFLICT").put("message", "Contact already exists. Existing ID: " + dup);
          } else {
            Rec r = new Rec(Long.toString(ids.incrementAndGet()), clock);
            r.props.setAll(props);
            objects.computeIfAbsent(type, t -> new LinkedHashMap<>()).put(r.id, r);
            stamp(type, r);
            results.add(view(type, r, List.copyOf(props.propertyNames())));
          }
        }
        case "update" -> {
          String id = in.path("id").asString();
          Rec r = find(type, id, in.path("idProperty").asString(null));
          if (r == null || r.archived) {
            ObjectNode e = errors.addObject();
            e.put("status", "error").put("category", "OBJECT_NOT_FOUND").put("message", "Could not get some CRM objects, they may be deleted or not exist. Please check the supplied ids.");
            e.putObject("context").putArray("ids").add(id);
          } else {
            ObjectNode props = (ObjectNode) in.path("properties");
            r.props.setAll(props);
            r.updated = clock;
            stamp(type, r);
            results.add(view(type, r, List.copyOf(props.propertyNames())));
          }
        }
        case "archive" -> {
          String id = in.path("id").asString();
          Rec r = find(type, id, null);
          if (r == null) {
            ObjectNode e = errors.addObject();
            e.put("status", "error").put("category", "OBJECT_NOT_FOUND").put("message", "Could not get some CRM objects, they may be deleted or not exist.");
            e.putObject("context").putArray("ids").add(id);
          } else {
            r.archived = true;
            r.updated = clock;
            stamp(type, r);
          }
        }
        default -> {
          return notFound();
        }
      }
    }
    if (what.equals("archive") && errors.isEmpty()) {
      return Reply.empty(204);
    }
    ObjectNode o = F.objectNode();
    o.put("status", "COMPLETE");
    o.set("results", results);
    if (!errors.isEmpty()) {
      o.put("numErrors", errors.size());
      o.set("errors", errors);
    }
    return Reply.json(errors.isEmpty() ? 201 : 207, o);
  }

  // ---------------------------------------------------------------- associations

  private Reply associate(String[] p, Seen s) {
    // /crm/v4/objects/{from}/{id}/associations/[default/]{to}/{toId}
    String from = p[3];
    String fromId = p[4];
    int at = p[6].equals("default") ? 7 : 6;
    String to = p[at];
    String toId = p[at + 1];
    if (record(from, fromId) == null || record(to, toId) == null) {
      return Reply.error(404, "OBJECT_NOT_FOUND", "No record to link");
    }
    links.add(from + "/" + fromId + ">" + to + "/" + toId + (at == 6 ? "#" + s.body : ""));
    ObjectNode o = F.objectNode();
    o.put("fromObjectTypeId", from).put("fromObjectId", fromId).put("toObjectTypeId", to).put("toObjectId", toId);
    return Reply.json(200, o);
  }

  // ---------------------------------------------------------------- search

  private Reply search(String type, Seen s) {
    if (enforceRate) {
      long now = s.nanos();
      while (!recentSearches.isEmpty() && now - recentSearches.peekFirst() >= 1_000_000_000L) {
        recentSearches.pollFirst();
      }
      if (recentSearches.size() >= 5) {
        return Reply.rateLimit("SECONDLY").header("Retry-After", "1");
      }
      recentSearches.addLast(now);
    }
    JsonNode in = s.json();
    for (JsonNode g : in.path("filterGroups")) {
      for (JsonNode f : g.path("filters")) {
        if (f.path("propertyName").asString("").startsWith("bad")) {
          return invalidProperty(f.path("propertyName").asString());
        }
      }
    }
    for (JsonNode so : in.path("sorts")) {
      if (so.path("propertyName").asString("").startsWith("bad")) {
        return invalidProperty(so.path("propertyName").asString());
      }
    }
    int limit = in.path("limit").asInt(10);
    if (limit < 1 || limit > 200) {
      return Reply.error(400, "VALIDATION_ERROR", "limit must be 1 to 200");
    }
    int after = in.has("after") ? Integer.parseInt(in.path("after").asString()) : 0;
    if (after + limit > 10_000) {
      return Reply.error(400, "VALIDATION_ERROR", "Search results are limited to 10,000 records: after + limit is over it");
    }
    List<Rec> hits = new ArrayList<>();
    for (Rec r : objects.getOrDefault(type, Map.of()).values()) {
      if (r.archived || r.visibleAt != null && clock.isBefore(r.visibleAt)) {
        continue;
      }
      if (matches(type, r, in)) {
        hits.add(r);
      }
    }
    JsonNode sort = in.path("sorts").path(0);
    String sortBy = sort.isString() ? sort.asString() : sort.path("propertyName").asString(null);
    boolean desc = sort.path("direction").asString("ASCENDING").equals("DESCENDING");
    Comparator<Rec> byId = Comparator.comparingLong(r -> Long.parseLong(r.id));
    Comparator<Rec> by = byId;
    if (sortBy != null) {
      String key = sortBy;
      Comparator<Rec> byProp = (a, b) -> compare(a.props.path(key), b.props.path(key));
      by = desc ? byProp.reversed().thenComparing(byId.reversed()) : byProp.thenComparing(byId);
    }
    hits.sort(by);
    List<String> asked = new ArrayList<>();
    in.path("properties").forEach(n -> asked.add(n.asString()));
    ObjectNode o = F.objectNode();
    o.put("total", hits.size());
    ArrayNode results = o.putArray("results");
    int end = Math.min(hits.size(), after + limit);
    for (int i = Math.min(after, hits.size()); i < end; i++) {
      results.add(view(type, hits.get(i), asked));
    }
    if (end < hits.size()) {
      o.putObject("paging").putObject("next").put("after", Integer.toString(end));
    }
    Reply r = Reply.json(200, o);
    afterSearch.accept(s);
    return r;
  }

  private static int compare(JsonNode a, JsonNode b) {
    String x = a.asString("");
    String y = b.asString("");
    try {
      return Double.compare(Double.parseDouble(x), Double.parseDouble(y));
    } catch (NumberFormatException notNumbers) {
      return x.compareTo(y);
    }
  }

  private boolean matches(String type, Rec r, JsonNode in) {
    JsonNode query = in.path("query");
    if (query.isString() && !query.asString().isBlank()) {
      String q = query.asString().toLowerCase();
      boolean any = false;
      for (JsonNode v : r.props) {
        any |= v.asString("").toLowerCase().contains(q);
      }
      if (!any) {
        return false;
      }
    }
    JsonNode groups = in.path("filterGroups");
    if (!groups.isArray() || groups.isEmpty()) {
      return true;
    }
    for (JsonNode g : groups) {
      boolean all = true;
      for (JsonNode f : g.path("filters")) {
        all &= passes(r, f);
      }
      if (all) {
        return true;
      }
    }
    return false;
  }

  /** A property's value as a number: a time as milliseconds, a number as itself, else null. */
  private static Double number(String v) {
    if (v == null) {
      return null;
    }
    try {
      return Double.parseDouble(v);
    } catch (NumberFormatException no) {
      try {
        return (double) Instant.parse(v).toEpochMilli();
      } catch (RuntimeException notATime) {
        return null;
      }
    }
  }

  private static int cmp(String have, String want) {
    Double a = number(have);
    Double b = number(want);
    return a != null && b != null ? Double.compare(a, b) : have.compareTo(want);
  }

  private boolean passes(Rec r, JsonNode f) {
    String name = f.path("propertyName").asString();
    String op = f.path("operator").asString();
    JsonNode pv = r.props.get(name);
    String have = pv == null || pv.isNull() ? null : pv.asString();
    String want = f.path("value").asString(null);
    return switch (op) {
      case "HAS_PROPERTY" -> have != null;
      case "NOT_HAS_PROPERTY" -> have == null;
      case "EQ" -> have != null && cmp(have, want) == 0;
      case "NEQ" -> have == null || cmp(have, want) != 0;
      case "LT" -> have != null && cmp(have, want) < 0;
      case "LTE" -> have != null && cmp(have, want) <= 0;
      case "GT" -> have != null && cmp(have, want) > 0;
      case "GTE" -> have != null && cmp(have, want) >= 0;
      case "BETWEEN" -> have != null && cmp(have, want) >= 0 && cmp(have, f.path("highValue").asString()) <= 0;
      case "IN", "NOT_IN" -> {
        boolean in = false;
        for (JsonNode v : f.path("values")) {
          in |= have != null && cmp(have, v.asString()) == 0;
        }
        yield op.equals("IN") == in;
      }
      case "CONTAINS_TOKEN" -> have != null && have.toLowerCase().contains(want.toLowerCase().replace("*", ""));
      case "NOT_CONTAINS_TOKEN" -> have == null || !have.toLowerCase().contains(want.toLowerCase().replace("*", ""));
      default -> throw new IllegalArgumentException("operator " + op);
    };
  }

  Set<String> typesWithRecords() {
    return new HashSet<>(objects.keySet());
  }
}
