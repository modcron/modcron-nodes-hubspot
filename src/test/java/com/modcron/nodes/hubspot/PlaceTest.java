// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.hubspot;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The saved place: its window, its size, its form on disk. */
class PlaceTest {
  static Instant t(String s) {
    return Instant.parse("2026-12-08T10:00:" + s + "Z");
  }

  static Map.Entry<String, Instant> sent(String id, String time) {
    return Map.entry(id, t(time));
  }

  @Test
  void aChangeIsSentOnceAtItsTimeAndAgainWhenItChangesAgain() {
    Place p = Place.empty("s");
    assertThat(p.emits("1", t("01.000"))).isTrue();
    p = p.after(List.of(sent("1", "01.000")));
    assertThat(p.emits("1", t("01.000"))).isFalse();
    assertThat(p.emits("2", t("01.000"))).isTrue(); // another record at the same time
    assertThat(p.emits("1", t("01.001"))).isTrue(); // the same record, changed again
  }

  @Test
  void theWindowReachesBackThirtySecondsAndNeverMovesBack() {
    Place p = Place.empty("s").after(List.of(sent("1", "10.000"), sent("2", "50.000")));
    assertThat(p.from()).isEqualTo(t("20.000"));
    assertThat(p.seen()).containsOnlyKeys("2"); // 1 is older than the window
    assertThat(p.emits("3", t("21.000"))).isTrue(); // late, but inside the window
    assertThat(p.emits("3", t("19.999"))).isFalse(); // before it: never
    Place q = p.after(List.of(sent("4", "40.000"))); // older than the newest: the window stays
    assertThat(q.from()).isEqualTo(t("20.000"));
    assertThat(q.seen()).containsOnlyKeys("2", "4");
  }

  @Test
  void aBurstKeepsThePlaceSmallWithoutRepeatingAnything() {
    List<Map.Entry<String, Instant>> burst = new ArrayList<>();
    for (int i = 0; i < 5000; i++) {
      burst.add(Map.entry(Integer.toString(i), Instant.parse("2026-12-08T10:00:00Z").plusMillis(i)));
    }
    Place p = Place.empty("s").after(burst);
    assertThat(p.seen().size()).isLessThanOrEqualTo(Place.MOST_SEEN);
    // everything sent is still known as sent, or lies before the window: nothing is sent twice
    for (var e : burst) {
      assertThat(p.emits(e.getKey(), e.getValue())).as(e.getKey()).isFalse();
    }
    assertThat(p.emits("new", Instant.parse("2026-12-08T10:00:05Z"))).isTrue();
  }

  @Test
  void aMassOfChangesInOneMillisecondIsKeptWhole() {
    List<Map.Entry<String, Instant>> burst = new ArrayList<>();
    for (int i = 0; i < 1500; i++) {
      burst.add(Map.entry(Integer.toString(i), t("05.000")));
    }
    Place p = Place.empty("s").after(burst);
    assertThat(p.seen()).hasSize(1500); // a cut here would make records of that very millisecond unreachable
    assertThat(p.emits("other", t("05.000"))).isTrue();
  }

  @Test
  void itIsSavedAndReadBackAsItWas() {
    Place p = Place.empty("contacts/lastmodifieddate").after(List.of(sent("11", "10.250"), sent("12", "10.500")));
    var json = p.toJson();
    assertThat(json.toString())
        .isEqualTo("{\"scope\":\"contacts/lastmodifieddate\",\"from\":\"2026-12-08T09:59:40.500Z\","
            + "\"seen\":[[\"11\",\"2026-12-08T10:00:10.250Z\"],[\"12\",\"2026-12-08T10:00:10.500Z\"]]}");
    assertThat(Place.read(json)).isEqualTo(p);
    assertThat(Place.read(Place.empty("s").toJson()).from()).isNull();
  }

  @Test
  void aTimeIsReadAsHubSpotWritesItAnISOTextOrMilliseconds() {
    assertThat(Place.parse(Support.F.stringNode("2026-12-08T10:00:00.123Z"))).isEqualTo(Instant.parse("2026-12-08T10:00:00.123Z"));
    assertThat(Place.parse(Support.F.stringNode("1796637600123"))).isEqualTo(Instant.parse("2026-12-07T10:00:00.123Z"));
    assertThat(Place.parse(Support.F.numberNode(1796637600123L))).isNotNull();
    assertThat(Place.parse(Support.F.stringNode("last Tuesday"))).isNull();
    assertThat(Place.parse(Support.F.nullNode())).isNull();
    assertThat(Place.parse(null)).isNull();
  }

  @Test
  void whatIsNotAPlaceIsNotRead() {
    assertThat(Place.read(null)).isNull();
    assertThat(Place.read(Support.F.numberNode(5))).isNull();
    assertThat(Place.read(FakeHubSpot.JSON.readTree("{\"scope\":\"s\",\"from\":\"not a time\",\"seen\":[]}"))).isNull();
    assertThat(Place.read(FakeHubSpot.JSON.readTree("{\"scope\":\"s\",\"from\":null,\"seen\":[[\"r\",\"nope\"]]}"))).isNull();
  }
}
