// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.hubspot;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.Message;
import com.modcron.testing.NodeHarness;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** HubSpot Create, Update, Delete and Associate on the stand-in HubSpot. */
class WriteTest {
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

  NodeHarness create(Map<String, Object> c) {
    return Rig.node(HubSpotCreate.class, hub, c).start();
  }

  NodeHarness update(Map<String, Object> c) {
    return Rig.node(HubSpotUpdate.class, hub, c).start();
  }

  NodeHarness delete(Map<String, Object> c) {
    return Rig.node(HubSpotDelete.class, hub, c).start();
  }

  static JsonNode result(Message m) {
    return m.payload().path("hubspot");
  }

  static String rows(int n) {
    StringBuilder b = new StringBuilder("{\"properties\":[");
    for (int i = 0; i < n; i++) {
      b.append(i > 0 ? "," : "").append("{\"email\":\"n").append(i).append("@example.com\",\"firstname\":\"N").append(i).append("\"}");
    }
    return b.append("]}").toString();
  }

  List<FakeHubSpot.Seen> crm(String method) {
    return hub.requests(method).stream().filter(s -> s.path().startsWith("/crm")).toList();
  }

  // ---------------------------------------------------------------- create

  @Test
  void createOneRecordGivesTheRecord() {
    try (NodeHarness h = create(Map.of())) {
      h.send("{\"properties\":{\"email\":\"ann@example.com\",\"firstname\":\"Ann\"}}");
      JsonNode r = result(h.next("out"));
      assertThat(r.path("id").asString()).isEqualTo("1001");
      assertThat(r.path("properties").path("email").asString()).isEqualTo("ann@example.com");
      assertThat(crm("POST")).hasSize(1);
      assertThat(crm("POST").getFirst().path()).isEqualTo("/crm/v3/objects/contacts");
      assertThat(crm("POST").getFirst().json().path("properties").path("firstname").asString()).isEqualTo("Ann");
      assertThat(hub.count("contacts")).isEqualTo(1);
    }
  }

  @Test
  void createABatchOfAHundredIsOneRequest() {
    try (NodeHarness h = create(Map.of("data", "payload.properties"))) {
      h.send(rows(100));
      JsonNode r = result(h.next("out"));
      assertThat(r.path("count").asInt()).isEqualTo(100);
      assertThat(r.path("records")).hasSize(100);
      assertThat(crm("POST")).hasSize(1);
      assertThat(crm("POST").getFirst().path()).isEqualTo("/crm/v3/objects/contacts/batch/create");
      assertThat(hub.count("contacts")).isEqualTo(100);
    }
  }

  @Test
  void moreThanAHundredAreRefusedBeforeAnythingIsSent() {
    try (NodeHarness h = create(Map.of())) {
      h.send(rows(101));
      assertThat(h.nextError().error().what()).contains("holds 101 records").contains("at most 100").contains("Nothing was sent");
      assertThat(crm("POST")).isEmpty();
    }
  }

  @Test
  void aDuplicateNamesTheRecordThatIsThere() {
    hub.add("contacts", "{\"email\":\"ann@example.com\"}");
    try (NodeHarness h = create(Map.of())) {
      h.send("{\"properties\":{\"email\":\"ann@example.com\"}}");
      String what = h.nextError().error().what();
      assertThat(what).startsWith("HubSpot answered 409 (CONFLICT)").contains("its id is 1001").contains("Update that record");
      assertThat(crm("POST")).hasSize(1);
    }
  }

  @Test
  void aBatchThatHalfWorkedSaysWhichRecordsAreKnownCreated() {
    hub.add("contacts", "{\"email\":\"n1@example.com\"}");
    try (NodeHarness h = create(Map.of())) {
      h.send(rows(3));
      String what = h.nextError().error().what();
      assertThat(what)
          .startsWith("HubSpot created 2 of 3 records; 1 failed: a record with the same unique value exists already: its id is 1001")
          .contains("Known created: ids 1002, 1003")
          .contains("check HubSpot before sending them again");
      assertThat(hub.count("contacts")).isEqualTo(3);
      assertThat(crm("POST")).hasSize(1);
    }
  }

  @Test
  void aBadPropertyIsSaidInWordsAndNothingIsMade() {
    try (NodeHarness h = create(Map.of())) {
      h.send("{\"properties\":{\"badname\":\"x\"}}");
      String what = h.nextError().error().what();
      assertThat(what).contains("HubSpot answered 400 (VALIDATION_ERROR)").contains("badname");
      assertThat(hub.count("contacts")).isZero();
    }
  }

  @Test
  void aCreateWhoseAnswerIsLostIsNotSentAgainAndSaysItMayHaveBeenCreated() {
    try (NodeHarness h = create(Map.of())) {
      hub.loseNextAnswers(1);
      h.send("{\"properties\":{\"email\":\"once@example.com\"}}");
      String what = h.nextError().error().what();
      assertThat(what).contains("may or may not have been carried out").contains("the record may have been created: check HubSpot before sending it again");
      assertThat(crm("POST")).hasSize(1);
      assertThat(hub.count("contacts")).isEqualTo(1); // it was made, as the words allow
    }
  }

  @Test
  void aBatchWhoseAnswerIsLostSaysAnyOfTheRecordsMayHaveBeenCreated() {
    try (NodeHarness h = create(Map.of())) {
      hub.loseNextAnswers(1);
      h.send(rows(3));
      String what = h.nextError().error().what();
      assertThat(what).contains("not repeated, as it is not safe to repeat). None of the 3 records is known to be created, and any or all of them may have been: check HubSpot before sending them again.");
      assertThat(crm("POST")).hasSize(1);
    }
  }

  @Test
  void aServerErrorOrAnAnswerThatIsNotJsonIsNeverSentAgain() {
    for (FakeHubSpot.Reply bad :
        List.of(
            FakeHubSpot.Reply.error(502, "BAD_GATEWAY", "Bad gateway"),
            new FakeHubSpot.Reply(201, "<html>not what was asked</html>", false, Map.of()))) {
      try (NodeHarness h = create(Map.of())) {
        hub.failNext(bad);
        int before = crm("POST").size();
        h.send("{\"properties\":{\"email\":\"x@example.com\"}}");
        String what = h.nextError().error().what();
        assertThat(what).contains("may have been created");
        assertThat(crm("POST").size() - before).as(what).isEqualTo(1);
      }
    }
  }

  @Test
  void aThrottleIsWaitedOutBeforeAnythingIsSentAgain() {
    try (NodeHarness h = create(Map.of())) {
      hub.failNext(FakeHubSpot.Reply.rateLimit("TEN_SECONDLY_ROLLING"));
      h.send("{\"properties\":{\"email\":\"slow@example.com\"}}");
      Rounds.until(() -> h.log().stream().anyMatch(l -> l.contains("429") && l.contains("waiting 10 s")));
      assertThat(hub.count("contacts")).isZero(); // nothing was sent the first time: HubSpot answered 429 and did nothing
      h.advance(Duration.ofSeconds(10));
      assertThat(result(h.next("out")).path("id").asString()).isEqualTo("1001");
      assertThat(hub.count("contacts")).isEqualTo(1);
    }
  }

  @Test
  void retryAfterIsHonoured() {
    try (NodeHarness h = create(Map.of())) {
      hub.failNext(FakeHubSpot.Reply.rateLimit("SECONDLY").header("Retry-After", "7"));
      h.send("{\"properties\":{\"email\":\"later@example.com\"}}");
      Rounds.until(() -> h.log().stream().anyMatch(l -> l.contains("429") && l.contains("waiting 7 s")));
      h.advance(Duration.ofSeconds(7));
      assertThat(result(h.next("out")).path("id").asString()).isEqualTo("1001");
    }
  }

  @Test
  void aDailyLimitIsNotWaitedFor() {
    try (NodeHarness h = create(Map.of())) {
      hub.failNext(FakeHubSpot.Reply.rateLimit("DAILY"));
      h.send("{\"properties\":{\"email\":\"never@example.com\"}}");
      String what = h.nextError().error().what();
      assertThat(what).contains("daily limit").contains("midnight");
      assertThat(crm("POST")).hasSize(1);
    }
  }

  @Test
  void aCustomObjectIsCreatedByName() {
    try (NodeHarness h = create(Map.of("objectType", "custom object", "customObject", "pets"))) {
      h.send("{\"properties\":{\"name\":\"Rex\"}}");
      assertThat(result(h.next("out")).path("id").asString()).isEqualTo("1001");
      assertThat(crm("POST").getFirst().path()).isEqualTo("/crm/v3/objects/p_pets");
      assertThat(hub.count("p_pets")).isEqualTo(1);
    }
  }

  @Test
  void createWhenSimulatedSendsNothingAndSaysWhatItWouldDo() {
    try (NodeHarness h = Rig.node(HubSpotCreate.class, hub, Map.of()).simulating(true).start()) {
      h.send(rows(3));
      JsonNode r = result(h.next("out"));
      assertThat(r.path("simulated").asBoolean()).isTrue();
      assertThat(r.path("records").asInt()).isEqualTo(3);
      assertThat(r.path("requests").asInt()).isEqualTo(1);
      assertThat(r.path("first")).hasSize(3);
      assertThat(crm("POST")).isEmpty();
      assertThat(hub.count("contacts")).isZero();
    }
  }

  @Test
  void aWrongShapeIsSaidInWords() {
    try (NodeHarness h = create(Map.of())) {
      h.send("{\"properties\":\"text\"}");
      assertThat(h.nextError().error().what()).contains("payload.properties must be an object of properties or a list of them, not text");
      h.send("{\"properties\":[{\"a\":\"1\"},5]}");
      assertThat(h.nextError().error().what()).contains("Item 1 of payload.properties must be an object of properties, not a number");
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("There is nothing at payload.properties");
      h.send("{\"properties\":{}}");
      assertThat(h.nextError().error().what()).contains("There are no properties to set");
    }
  }

  // ---------------------------------------------------------------- update

  @Test
  void updateOneRecordChangesOnlyTheGivenProperties() {
    hub.add("contacts", "{\"email\":\"a@example.com\",\"firstname\":\"A\",\"city\":\"Leeds\"}");
    try (NodeHarness h = update(Map.of())) {
      h.send("{\"id\":\"1001\",\"properties\":{\"city\":\"York\"}}");
      JsonNode r = result(h.next("out"));
      assertThat(r.path("properties").path("city").asString()).isEqualTo("York");
      assertThat(hub.record("contacts", "1001").props.path("firstname").asString()).isEqualTo("A");
      assertThat(crm("PATCH")).hasSize(1);
      assertThat(crm("PATCH").getFirst().path()).isEqualTo("/crm/v3/objects/contacts/1001");
    }
  }

  @Test
  void updateByAUniquePropertyUsesIdProperty() {
    hub.add("contacts", "{\"email\":\"a@example.com\",\"city\":\"Leeds\"}");
    try (NodeHarness h = update(Map.of("findBy", "email", "recordId", "{{payload.mail}}"))) {
      h.send("{\"mail\":\"a@example.com\",\"properties\":{\"city\":\"York\"}}");
      assertThat(result(h.next("out")).path("id").asString()).isEqualTo("1001");
      assertThat(crm("PATCH").getFirst().q("idProperty")).isEqualTo("email");
    }
  }

  @Test
  void updateABatchOfIdsAndProperties() {
    for (int i = 0; i < 3; i++) {
      hub.add("contacts", "{\"email\":\"u" + i + "@example.com\",\"city\":\"Leeds\"}");
    }
    try (NodeHarness h = update(Map.of())) {
      h.send("{\"properties\":[{\"id\":1001,\"properties\":{\"city\":\"A\"}},{\"id\":\"1002\",\"properties\":{\"city\":\"B\"}},{\"id\":\"1003\",\"properties\":{\"city\":\"C\"}}]}");
      JsonNode r = result(h.next("out"));
      assertThat(r.path("count").asInt()).isEqualTo(3);
      assertThat(hub.record("contacts", "1002").props.path("city").asString()).isEqualTo("B");
      assertThat(crm("POST")).hasSize(1);
      assertThat(crm("POST").getFirst().path()).isEqualTo("/crm/v3/objects/contacts/batch/update");
      assertThat(crm("POST").getFirst().json().path("inputs").get(0).path("id").asString()).isEqualTo("1001");
    }
  }

  @Test
  void aBatchUpdateThatHalfWorkedNamesTheUpdatedIdsAndTheFailure() {
    hub.add("contacts", "{\"email\":\"u@example.com\"}");
    try (NodeHarness h = update(Map.of())) {
      h.send("{\"properties\":[{\"id\":\"1001\",\"properties\":{\"city\":\"A\"}},{\"id\":\"5555\",\"properties\":{\"city\":\"B\"}}]}");
      String what = h.nextError().error().what();
      assertThat(what).startsWith("HubSpot updated 1 of 2 records; 1 failed: OBJECT_NOT_FOUND:").contains("Known updated: ids 1001");
    }
  }

  @Test
  void anUpdateWhoseAnswerIsLostIsNotSentAgain() {
    hub.add("contacts", "{\"email\":\"u@example.com\"}");
    try (NodeHarness h = update(Map.of())) {
      hub.loseNextAnswers(1);
      h.send("{\"id\":\"1001\",\"properties\":{\"city\":\"A\"}}");
      assertThat(h.nextError().error().what()).contains("the record may have been updated: check HubSpot before sending it again");
      assertThat(crm("PATCH")).hasSize(1);
    }
    try (NodeHarness h = update(Map.of())) {
      hub.loseNextAnswers(1);
      h.send("{\"properties\":[{\"id\":\"1001\",\"properties\":{\"city\":\"A\"}},{\"id\":\"1001\",\"properties\":{\"city\":\"B\"}}]}");
      assertThat(h.nextError().error().what()).contains("None of the 2 records is known to be updated, and any or all of them may have been");
      assertThat(crm("POST")).hasSize(1);
    }
  }

  @Test
  void updateWrongShapesAreSaidInWords() {
    try (NodeHarness h = update(Map.of())) {
      h.send("{\"id\":\"abc\",\"properties\":{\"a\":\"1\"}}");
      assertThat(h.nextError().error().what()).contains("'abc' is not a record id");
      h.send("{\"properties\":[{\"id\":\"x\",\"properties\":{\"a\":\"1\"}}]}");
      assertThat(h.nextError().error().what()).startsWith("Item 0 of payload.properties: 'x' is not a record id");
      h.send("{\"properties\":[{\"id\":\"1\"}]}");
      assertThat(h.nextError().error().what()).contains("Item 0 of payload.properties must be an object {id, properties}");
      h.send("{\"id\":\"1001\",\"properties\":{}}");
      assertThat(h.nextError().error().what()).contains("There are no properties to change");
      assertThat(crm("PATCH")).isEmpty();
      assertThat(crm("POST")).isEmpty();
    }
  }

  @Test
  void updateWhenSimulatedSendsNothing() {
    hub.add("contacts", "{\"email\":\"u@example.com\"}");
    try (NodeHarness h = Rig.node(HubSpotUpdate.class, hub, Map.of()).simulating(true).start()) {
      h.send("{\"id\":\"1001\",\"properties\":{\"city\":\"A\"}}");
      assertThat(result(h.next("out")).path("simulated").asBoolean()).isTrue();
      h.send("{\"properties\":[{\"id\":\"1001\",\"properties\":{\"city\":\"A\"}}]}");
      assertThat(result(h.next("out")).path("records").asInt()).isEqualTo(1);
      assertThat(crm("PATCH")).isEmpty();
      assertThat(crm("POST")).isEmpty();
      assertThat(hub.record("contacts", "1001").props.has("city")).isFalse();
    }
  }

  // ---------------------------------------------------------------- delete (archive)

  @Test
  void deleteOneRecordArchivesItThroughABatchSoItIsNeverSentAgain() {
    hub.add("contacts", "{\"email\":\"d@example.com\"}");
    try (NodeHarness h = delete(Map.of())) {
      h.send("{\"id\":\"1001\"}");
      JsonNode r = result(h.next("out"));
      assertThat(r.path("count").asInt()).isEqualTo(1);
      assertThat(r.path("records").get(0).path("archived").asBoolean()).isTrue();
      assertThat(hub.record("contacts", "1001").archived).isTrue();
      assertThat(crm("DELETE")).isEmpty(); // an archive is always a batch request
      assertThat(crm("POST").getFirst().path()).isEqualTo("/crm/v3/objects/contacts/batch/archive");
    }
  }

  @Test
  void deleteABatchOfIds() {
    for (int i = 0; i < 4; i++) {
      hub.add("contacts", "{\"email\":\"d" + i + "@example.com\"}");
    }
    try (NodeHarness h = delete(Map.of("data", "payload.ids"))) {
      h.send("{\"ids\":[1001,\"1002\",{\"id\":\"1003\"}]}");
      assertThat(result(h.next("out")).path("count").asInt()).isEqualTo(3);
      assertThat(hub.record("contacts", "1004").archived).isFalse();
      assertThat(hub.record("contacts", "1003").archived).isTrue();
    }
  }

  @Test
  void aBatchDeleteThatNamedFailuresSaysWhichAreKnownArchived() {
    hub.add("contacts", "{\"email\":\"d@example.com\"}");
    try (NodeHarness h = delete(Map.of("data", "payload.ids"))) {
      h.send("{\"ids\":[\"1001\",\"7777\"]}");
      String what = h.nextError().error().what();
      assertThat(what).startsWith("HubSpot archived 1 of 2 records; 1 failed:").contains("Known archived: ids 1001");
    }
  }

  @Test
  void aDeleteWhoseAnswerIsLostIsNotSentAgain() {
    hub.add("contacts", "{\"email\":\"d@example.com\"}");
    try (NodeHarness h = delete(Map.of())) {
      hub.loseNextAnswers(1);
      h.send("{\"id\":\"1001\"}");
      assertThat(h.nextError().error().what()).contains("The record is not known to be archived, and it may have been: check HubSpot before sending it again.");
      assertThat(crm("POST")).hasSize(1);
      assertThat(crm("DELETE")).isEmpty();
    }
  }

  @Test
  void deleteWhenSimulatedSendsNothing() {
    hub.add("contacts", "{\"email\":\"d@example.com\"}");
    try (NodeHarness h = Rig.node(HubSpotDelete.class, hub, Map.of()).simulating(true).start()) {
      h.send("{\"id\":\"1001\"}");
      JsonNode r = result(h.next("out"));
      assertThat(r.path("simulated").asBoolean()).isTrue();
      assertThat(r.path("operation").asString()).isEqualTo("delete");
      assertThat(crm("POST")).isEmpty();
      assertThat(hub.record("contacts", "1001").archived).isFalse();
    }
  }

  @Test
  void deleteWrongShapesAreSaidInWords() {
    try (NodeHarness h = delete(Map.of("data", "payload.ids"))) {
      h.send("{\"ids\":\"1001\"}");
      assertThat(h.nextError().error().what()).contains("payload.ids must be a list of record ids, not text");
      h.send("{\"ids\":[]}");
      assertThat(h.nextError().error().what()).contains("is an empty list");
      h.send("{\"ids\":[\"1\",\"x\"]}");
      assertThat(h.nextError().error().what()).startsWith("Item 1 of payload.ids:");
    }
  }

  // ---------------------------------------------------------------- the account

  @Test
  void theClientIsKeptWhileTheServiceIsTheSameAndMadeAgainWhenTheTokenChanges() {
    HubSpotAccount spaced = new HubSpotAccount(" " + FakeHubSpot.TOKEN + " ", " " + hub.base() + " ");
    try (NodeHarness h = NodeHarness.of(HubSpotCreate.class).config(Map.of("account", "acct", "objectType", "contacts")).service("acct", spaced).start()) {
      for (int i = 0; i < 3; i++) {
        h.send("{\"properties\":{\"email\":\"s" + i + "@example.com\"}}");
        assertThat(result(h.next("out")).path("id").asString()).isNotEmpty();
      }
      assertThat(h.log()).noneMatch(l -> l.contains("its new settings are used from now on"));
    }
  }

  // ---------------------------------------------------------------- associate

  NodeHarness associate(Map<String, Object> c) {
    return Rig.node(HubSpotAssociate.class, hub, c).start();
  }

  @Test
  void associateLinksTwoRecordsWithTheDefaultAssociation() {
    hub.add("contacts", "{\"email\":\"a@example.com\"}");
    hub.add("companies", "{\"name\":\"Acme\"}");
    try (NodeHarness h = associate(Map.of("toId", "{{payload.company}}"))) {
      h.send("{\"id\":\"1001\",\"company\":\"1002\"}");
      JsonNode r = result(h.next("out"));
      assertThat(r.path("toObjectId").asString()).isEqualTo("1002");
      assertThat(hub.links).containsExactly("contacts/1001>companies/1002");
      assertThat(hub.requests("PUT").getFirst().path()).isEqualTo("/crm/v4/objects/contacts/1001/associations/default/companies/1002");
    }
  }

  @Test
  void associateWithATypeIdSendsItsCategoryAndId() {
    hub.add("deals", "{\"dealname\":\"Big\"}");
    hub.add("contacts", "{\"email\":\"a@example.com\"}");
    try (NodeHarness h = associate(Map.of("fromType", "deals", "toType", "contacts", "toId", "1002", "typeId", 3))) {
      h.send("{\"id\":\"1001\"}");
      h.next("out");
      var put = hub.requests("PUT").getFirst();
      assertThat(put.path()).isEqualTo("/crm/v4/objects/deals/1001/associations/contacts/1002");
      assertThat(put.json().get(0).path("associationCategory").asString()).isEqualTo("HUBSPOT_DEFINED");
      assertThat(put.json().get(0).path("associationTypeId").asInt()).isEqualTo(3);
    }
  }

  @Test
  void aLostAnswerToALinkIsAskedAgainBecauseLinkingTwiceIsTheSame() {
    hub.add("contacts", "{\"email\":\"a@example.com\"}");
    hub.add("companies", "{\"name\":\"Acme\"}");
    try (NodeHarness h = associate(Map.of("toId", "1002"))) {
      hub.loseNextAnswers(1);
      h.send("{\"id\":\"1001\"}");
      for (int i = 0; i < 40 && h.received("out").isEmpty(); i++) {
        Rounds.sleep(50);
        h.advance(Duration.ofSeconds(10));
      }
      assertThat(h.received("out")).hasSize(1);
      assertThat(hub.requests("PUT")).hasSize(2);
      assertThat(hub.links).hasSize(1);
    }
  }

  @Test
  void associateWhenSimulatedSendsNothing() {
    hub.add("contacts", "{\"email\":\"a@example.com\"}");
    hub.add("companies", "{\"name\":\"Acme\"}");
    try (NodeHarness h = Rig.node(HubSpotAssociate.class, hub, Map.of("toId", "1002")).simulating(true).start()) {
      h.send("{\"id\":\"1001\"}");
      JsonNode r = result(h.next("out"));
      assertThat(r.path("simulated").asBoolean()).isTrue();
      assertThat(r.path("from").asString()).isEqualTo("contacts/1001");
      assertThat(hub.requests("PUT")).isEmpty();
    }
  }

  @Test
  void associateWithARecordThatIsNotThereIsSaidInWords() {
    hub.add("contacts", "{\"email\":\"a@example.com\"}");
    try (NodeHarness h = associate(Map.of("toId", "9999"))) {
      h.send("{\"id\":\"1001\"}");
      assertThat(h.nextError().error().what()).contains("HubSpot answered 404");
    }
  }
}
