// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.hubspot;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.Message;
import com.modcron.testing.NodeHarness;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** HubSpot Get and HubSpot Search on the stand-in HubSpot. */
class ReadTest {
  FakeHubSpot hub;

  @BeforeEach
  void up() throws Exception {
    Gate.reset();
    hub = FakeHubSpot.start();
  }

  @AfterEach
  void down() {
    hub.close();
  }

  void people(int n) {
    for (int i = 0; i < n; i++) {
      hub.tick(10);
      hub.add("contacts", "{\"email\":\"p" + i + "@example.com\",\"firstname\":\"P" + i + "\",\"city\":\"" + (i % 2 == 0 ? "Leeds" : "York") + "\",\"age\":\"" + i + "\"}");
    }
  }

  static Message ask(NodeHarness h, String payload) {
    h.send(payload);
    return h.next("out");
  }

  static JsonNode result(Message m) {
    return m.payload().path("hubspot");
  }

  NodeHarness get(Map<String, Object> config) {
    return Rig.node(HubSpotGet.class, hub, config).start();
  }

  NodeHarness search(Map<String, Object> config) {
    return Rig.node(HubSpotSearch.class, hub, config).start();
  }

  // ---------------------------------------------------------------- get

  @Test
  void getByIdGivesTheRecordAsHubSpotGivesIt() {
    people(3);
    try (NodeHarness h = get(Map.of("properties", List.of("city")))) {
      JsonNode r = result(ask(h, "{\"id\":\"1002\"}"));
      assertThat(r.path("id").asString()).isEqualTo("1002");
      assertThat(r.path("properties").path("email").asString()).isEqualTo("p1@example.com");
      assertThat(r.path("properties").path("city").asString()).isEqualTo("York");
      assertThat(r.path("archived").asBoolean()).isFalse();
      assertThat(hub.seen.stream().filter(s -> s.path().contains("/contacts/1002")).findFirst().orElseThrow().q("properties")).isEqualTo("city");
    }
  }

  @Test
  void getByAUniquePropertyAsksForItByIdProperty() {
    people(3);
    try (NodeHarness h = get(Map.of("findBy", "email", "recordId", "{{payload.mail}}"))) {
      JsonNode r = result(ask(h, "{\"mail\":\"p2@example.com\"}"));
      assertThat(r.path("id").asString()).isEqualTo("1003");
      var s = hub.seen.stream().filter(x -> x.path().contains("/contacts/")).findFirst().orElseThrow();
      assertThat(s.path()).isEqualTo("/crm/v3/objects/contacts/p2%40example.com");
      assertThat(s.q("idProperty")).isEqualTo("email");
    }
  }

  @Test
  void aRecordThatIsNotThereGoesToTheErrorOutputInWords() {
    people(1);
    try (NodeHarness h = get(Map.of())) {
      h.send("{\"id\":\"999\"}");
      Message m = h.next("error");
      assertThat(m.error().what()).contains("HubSpot answered 404 (OBJECT_NOT_FOUND)").contains("no record with that id or value");
    }
  }

  @Test
  void anIdThatIsNotANumberIsRefusedBeforeAnythingIsSent() {
    try (NodeHarness h = get(Map.of())) {
      h.send("{\"id\":\"abc\"}");
      assertThat(h.next("error").error().what()).contains("'abc' is not a record id");
      assertThat(hub.seen.stream().filter(s -> s.path().startsWith("/crm"))).isEmpty();
    }
  }

  @Test
  void aCustomObjectIsNamedByNameByApiNameOrById() {
    hub.add("p_pets", "{\"name\":\"Rex\"}");
    for (String name : List.of("pets", "p_pets")) {
      try (NodeHarness h = get(Map.of("objectType", "custom object", "customObject", name))) {
        assertThat(result(ask(h, "{\"id\":\"1001\"}")).path("properties").path("name").asString()).isEqualTo("Rex");
      }
    }
    try (NodeHarness h = get(Map.of("objectType", "custom object", "customObject", "{{payload.c}}"))) {
      h.send("{\"id\":\"1001\",\"c\":\"../x\"}");
      assertThat(h.next("error").error().what()).contains("is not the name of a custom object");
    }
  }

  @Test
  void getRunsWhenSimulated() {
    people(1);
    try (NodeHarness h = Rig.node(HubSpotGet.class, hub, Map.of()).simulating(true).start()) {
      assertThat(result(ask(h, "{\"id\":\"1001\"}")).path("id").asString()).isEqualTo("1001");
    }
  }

  // ---------------------------------------------------------------- search

  @Test
  void searchFollowsThePagesUpToTheLargestRecordCount() {
    people(250);
    try (NodeHarness h = search(Map.of("maxRecords", 230))) {
      JsonNode r = result(ask(h, "{}"));
      assertThat(r.path("count").asInt()).isEqualTo(230);
      assertThat(r.path("records")).hasSize(230);
      assertThat(r.path("total").asInt()).isEqualTo(250);
      assertThat(r.path("truncated").asBoolean()).isTrue();
      var bodies = hub.searches().stream().map(s -> s.json()).toList();
      assertThat(bodies).hasSize(3);
      assertThat(bodies.get(0).has("after")).isFalse();
      assertThat(bodies.get(1).path("after").asString()).isEqualTo("100");
      assertThat(bodies.get(2).path("limit").asInt()).isEqualTo(30); // only what is left to ask for
    }
  }

  @Test
  void aWholeResultIsNotSaidToBeCut() {
    people(150);
    try (NodeHarness h = search(Map.of("maxRecords", 1000))) {
      JsonNode r = result(ask(h, "{}"));
      assertThat(r.path("count").asInt()).isEqualTo(150);
      assertThat(r.path("truncated").asBoolean()).isFalse();
    }
  }

  @Test
  void theDefaultIs100RecordsAndSaysThereAreMore() {
    people(150);
    try (NodeHarness h = search(Map.of())) {
      JsonNode r = result(ask(h, "{}"));
      assertThat(r.path("count").asInt()).isEqualTo(100);
      assertThat(r.path("truncated").asBoolean()).isTrue();
    }
  }

  @Test
  void searchAsksWithFiltersAllOfThemTextPropertiesAndASort() {
    people(10);
    Map<String, Object> c =
        Map.of(
            "text", "{{payload.t}}",
            "filters",
                List.of(
                    Map.of("property", "city", "operator", "EQ", "value", "Leeds"),
                    Map.of("property", "age", "operator", "GTE", "value", "{{payload.min}}")),
            "properties", List.of("city", "age"),
            "sortBy", "age",
            "sortDirection", "descending");
    try (NodeHarness h = search(c)) {
      JsonNode r = result(ask(h, "{\"t\":\"example.com\",\"min\":\"4\"}"));
      assertThat(r.path("records").size()).isEqualTo(3); // ages 4, 6, 8 in Leeds
      assertThat(r.path("records").get(0).path("properties").path("age").asString()).isEqualTo("8");
      JsonNode body = hub.searches().getFirst().json();
      assertThat(body.path("query").asString()).isEqualTo("example.com");
      assertThat(body.path("filterGroups")).hasSize(1);
      assertThat(body.path("filterGroups").get(0).path("filters")).hasSize(2);
      assertThat(body.path("filterGroups").get(0).path("filters").get(1).path("value").asString()).isEqualTo("4");
      assertThat(body.path("sorts").get(0).path("direction").asString()).isEqualTo("DESCENDING");
    }
  }

  @Test
  void anyOneOfTheFiltersIsOneGroupEach() {
    people(10);
    Map<String, Object> c =
        Map.of(
            "match", "any one of the filters",
            "filters",
                List.of(
                    Map.of("property", "age", "operator", "EQ", "value", "1"),
                    Map.of("property", "age", "operator", "IN", "value", "3, 5"),
                    Map.of("property", "age", "operator", "BETWEEN", "value", "8", "valueTo", "9"),
                    Map.of("property", "city", "operator", "NOT_HAS_PROPERTY")));
    try (NodeHarness h = search(c)) {
      JsonNode r = result(ask(h, "{}"));
      assertThat(r.path("records").size()).isEqualTo(5); // ages 1, 3, 5, 8, 9
      JsonNode body = hub.searches().getFirst().json();
      assertThat(body.path("filterGroups")).hasSize(4);
      assertThat(body.path("filterGroups").get(1).path("filters").get(0).path("values").get(1).asString()).isEqualTo("5");
      assertThat(body.path("filterGroups").get(2).path("filters").get(0).path("highValue").asString()).isEqualTo("9");
      assertThat(body.path("filterGroups").get(3).path("filters").get(0).has("value")).isFalse();
    }
  }

  @Test
  void tooManyFiltersForHubSpotAreRefusedInWords() {
    var filters = new java.util.ArrayList<Map<String, Object>>();
    for (int i = 0; i < 7; i++) {
      filters.add(Map.of("property", "age", "operator", "GT", "value", "1"));
    }
    var c = com.modcron.node.Configs.build(HubSpotSearch.Config.class, Map.of("account", "a", "filters", filters));
    assertThat(new HubSpotSearch().validate(c, null)).extracting(com.modcron.node.Problem::field).contains("filters");
    assertThat(org.junit.jupiter.api.Assertions.assertThrows(com.modcron.node.NodeError.class, () -> HubSpotSearch.groups(c, null)).getMessage())
        .contains("at most 6 filters");
  }

  @Test
  void searchRunsWhenSimulated() {
    people(3);
    try (NodeHarness h = Rig.node(HubSpotSearch.class, hub, Map.of()).simulating(true).start()) {
      assertThat(result(ask(h, "{}")).path("count").asInt()).isEqualTo(3);
    }
  }

  @Test
  void anArchivedRecordIsNotFoundBySearch() {
    people(2);
    hub.record("contacts", "1001").archived = true;
    try (NodeHarness h = search(Map.of())) {
      assertThat(result(ask(h, "{}")).path("count").asInt()).isEqualTo(1);
    }
  }

  @Test
  void aLostAnswerToASearchIsAskedAgainBecauseASearchChangesNothing() {
    people(2);
    try (NodeHarness h = search(Map.of())) {
      hub.loseNextAnswers(1);
      h.send("{}");
      for (int i = 0; i < 40 && h.received("out").isEmpty(); i++) {
        Rounds.sleep(50);
        h.advance(java.time.Duration.ofSeconds(10));
      }
      assertThat(result(h.received("out").getFirst()).path("count").asInt()).isEqualTo(2);
      assertThat(hub.searches()).hasSize(2);
    }
  }
}
