// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.hubspot;

import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.kit.testing.SmallServer;
import com.modcron.node.Field;
import com.modcron.node.MemoryEstimate;
import com.modcron.node.Message;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.ProcessNode;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The limit test's work, run by {@link LimitTest} in a JVM of its own at 128 MB, the smallest
 * server: in a real engine with working memory sized as a server sizes it ({@link SmallServer}),
 * three at once, against a stand-in that makes its pages as they are asked for:
 *
 * <ul>
 *   <li>HubSpot In, from the start of an object type of 10,000 records of about 1.6 KB each (16 MB of
 *       them, a page of 100 at a time);
 *   <li>HubSpot Search at its largest record count (10,000) over the same records: more than a node
 *       holds, so it must be refused in words, not cut and not an exit;
 *   <li>HubSpot Search over {@link #MEDIUM} such records (about 0.7 MB of text, which {@link MemoryEstimate#jsonText} reserves 12 times over): within what it holds, so it must give them
 *       all, or, when the big search holds most of the working memory at that moment, be refused in
 *       words for want of room; and the same search again once the big one is refused, which must give
 *       them all.
 * </ul>
 *
 * Prints what arrived; exits 0 when HubSpot In sent every record once, in order, the big search was
 * refused in words and the medium ones were given whole (or the first refused for room); 1 otherwise.
 */
public final class TwoAtTheLimit {
  static final int BIG = 10_000;
  static final Instant T0 = Instant.parse("2026-12-08T10:00:00Z");
  static final String FILLER = "x".repeat(1_600);
  /** What a node reserves for one result it holds as parsed JSON, besides another at its limit: about 0.7 MB of text at 12 times, beside HubSpot In's 4 MiB. */
  static final long RESULT_RESERVE = 8_000_000;
  static final JsonMapper JSON = JsonMapper.builder().build();

  /** The records that fit: what {@link MemoryEstimate#jsonText} reserves for them stays within {@link #RESULT_RESERVE}. */
  static final int MEDIUM = (int) (RESULT_RESERVE / MemoryEstimate.jsonText(recordText().length() + 1));

  private TwoAtTheLimit() {}

  private static String recordText() {
    StringBuilder b = new StringBuilder();
    record(b, 1);
    return b.toString();
  }

  /** Sends one Modcron message at start. */
  @NodeType(id = "hubspot-limit-once", name = "Once", category = "triggers")
  public static class Once implements TriggerNode<Once.Config> {
    public record Config(@Field String note) {}

    @Override
    public void start(TriggerHost<Config> host) {
      Thread.ofVirtual().start(() -> host.emit("out", host.newMessage(host.json().objectNode())));
    }
  }

  /** Puts an error's words in the payload, for the sink, which keeps payloads only. */
  @NodeType(id = "hubspot-limit-words", name = "Words", category = "general")
  public static class Words implements ProcessNode<Words.Config> {
    public record Config(@Field String note) {}

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) {
      String what = in.error() == null ? "(no error)" : in.error().what();
      String by = in.error() == null ? "" : in.error().nodeId();
      return Outputs.to("out", in.withPayload(host.json().objectNode().put("refused", what).put("by", by)));
    }
  }

  static String time(int i) {
    return FakeHubSpot.TIME.format(T0.plusMillis(i * 100L));
  }

  static void record(StringBuilder b, int i) {
    b.append("{\"id\":\"").append(i).append("\",\"properties\":{\"firstname\":\"r").append(i)
        .append("\",\"notes\":\"").append(FILLER).append("\",\"lastmodifieddate\":\"").append(time(i))
        .append("\"},\"createdAt\":\"").append(FakeHubSpot.TIME.format(T0)).append("\",\"updatedAt\":\"").append(time(i))
        .append("\",\"archived\":false}");
  }

  /** A page of an object type of this many records as HubSpot gives it: from the offset, or from a time. */
  static Answer page(FakeService.Seen s, int total) {
    JsonNode in = JSON.readTree(s.text());
    int size = in.path("limit").asInt(10);
    int first = in.has("after") ? Integer.parseInt(in.path("after").asString()) + 1 : 1;
    JsonNode filter = in.path("filterGroups").path(0).path("filters").path(0);
    if (filter.has("value") && !in.has("after")) {
      long from = Long.parseLong(filter.path("value").asString()) - T0.toEpochMilli();
      first = (int) Math.max(1, from / 100); // a record every 100 ms
    }
    StringBuilder b = new StringBuilder("{\"total\":").append(total).append(",\"results\":[");
    int last = Math.min(total, first + size - 1);
    for (int i = first; i <= last; i++) {
      if (i > first) {
        b.append(',');
      }
      record(b, i);
    }
    b.append(']');
    if (last < total) {
      b.append(",\"paging\":{\"next\":{\"after\":\"").append(last).append("\"}}");
    }
    return Answer.json(b.append('}').toString());
  }

  /**
   * A refusal in words by the server's working memory, naming the node: either that no room is free
   * now ("of working memory") or that the node's need is more than the server's working memory, given
   * only alone ("more than this server's working memory").
   */
  static boolean refusedForRoom(String why, String node) {
    return why.contains(node) && (why.contains("of working memory") || why.contains("more than this server's working memory"));
  }

  public static void main(String[] args) throws Exception {
    System.out.println("Heap: " + (Runtime.getRuntime().maxMemory() >> 20) + " MB");
    boolean ok;
    try (FakeService fake = FakeService.start()) {
      fake.on("GET", "/account-info/v3/details", s -> Answer.json("{\"portalId\":1}"));
      fake.on("POST", "/crm/v3/objects/contacts/search", s -> page(s, BIG));
      fake.on("POST", "/crm/v3/objects/companies/search", s -> page(s, MEDIUM));
      try (SmallServer server = SmallServer.start(HubSpotIn.class, HubSpotSearch.class, HubSpotAccount.class, Once.class, Words.class)) {
        System.out.println("Working memory: " + (server.workBytes() >> 20) + " MB");
        server.service("acct", new HubSpotAccount(FakeHubSpot.TOKEN, fake.base()));
        server.node(
                "in",
                "hubspot-in",
                Map.of("account", "acct", "objectType", "contacts", "start", "every record first", "properties", List.of("firstname", "notes")))
            .toSink("in", "out");
        for (String t : List.of("contacts", "companies")) {
          server.node("once-" + t, "hubspot-limit-once", Map.of());
          server.node(
              "search-" + t,
              "hubspot-search",
              Map.of("account", "acct", "objectType", t, "maxRecords", 10_000, "properties", List.of("firstname", "notes")));
          server.node("words-" + t, "hubspot-limit-words", Map.of());
          server.wire("once-" + t, "out", "search-" + t).toSink("search-" + t, "out");
          server.wire("search-" + t, "error", "words-" + t).toSink("words-" + t, "out");
        }
        // when the big search has been refused (its working memory is given back), a search over the same
        // medium object type runs on its own: it must be given whole
        server.node(
            "search-later",
            "hubspot-search",
            Map.of("account", "acct", "objectType", "companies", "maxRecords", 10_000, "properties", List.of("firstname", "notes"), "resultPath", "payload.later"));
        server.wire("words-contacts", "out", "search-later").toSink("search-later", "out");
        server.node("words-later", "hubspot-limit-words", Map.of());
        server.wire("search-later", "error", "words-later").toSink("words-later", "out");
        server.deploy(); // all three start at once
        server.awaitArrived(BIG + 3, Duration.ofSeconds(600));
        long records = 0;
        long next = 1;
        boolean inOrder = true;
        String big = "nothing";
        String medium = "nothing";
        boolean bigOk = false;
        boolean mediumOk = false;
        boolean mediumRefused = false;
        String later = "nothing";
        boolean laterOk = false;
        for (SmallServer.Arrived a : server.arrived()) {
          if (a.payload().has("change")) {
            records++;
            inOrder &= a.payload().path("properties").path("firstname").asString().equals("r" + next++);
          } else if (a.payload().has("later")) {
            int n = a.payload().path("later").path("count").asInt();
            later = n + " records";
            laterOk = n == MEDIUM && !a.payload().path("later").path("truncated").asBoolean();
          } else if (a.payload().has("refused")) {
            String why = a.payload().path("refused").asString();
            // told apart by the node that was refused, never by the words: a refusal is in words
            // either way, by the node's own cap or by the server's working memory naming the node
            if (a.payload().path("by").asString().equals("search-later")) {
              later = "refused in words: " + why; // the search after the big one must be given whole
            } else if (a.payload().path("by").asString().equals("search-contacts")) {
              big = "refused in words: " + why;
              bigOk = why.startsWith("The result is over 4 MB after ") || refusedForRoom(why, "search-contacts");
            } else {
              medium = "refused in words: " + why;
              mediumRefused = true;
            }
          } else if (a.payload().has("hubspot")) {
            int n = a.payload().path("hubspot").path("count").asInt();
            medium = n + " records";
            mediumOk = n == MEDIUM && !a.payload().path("hubspot").path("truncated").asBoolean();
          }
        }
        System.out.println("HubSpot In sent " + records + " of " + BIG + (inOrder ? ", in order" : ", NOT in order"));
        System.out.println("The search for " + BIG + " gave " + big);
        System.out.println("The search over " + MEDIUM + " at the same time gave " + medium);
        System.out.println("The search over " + MEDIUM + " after that gave " + later);
        // at the same time as the big one the server may have no room for both: whole, or refused in words
        boolean mediumFine = mediumOk || mediumRefused && refusedForRoom(medium, "search-companies");
        ok = records == BIG && inOrder && bigOk && mediumFine && laterOk;
      }
    }
    System.exit(ok ? 0 : 1);
  }
}
