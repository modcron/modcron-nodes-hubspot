// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.hubspot;

import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.kit.testing.SmallServer;
import com.modcron.node.MemoryEstimate;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * The cap test's work, run by {@link LimitTest} in a JVM of its own at 128 MB, the smallest server:
 * two searches at once, in a real engine with working memory sized as a server sizes it ({@link
 * SmallServer}), against a stand-in that makes its pages as they are asked for. By default each is
 * an object type of just under the node's cap ({@link HubSpotSearch#RESULT_CHARS} of text): more
 * than the share holds at 12 times ({@link MemoryEstimate#jsonText}), so each is refused in words.
 * With the argument {@code share} each is what the share holds alone but not both: one at least
 * must be given.
 *
 * <p>Neither search may wait for the other's room while it holds records: each is given whole or
 * refused in words, at once, and neither ends in an exit. Exits 0 when so; 1 otherwise.
 */
public final class TwoSearchesAtTheCap {
  static final long RECORD = recordText().length() + 1L;
  static final int CAP_RECORDS = (int) (HubSpotSearch.RESULT_CHARS * 95 / 100 / RECORD);
  /** About 10 MB of the 16 MiB share, as {@link MemoryEstimate#jsonText} counts them. */
  static final int SHARE_RECORDS = (int) (10_000_000 / MemoryEstimate.jsonText(RECORD));

  private TwoSearchesAtTheCap() {}

  private static String recordText() {
    StringBuilder b = new StringBuilder();
    TwoAtTheLimit.record(b, 1);
    return b.toString();
  }

  public static void main(String[] args) throws Exception {
    boolean share = args.length > 0 && args[0].equals("share");
    // "512": on a 512 MB server each search just under the cap is what the share holds alone: one at least is given whole
    boolean at512 = args.length > 0 && args[0].equals("512");
    int records = share ? SHARE_RECORDS : CAP_RECORDS;
    System.out.println("Heap: " + (Runtime.getRuntime().maxMemory() >> 20) + " MB, records per search: " + records);
    boolean ok;
    try (FakeService fake = FakeService.start()) {
      fake.on("GET", "/account-info/v3/details", s -> Answer.json("{\"portalId\":1}"));
      fake.on("POST", "/crm/v3/objects/contacts/search", s -> TwoAtTheLimit.page(s, records));
      fake.on("POST", "/crm/v3/objects/companies/search", s -> TwoAtTheLimit.page(s, records));
      try (SmallServer server = SmallServer.start(HubSpotSearch.class, HubSpotAccount.class, TwoAtTheLimit.Once.class, TwoAtTheLimit.Words.class)) {
        System.out.println("Working memory: " + (server.workBytes() >> 20) + " MB");
        server.service("acct", new HubSpotAccount(FakeHubSpot.TOKEN, fake.base()));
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
        server.deploy(); // both start at once
        server.awaitArrived(2, Duration.ofSeconds(200));
        int given = 0;
        int refused = 0;
        boolean fine = true;
        for (SmallServer.Arrived a : server.arrived()) {
          JsonNode p = a.payload();
          if (p.has("refused")) {
            String why = p.path("refused").asString();
            System.out.println("refused in words: " + why);
            refused++;
            fine &= why.contains("working memory") || why.startsWith("The result is over 4 MB after ");
          } else if (p.has("hubspot")) {
            int n = p.path("hubspot").path("count").asInt();
            System.out.println("gave " + n + " records");
            given++;
            fine &= n == records && !p.path("hubspot").path("truncated").asBoolean();
          }
        }
        System.out.println("given " + given + ", refused " + refused);
        // a search of the cap's size is 12 times that in working memory, more than the share: refused, never given;
        // the share holds one search of its own size, not two: at least one is given whole
        ok = fine && given + refused == 2 && (share || at512 ? given >= 1 : given == 0);
      }
    }
    System.exit(ok ? 0 : 1);
  }
}
