// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.hubspot;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.engine.Engine;
import com.modcron.engine.NodeTypeInfo;
import com.modcron.node.Configs;
import com.modcron.node.Problem;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** What the configuration window and bots see of this plugin's types, and their draft checks. */
class CatalogueTest {

  /** A bare "message": not "Modcron message", and not part of a name. */
  static final Pattern BARE_MESSAGE =
      Pattern.compile("(?i)(?<!modcron )(?<![-._])\\bmessages?\\b(?![-._:]|Id)");

  static final List<String> IDS =
      List.of("hubspot-in", "hubspot-get", "hubspot-search", "hubspot-create", "hubspot-update", "hubspot-delete", "hubspot-associate");

  static List<NodeTypeInfo> load() {
    Engine engine =
        Engine.builder()
            .classPathNodeTypes(false)
            .nodeTypes(HubSpotIn.class, HubSpotGet.class, HubSpotSearch.class, HubSpotCreate.class, HubSpotUpdate.class, HubSpotDelete.class, HubSpotAssociate.class, HubSpotAccount.class)
            .build();
    engine.start();
    try {
      return engine.monitor().nodeTypes();
    } finally {
      engine.shutdown(java.time.Duration.ZERO);
    }
  }

  @Test
  void everyTypeIsDescribedAndEveryFieldHasHelp() {
    List<NodeTypeInfo> types = load();
    assertThat(types).extracting(NodeTypeInfo::id).containsExactlyInAnyOrderElementsOf(IDS);
    for (NodeTypeInfo t : types) {
      assertThat(t.category()).as(t.id()).isEqualTo("hubspot");
      assertThat(t.icon()).as(t.id()).isEqualTo("brand-hubspot");
      assertThat(t.description()).as(t.id()).contains("Not yet tried against the real HubSpot");
      var account = t.fields().stream().filter(f -> f.name().equals("account")).findFirst().orElseThrow();
      assertThat(account.kind()).isEqualTo("service");
      assertThat(account.serviceType()).isEqualTo("hubspot-account");
      assertThat(account.required()).isTrue();
      for (var f : t.fields()) {
        assertThat(f.label()).as(t.id() + "." + f.name()).isNotBlank();
        assertThat(f.help()).as(t.id() + "." + f.name()).isNotBlank();
        if (f.templates()) {
          assertThat(f.help()).as(t.id() + "." + f.name() + " says {{path}}").contains("{{path}}");
        }
      }
    }
  }

  @Test
  void theWritesSimulateAndTheReadsRun() {
    for (NodeTypeInfo t : load()) {
      if (!t.id().equals("hubspot-in")) {
        assertThat(t.simulateSafe()).as(t.id()).isTrue();
      }
    }
  }

  @Test
  void hubSpotInTakesOutsideInputAndIsATrigger() {
    NodeTypeInfo in = load().stream().filter(t -> t.id().equals("hubspot-in")).findFirst().get();
    assertThat(in.kind()).isEqualTo("trigger");
    assertThat(in.triggerable()).isTrue();
    var send = in.fields().stream().filter(f -> f.name().equals("send")).findFirst().get();
    assertThat(send.options()).containsExactly("new and changed", "new", "changed");
  }

  @Test
  void everyTypeNamesItsObjectTypesTheSameWay() {
    for (NodeTypeInfo t : load()) {
      for (var f : t.fields()) {
        if (f.name().equals("objectType") || f.name().equals("fromType") || f.name().equals("toType")) {
          assertThat(f.options()).as(t.id() + "." + f.name()).containsExactly("contacts", "companies", "deals", "tickets", "custom object");
        }
      }
    }
  }

  @Test
  void theServiceHoldsTheTokenAsASecret() {
    Engine engine = Engine.builder().classPathNodeTypes(false).nodeTypes(HubSpotAccount.class).build();
    engine.start();
    try {
      var s = engine.monitor().serviceTypes().stream().filter(x -> x.id().equals("hubspot-account")).findFirst().orElseThrow();
      assertThat(s.fields()).extracting("name").containsExactly("token", "apiServer");
      assertThat(s.fields().get(0).kind()).isEqualTo("secret");
      assertThat(s.fields().get(0).required()).isTrue();
      assertThat(s.fields().get(1).defaultValue().asString()).isEqualTo(HubSpotAccount.HUBSPOT);
      assertThat(s.description()).contains("OAuth is not offered yet");
    } finally {
      engine.shutdown(java.time.Duration.ZERO);
    }
    assertThat(new HubSpotAccount(FakeHubSpot.TOKEN, null).toString())
        .doesNotContain(FakeHubSpot.KEY)
        .contains("https://api.hubapi.com");
  }

  @Test
  void textsSayWhichMessageTheyMean() {
    for (NodeTypeInfo t : load()) {
      check(t.id(), t.description());
      for (var f : t.fields()) {
        check(t.id() + "." + f.name(), f.label() + " / " + f.help());
        if (f.fields() != null) {
          for (var g : f.fields()) {
            check(t.id() + "." + f.name() + "." + g.name(), g.label() + " / " + g.help());
          }
        }
      }
    }
  }

  @Test
  void textsKeepToTheGlossary() {
    // Delete is HubSpot's archive; a record is a record, not an object, row or entity
    for (NodeTypeInfo t : load()) {
      assertThat(t.description()).as(t.id()).doesNotContainIgnoringCase("test run").doesNotContainIgnoringCase("preview");
    }
  }

  private static void check(String where, String text) {
    var m = BARE_MESSAGE.matcher(text);
    if (m.find()) {
      int at = m.start();
      throw new AssertionError(
          where + ": a bare 'message' (say Modcron message) in ..."
              + text.substring(Math.max(0, at - 40), Math.min(text.length(), at + 30)) + "...");
    }
  }

  // ---------------------------------------------------------------- draft checks

  @Test
  void theDraftCheckRefusesWhatCannotWork() {
    assertThat(search(Map.of("account", "a"))).isEmpty();
    assertThat(search(Map.of("account", "a", "maxRecords", 0))).extracting(Problem::field).contains("maxRecords");
    assertThat(search(Map.of("account", "a", "maxRecords", 10001))).extracting(Problem::field).contains("maxRecords");
    assertThat(search(Map.of("account", "a", "resultPath", "flow.x"))).extracting(Problem::field).contains("resultPath");
    assertThat(search(Map.of("account", "a", "text", "{{bad"))).extracting(Problem::field).contains("text");
    assertThat(search(Map.of("account", "a", "filters", List.of(Map.of("property", ""))))).extracting(Problem::field).contains("filters");
    assertThat(search(Map.of("account", "a", "filters", List.of(Map.of("property", "x", "operator", "LIKE"))))).extracting(Problem::field).contains("filters");
    assertThat(search(Map.of("account", "a", "objectType", "custom object"))).extracting(Problem::field).contains("customObject");
    assertThat(search(Map.of("account", "a", "objectType", "custom object", "customObject", "../x"))).extracting(Problem::field).contains("customObject");
    assertThat(search(Map.of("account", "a", "objectType", "custom object", "customObject", "pets"))).isEmpty();
    assertThat(search(Map.of("account", "a", "objectType", "leads"))).extracting(Problem::field).contains("objectType");
  }

  static List<Problem> search(Map<String, ?> config) {
    return new HubSpotSearch().validate(Configs.build(HubSpotSearch.Config.class, config), null);
  }

  @Test
  void theWritesCheckTheirPathsAndIds() {
    assertThat(new HubSpotCreate().validate(Configs.build(HubSpotCreate.Config.class, Map.of("account", "a", "data", "not a path!")), null)).extracting(Problem::field).contains("data");
    assertThat(new HubSpotUpdate().validate(Configs.build(HubSpotUpdate.Config.class, Map.of("account", "a", "recordId", "{{bad")), null)).extracting(Problem::field).contains("recordId");
    assertThat(new HubSpotDelete().validate(Configs.build(HubSpotDelete.Config.class, Map.of("account", "a", "resultPath", "flow.x")), null)).extracting(Problem::field).contains("resultPath");
    assertThat(new HubSpotGet().validate(Configs.build(HubSpotGet.Config.class, Map.of("account", "a", "recordId", "{{bad")), null)).extracting(Problem::field).contains("recordId");
    assertThat(new HubSpotAssociate().validate(Configs.build(HubSpotAssociate.Config.class, Map.of("account", "a", "typeId", 0, "category", "MINE")), null)).extracting(Problem::field).contains("typeId", "category");
  }

  @Test
  void sizesAreSaidInMbAndKbNeverMibOrKib() {
    for (NodeTypeInfo t : load()) {
      org.assertj.core.api.Assertions.assertThat(String.valueOf(t.description()))
          .as(t.id())
          .doesNotContainPattern("[KMG]iB");
      unitsOf(t.id(), t.fields());
    }
  }

  private static void unitsOf(String where, java.util.List<com.modcron.engine.FieldInfo> fields) {
    if (fields == null) {
      return;
    }
    for (var f : fields) {
      org.assertj.core.api.Assertions.assertThat(f.label() + " / " + f.help())
          .as(where + "." + f.name())
          .doesNotContainPattern("[KMG]iB");
      unitsOf(where + "." + f.name(), f.fields());
    }
  }
}
