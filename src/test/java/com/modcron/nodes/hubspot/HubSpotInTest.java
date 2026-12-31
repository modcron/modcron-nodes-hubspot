// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.hubspot;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.PollingTrigger;
import com.modcron.node.Context;
import com.modcron.node.Message;
import com.modcron.node.NodeType;
import com.modcron.node.TriggerHost;
import com.modcron.testing.NodeHarness;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** HubSpot In on the stand-in HubSpot. */
class HubSpotInTest {
  static final Duration EVERY = Duration.ofSeconds(60);

  FakeHubSpot hub;

  @BeforeEach
  void up() throws Exception {
    Gate.reset();
    Rig.WAITS.clear();
    hub = FakeHubSpot.start();
  }

  @AfterEach
  void down() {
    hub.close();
  }

  FakeHubSpot.Rec add(String name) {
    return hub.add("contacts", "{\"email\":\"" + name.replace(' ', '.') + "@example.com\",\"firstname\":\"" + name + "\"}");
  }

  NodeHarness.Builder in(Map<String, ?> config) {
    return Rig.in(hub, config);
  }

  static List<String> names(NodeHarness h) {
    return h.received("out").stream().map(m -> m.payload().path("properties").path("firstname").asString()).toList();
  }

  static List<String> changes(NodeHarness h) {
    return h.received("out").stream().map(m -> m.payload().path("change").asString()).toList();
  }

  static void poll(NodeHarness h) {
    Rounds.advance(h, EVERY);
  }

  // ---------------------------------------------------------------- what it sends

  @Test
  void itSendsNothingThatIsAlreadyThereThenWhatIsNewAndWhatChanged() {
    var a = add("old a");
    add("old b");
    hub.tick(1000);
    try (NodeHarness h = Rounds.started(in(Map.of("properties", List.of("firstname"))))) {
      assertThat(h.received("out")).isEmpty();
      poll(h);
      assertThat(h.received("out")).isEmpty(); // nothing happened: nothing sent
      hub.tick(1000);
      add("new c");
      hub.tick(1000);
      hub.change("contacts", a.id, "{\"city\":\"York\"}");
      poll(h);
      assertThat(names(h)).containsExactly("new c", "old a");
      assertThat(changes(h)).containsExactly("created", "updated");
      JsonNode m = h.received("out").get(1).payload();
      assertThat(m.path("id").asString()).isEqualTo(a.id);
      assertThat(m.path("objectType").asString()).isEqualTo("contacts");
      assertThat(m.path("properties").path("email").asString()).isEqualTo("old.a@example.com");
      assertThat(m.path("modifiedTime").asString()).isEqualTo("2026-12-08T10:00:03.000Z");
      assertThat(m.path("createdAt").asString()).isEqualTo("2026-12-08T10:00:00.000Z");
      assertThat(m.path("archived").asBoolean()).isFalse();
      poll(h);
      assertThat(h.received("out")).hasSize(2); // no change since: nothing again
    }
  }

  @Test
  void theSearchAsksForTheChangedTimePropertyOldestFirstFromTheWindow() {
    add("a");
    hub.tick(60_000);
    try (NodeHarness h = Rounds.started(in(Map.of("properties", List.of("city"))))) {
      hub.tick(1000);
      add("b");
      poll(h);
      JsonNode body = hub.searches().getLast().json();
      assertThat(body.path("sorts").get(0).path("propertyName").asString()).isEqualTo("lastmodifieddate");
      assertThat(body.path("sorts").get(0).path("direction").asString()).isEqualTo("ASCENDING");
      var f = body.path("filterGroups").get(0).path("filters").get(0);
      assertThat(f.path("propertyName").asString()).isEqualTo("lastmodifieddate");
      assertThat(f.path("operator").asString()).isEqualTo("GTE");
      assertThat(Instant.ofEpochMilli(Long.parseLong(f.path("value").asString()))).isEqualTo(Instant.parse("2026-12-08T09:59:30.000Z")); // 30 s before the newest change there was
      assertThat(body.path("properties").get(0).asString()).isEqualTo("lastmodifieddate");
      assertThat(body.path("properties").get(1).asString()).isEqualTo("city");
    }
  }

  @Test
  void otherObjectTypesUseHsLastmodifieddate() {
    hub.add("deals", "{\"dealname\":\"old\"}");
    hub.tick(1000);
    try (NodeHarness h = Rounds.started(in(Map.of("objectType", "deals", "properties", List.of("dealname"))))) {
      hub.tick(1000);
      hub.add("deals", "{\"dealname\":\"new deal\"}");
      poll(h);
      assertThat(h.received("out")).hasSize(1);
      assertThat(h.received("out").getFirst().payload().path("properties").path("dealname").asString()).isEqualTo("new deal");
      assertThat(hub.searches().getLast().path()).isEqualTo("/crm/v3/objects/deals/search");
      assertThat(hub.searches().getLast().json().path("sorts").get(0).path("propertyName").asString()).isEqualTo("hs_lastmodifieddate");
    }
  }

  @Test
  void aCustomObjectIsWatchedByName() {
    hub.add("p_pets", "{\"name\":\"old\"}");
    hub.tick(1000);
    try (NodeHarness h = Rounds.started(in(Map.of("objectType", "custom object", "customObject", "pets")))) {
      hub.tick(1000);
      hub.add("p_pets", "{\"name\":\"Rex\"}");
      poll(h);
      assertThat(h.received("out")).hasSize(1);
      assertThat(h.received("out").getFirst().payload().path("objectType").asString()).isEqualTo("p_pets");
    }
  }

  @Test
  void aRecordChangedSeveralTimesBetweenPollsIsSentOnceAsItIsThen() {
    var a = add("a");
    hub.tick(1000);
    try (NodeHarness h = Rounds.started(in(Map.of()))) {
      for (int i = 1; i <= 3; i++) {
        hub.tick(1000);
        hub.change("contacts", a.id, "{\"city\":\"step " + i + "\"}");
      }
      poll(h);
      assertThat(h.received("out")).hasSize(1);
      assertThat(h.received("out").getFirst().payload().path("modifiedTime").asString()).isEqualTo("2026-12-08T10:00:04.000Z");
    }
  }

  @Test
  void aRecordMadeAndChangedBetweenPollsIsNew() {
    try (NodeHarness h = Rounds.started(in(Map.of()))) {
      hub.tick(1000);
      var a = add("a");
      hub.tick(1000);
      hub.change("contacts", a.id, "{\"city\":\"York\"}");
      poll(h);
      assertThat(changes(h)).containsExactly("created");
    }
  }

  @Test
  void newOnlyAndChangedOnlyKeepTheirOwnAndStillMoveOn() {
    var a = add("a");
    hub.tick(1000);
    try (NodeHarness h = Rounds.started(in(Map.of("send", "new", "properties", List.of("firstname"))));
        NodeHarness c = Rounds.started(in(Map.of("send", "changed", "properties", List.of("firstname"))))) {
      hub.tick(1000);
      add("b");
      hub.tick(1000);
      hub.change("contacts", a.id, "{\"city\":\"York\"}");
      poll(h);
      poll(c);
      assertThat(names(h)).containsExactly("b");
      assertThat(names(c)).containsExactly("a");
      poll(h);
      poll(c);
      assertThat(h.received("out")).hasSize(1);
      assertThat(c.received("out")).hasSize(1);
    }
  }

  @Test
  void everyRecordFirstSendsWhatThereIsOldestChangeFirstThenGoesOn() {
    for (int i = 0; i < 250; i++) {
      hub.tick(10);
      add("r" + i);
    }
    try (NodeHarness h = Rounds.started(in(Map.of("start", "every record first", "properties", List.of("firstname"))))) {
      List<String> got = names(h);
      assertThat(got).hasSize(250);
      for (int i = 0; i < 250; i++) {
        assertThat(got.get(i)).isEqualTo("r" + i);
      }
      assertThat(changes(h)).allMatch(c -> c.equals("created"));
      var searches = hub.searches();
      assertThat(searches.get(0).json().has("after")).isFalse();
      assertThat(searches.get(0).json().has("filterGroups")).isFalse(); // nothing is older than the start of time
      assertThat(searches.get(0).json().path("limit").asInt()).isEqualTo(100);
      assertThat(searches.get(1).json().has("after")).isFalse(); // the next poll asks again from the saved place
      assertThat(searches.get(1).json().path("filterGroups").get(0).path("filters").get(0).path("operator").asString()).isEqualTo("GTE");
      poll(h);
      assertThat(h.received("out")).hasSize(250);
    }
  }

  // ---------------------------------------------------------------- no repeat, no loss

  @Test
  void aRestartLosesAndRepeatsNothing() {
    add("a");
    hub.tick(1000);
    try (NodeHarness h = Rounds.started(in(Map.of("properties", List.of("firstname"))))) {
      hub.tick(1000);
      add("b");
      add("c"); // the same millisecond as b
      poll(h);
      assertThat(names(h)).containsExactlyInAnyOrder("b", "c");
      h.restart(); // as a server restart or an upgrade does: node context stays
      Rounds.quiet();
      assertThat(h.received("out")).hasSize(2); // nothing again
      add("d"); // the same millisecond as b and c, after the restart
      hub.tick(500);
      add("e");
      poll(h);
      assertThat(names(h)).containsExactlyInAnyOrder("b", "c", "d", "e");
      assertThat(new HashSet<>(names(h))).hasSize(4);
      poll(h);
      assertThat(h.received("out")).hasSize(4);
    }
  }

  @Test
  void changesWhileItWasStoppedAreSentWhenItStartsAgain() {
    add("a");
    hub.tick(1000);
    try (NodeHarness h = Rounds.started(in(Map.of("properties", List.of("firstname"))))) {
      hub.tick(1000);
      add("while stopped");
      hub.tick(1000);
      add("also while stopped");
      h.restart();
      Rounds.quiet();
      poll(h);
      assertThat(names(h)).containsExactly("while stopped", "also while stopped");
    }
  }

  @Test
  void manyChangesInOneMillisecondAreAllSentOnceAcrossPages() {
    for (int i = 0; i < 230; i++) {
      add("same " + i); // the clock stands still: one time for all
    }
    hub.tick(1000);
    try (NodeHarness h = Rounds.started(in(Map.of("start", "every record first", "properties", List.of("firstname"))))) {
      assertThat(names(h)).hasSize(230);
      assertThat(new HashSet<>(names(h))).hasSize(230);
      poll(h);
      assertThat(h.received("out")).hasSize(230);
      add("one more at that very time"); // not later than the others: the clock was not moved
      hub.tick(1);
      poll(h);
      assertThat(h.received("out")).hasSize(231);
    }
  }

  @Test
  void aChangeThatBecomesVisibleLateIsStillSent() {
    add("a");
    hub.tick(1000);
    try (NodeHarness h = Rounds.started(in(Map.of("properties", List.of("firstname"))))) {
      hub.tick(1000);
      var late = add("late"); // made first, but HubSpot's search shows it only after the next one
      late.visibleAt = Instant.MAX;
      hub.tick(300);
      add("visible");
      poll(h);
      assertThat(names(h)).containsExactly("visible");
      late.visibleAt = null;
      poll(h);
      assertThat(names(h)).containsExactly("visible", "late");
      poll(h);
      assertThat(h.received("out")).hasSize(2);
    }
  }

  @Test
  void aBurstTheRestOfWhichIsAskedForAfterAnInterruptedPollIsNotRepeated() {
    for (int i = 0; i < 130; i++) {
      hub.tick(10);
      add("r" + i);
    }
    try (NodeHarness h = Rounds.started(in(Map.of("start", "every record first", "properties", List.of("firstname"))))) {
      h.restart();
      Rounds.quiet();
      poll(h);
      assertThat(names(h)).hasSize(130);
      assertThat(new HashSet<>(names(h))).hasSize(130);
    }
  }

  /** A saved place as an earlier version wrote it, put in the node's context before it starts. */
  @NodeType(id = "hubspot-in-placed", name = "HubSpot In", category = "hubspot")
  public static class Placed extends Rig.TestIn {
    static volatile String place;

    @Override
    protected void started(TriggerHost<Config> host) throws Exception {
      if (place != null) {
        host.context(Context.Level.NODE).set(PollingTrigger.PLACE_KEY, FakeHubSpot.JSON.readTree(place));
      }
      super.started(host);
    }
  }

  NodeHarness.Builder placed() {
    return NodeHarness.of(Placed.class)
        .config(Map.of("account", "acct", "objectType", "contacts", "properties", List.of("firstname")))
        .service("acct", hub.account());
  }

  @Test
  void aPlaceSavedByAnEarlierVersionIsReadByThisOne() {
    hub.at("2026-12-08T10:00:01.000Z");
    add("before the window"); // 10:00:01
    hub.at("2026-12-08T10:00:07.000Z");
    var sent = add("already sent"); // 10:00:07
    add("same time, not sent yet"); // 10:00:07 too
    hub.at("2026-12-08T10:00:09.500Z");
    add("new");
    Placed.place =
        "{\"scope\":\"contacts/lastmodifieddate\",\"from\":\"2026-12-08T10:00:05.000Z\","
            + "\"seen\":[[\"" + sent.id + "\",\"2026-12-08T10:00:07.000Z\"]]}";
    try (NodeHarness h = Rounds.started(placed())) {
      assertThat(names(h)).containsExactly("same time, not sent yet", "new");
      assertThat(h.log()).noneMatch(l -> l.contains("reading from the start again"));
    } finally {
      Placed.place = null;
    }
  }

  @Test
  void aPlaceOfAnotherObjectTypeOrPropertyIsNotUsed() {
    add("a");
    hub.tick(1000);
    Placed.place = "{\"scope\":\"deals/hs_lastmodifieddate\",\"from\":\"2026-12-08T09:00:00.000Z\",\"seen\":[]}";
    try (NodeHarness h = Rounds.started(placed())) {
      assertThat(h.received("out")).isEmpty(); // read as a first run: from now on
      assertThat(h.log()).anyMatch(l -> l.contains("changed: reading from the start again, as on a first run"));
      Object saved = h.context(Context.Level.NODE).get(PollingTrigger.PLACE_KEY).path("scope").asString();
      assertThat(saved).isEqualTo("contacts/lastmodifieddate");
    } finally {
      Placed.place = null;
    }
  }

  @Test
  void aPlaceIsKeptAcrossAnUpgradeOfTheNode() {
    add("a");
    hub.tick(1000);
    try (NodeHarness h = Rounds.started(in(Map.of("properties", List.of("firstname"))))) {
      hub.tick(1000);
      add("b");
      poll(h);
      JsonNode saved = h.context(Context.Level.NODE).get(PollingTrigger.PLACE_KEY);
      assertThat(saved.path("scope").asString()).isEqualTo("contacts/lastmodifieddate");
      assertThat(saved.path("seen")).isNotEmpty();
    }
  }

  // ---------------------------------------------------------------- trouble, in words

  @Test
  void anAnswerOverTheStopIsRefusedInWords() throws Exception {
    var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/", x -> overTheStop(x, "{\"total\":1,\"results\":[{\"id\":\"1\",\"createdAt\":\"2026-01-01T00:00:00.000Z\",\"updatedAt\":\"2026-01-01T00:00:00.000Z\",\"properties\":{\"lastmodifieddate\":\"2026-01-01T00:00:00.000Z\",\"firstname\":\"", "\"}}]}"));
    server.start();
    try {
      var account = new HubSpotAccount(FakeHubSpot.TOKEN, "http://127.0.0.1:" + server.getAddress().getPort());
      try (NodeHarness h = Rounds.started(NodeHarness.of(Rig.TestIn.class).config(Map.of("account", "acct", "objectType", "contacts", "start", "every record first")).service("acct", account))) {
        assertThat(h.awaitAlarm().text()).contains("needs a change by an operator").contains("The answer from HubSpot is larger than " + (HubSpotApi.ANSWER_STOP_BYTES >> 20) + " MB");
      }
    } finally {
      server.stop(0);
    }
  }

  @Test
  void aChangedTimePropertyThatIsNotThereIsAnAlarmFromTheFirstPollAndKeptTrying() {
    add("a");
    try (NodeHarness h = Rounds.started(in(Map.of("modifiedProperty", "badtime", "start", "every record first")))) {
      assertThat(h.awaitAlarm().text()).contains("needs a change by an operator").contains("400 (VALIDATION_ERROR)");
      int asked = hub.searches().size();
      for (int i = 0; i < 30; i++) {
        poll(h);
      }
      assertThat(hub.searches().size()).isGreaterThan(asked + PollingTrigger.GIVE_UP_AFTER);
      assertThat(String.join("\n", h.log()))
          .contains("HubSpot answered 400 (VALIDATION_ERROR)")
          .contains("badtime")
          .doesNotContain("before the trigger stops polling");
    }
  }

  @Test
  void aMissingScopeKeepsItTryingUntilItIsGiven() {
    add("a");
    hub.tick(1000);
    try (NodeHarness h = Rounds.started(in(Map.of("properties", List.of("firstname"))))) {
      hub.tick(1000);
      add("b");
      hub.denied.put("contacts/read", true);
      for (int i = 0; i < 12; i++) {
        poll(h);
      }
      assertThat(h.awaitAlarm().text()).contains("needs a change by an operator").contains("403");
      assertThat(String.join("\n", h.log())).doesNotContain("before the trigger stops polling");
      hub.denied.clear();
      for (int i = 0; i < 8 && h.alarm() != null; i++) {
        Rounds.advance(h, Duration.ofMinutes(20));
      }
      assertThat(h.alarm()).isNull();
      assertThat(names(h)).containsExactly("b");
    }
  }

  @Test
  void aRefusedTokenIsTriedFiveTimesOverTheSpanAndNoMoreUntilItIsPutRight() {
    add("a");
    String wrong = "pat-na1-WRONGWRONG-ffffffff-eeee-dddd-cccc-bbbbbbbbbbbb";
    NodeHarness.Builder account = NodeHarness.of(Rig.TestIn.class).config(Map.of("account", "acct", "objectType", "contacts", "start", "every record first")).service("acct", new HubSpotAccount(wrong, hub.base()));
    try (NodeHarness h = Rounds.started(account)) {
      for (int i = 0; i < 16; i++) {
        poll(h);
      }
      assertThat(hub.seen).hasSizeLessThan(PollingTrigger.GIVE_UP_AFTER); // the tries are spread
      for (int i = 0; i < 24; i++) {
        poll(h);
      }
      assertThat(hub.seen).hasSize(PollingTrigger.GIVE_UP_AFTER);
      for (int i = 0; i < 30; i++) {
        poll(h);
      }
      assertThat(hub.seen).hasSize(PollingTrigger.GIVE_UP_AFTER); // the same token is not sent again
      assertThat(h.alarm().text()).contains("refused the sign-in 5 times").contains("goes on by itself").contains("401");
      assertThat(h.alarm().text()).contains("Correct the private app access token in Settings");
      account.service("acct", new HubSpotAccount(FakeHubSpot.TOKEN, hub.base())); // secrets are read live
      poll(h);
      assertThat(h.alarm()).isNull();
      assertThat(names(h)).containsExactly("a");
    }
  }

  @Test
  void aTokenPutRightBetweenTwoTriesIsUsedAtTheNextTick() {
    add("a");
    NodeHarness.Builder account = NodeHarness.of(Rig.TestIn.class).config(Map.of("account", "acct", "objectType", "contacts", "start", "every record first")).service("acct", new HubSpotAccount("pat-na1-WRONGWRONG-ffffffff-eeee-dddd-cccc-bbbbbbbbbbbb", hub.base()));
    try (NodeHarness h = Rounds.started(account)) {
      for (int i = 0; i < 4; i++) {
        poll(h);
      }
      assertThat(hub.seen).hasSize(2);
      account.service("acct", new HubSpotAccount(FakeHubSpot.TOKEN, hub.base()));
      poll(h);
      assertThat(h.alarm()).isNull();
      assertThat(names(h)).containsExactly("a");
    }
  }

  /**
   * The node's own errors that only a change of settings ends: unsorted, they would be taken for a
   * service that answers "not now", and the alarm would not say that somebody has to act.
   */
  @Test
  void whatCannotBeUsedAsItIsSetAsksForAnOperatorsChange() {
    var soft = new org.assertj.core.api.SoftAssertions();
    asksForAChange(soft, "has no private app access token", in(Map.of()).service("acct", new HubSpotAccount("", hub.base())));
    asksForAChange(soft, "Paste the token alone: the token of the service 'acct' has a space or a control character", in(Map.of()).service("acct", new HubSpotAccount("pat two words", hub.base())));
    asksForAChange(soft, "The API server of the HubSpot account service", in(Map.of()).service("acct", new HubSpotAccount("pat-na1-x", "ftp://example.org")));
    soft.assertAll();
  }

  private static void asksForAChange(
      org.assertj.core.api.SoftAssertions soft, String said, NodeHarness.Builder node) {
    try (NodeHarness h = Rounds.started(node)) {
      soft.assertThat(h.awaitAlarm().text()).as(said).contains("needs a change by an operator").contains(said);
    }
  }

  @Test
  void anOutageRaisesTheAlarmAndTheNextPollThatWorksClearsIt() {
    add("a");
    hub.tick(1000);
    try (NodeHarness h = Rounds.started(in(Map.of("properties", List.of("firstname"))))) {
      hub.tick(1000);
      add("b");
      for (int i = 0; i < 5; i++) { // all the tries of one poll
        hub.failNext(FakeHubSpot.Reply.error(503, "UNAVAILABLE", "Service unavailable"));
      }
      poll(h);
      assertThat(h.awaitAlarm().text()).contains("HubSpot");
      for (int i = 0; i < 8 && h.alarm() != null; i++) {
        Rounds.advance(h, Duration.ofMinutes(20));
      }
      assertThat(h.alarm()).isNull();
      assertThat(names(h)).containsExactly("b");
    }
  }

  @Test
  void aThrottleIsWaitedOutAndSaidAndNothingIsLost() {
    add("a");
    hub.tick(1000);
    try (NodeHarness h = Rounds.started(in(Map.of("properties", List.of("firstname"))))) {
      hub.tick(1000);
      add("b");
      hub.failNext(FakeHubSpot.Reply.rateLimit("TEN_SECONDLY_ROLLING"));
      poll(h);
      assertThat(Rig.WAITS).contains(Duration.ofSeconds(10));
      assertThat(h.log()).anyMatch(l -> l.contains("429") && l.contains("waiting 10 s"));
      assertThat(names(h)).containsExactly("b");
    }
  }

  @Test
  void aMissingScopeIsNamedInTheAlarm() {
    add("a");
    hub.denied.put("contacts/read", true);
    try (NodeHarness h = Rounds.started(in(Map.of()))) {
      assertThat(h.awaitAlarm().text()).contains("the private app lacks the scope crm.objects.contacts.read");
    }
  }

  @Test
  void theTokenIsNeverInTheLogOrTheAlarm() {
    add("a");
    String wrong = "pat-na1-WRONGWRONG-ffffffff-eeee-dddd-cccc-bbbbbbbbbbbb";
    try (NodeHarness h =
        Rounds.started(
            NodeHarness.of(Rig.TestIn.class)
                .config(Map.of("account", "acct", "objectType", "contacts"))
                .service("acct", new HubSpotAccount(wrong, hub.base())))) {
      String alarm = h.awaitAlarm().text();
      assertThat(alarm).contains("401").contains("access token was not accepted").doesNotContain(wrong).doesNotContain("WRONGWRONG");
      assertThat(String.join("\n", h.log())).doesNotContain(wrong).doesNotContain("WRONGWRONG");
    }
  }

  @Test
  void theDraftCheckRefusesWhatCannotWork() {
    var bad = com.modcron.node.Configs.build(HubSpotIn.Config.class, Map.of("account", "a", "pollSeconds", 1, "objectType", "custom object"));
    assertThat(new HubSpotIn().validate(bad, null)).extracting(com.modcron.node.Problem::field).containsExactlyInAnyOrder("pollSeconds", "customObject");
  }

  @Test
  void theMessagesCarryTheRecordsAsHubSpotGaveThem() {
    hub.tick(1000);
    try (NodeHarness h = Rounds.started(in(Map.of("properties", List.of("city"))))) {
      hub.tick(1000);
      hub.add("contacts", "{\"email\":\"x@example.com\",\"city\":\"Leeds\"}");
      poll(h);
      Message m = h.received("out").get(0);
      assertThat(m.payload().path("properties").path("city").asString()).isEqualTo("Leeds");
      assertThat(m.payload().path("properties").has("lastmodifieddate")).isTrue();
      List<String> keys = new ArrayList<>();
      m.payload().propertyNames().forEach(keys::add);
      assertThat(keys).containsExactly("id", "objectType", "properties", "createdAt", "updatedAt", "archived", "change", "modifiedTime");
    }
  }

  @Test
  void recordsChangedWhileAPollPagesOnAreNotSkipped() {
    List<String> ids = new ArrayList<>();
    for (int i = 0; i < 300; i++) {
      hub.tick(400); // a page spans more than the 30 s window
      ids.add(add("r" + i).id);
    }
    int[] searches = {0};
    hub.afterSearch =
        s -> {
          if (!s.json().has("after") && ++searches[0] <= 2) { // after each of the first polls' pages
            for (int k = 0; k < 15; k++) {
              hub.tick(1);
              hub.change("contacts", ids.get(10 + k + searches[0] * 20), "{\"city\":\"moved " + searches[0] + "\"}");
            }
          }
        };
    try (NodeHarness h = Rounds.started(in(Map.of("start", "every record first", "properties", List.of("city"))))) {
      for (int i = 0; i < 4; i++) {
        poll(h);
      }
      var last = new HashMap<String, String>();
      for (Message m : h.received("out")) {
        last.put(m.payload().path("id").asString(), m.payload().path("modifiedTime").asString());
      }
      assertThat(last).hasSize(300);
      for (String id : ids) {
        assertThat(last.get(id)).as(id).isEqualTo(hub.record("contacts", id).props.path("lastmodifieddate").asString());
      }
    }
  }

  @Test
  void searchesKeepToFivePerSecond() {
    hub.enforceRate = true;
    for (int i = 0; i < 250; i++) {
      hub.tick(10);
      add("r" + i);
    }
    try (NodeHarness h = Rounds.started(in(Map.of("start", "every record first", "properties", List.of("firstname"))))) {
      assertThat(h.received("out")).hasSize(250);
      assertThat(hub.mostSearchesInASecond()).isLessThanOrEqualTo(5);
      assertThat(hub.searches().size()).isGreaterThanOrEqualTo(3);
    }
  }

  /** A well-formed answer one MB over the stop, whose length is not said, so only counting it can refuse it. */
  private static void overTheStop(com.sun.net.httpserver.HttpExchange x, String head, String tail) throws java.io.IOException {
    x.getResponseHeaders().add("Content-Type", "application/json");
    x.sendResponseHeaders(200, 0);
    try (var out = x.getResponseBody()) {
      out.write(head.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      byte[] text = new byte[1 << 20];
      java.util.Arrays.fill(text, (byte) 'x');
      for (int i = 0; i <= HubSpotApi.ANSWER_STOP_BYTES >> 20; i++) {
        out.write(text);
      }
      out.write(tail.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    } catch (java.io.IOException gone) {
      // the client stopped reading
    }
  }
}
