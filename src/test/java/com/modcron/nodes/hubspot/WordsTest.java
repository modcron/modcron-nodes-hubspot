// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.hubspot;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** HubSpot's errors in words: 401 (the token), 403 (the scope, named), 404, 409 (the id), 429, the rest. */
class WordsTest {

  @AfterEach
  void clear() {
    Words.DOING.remove();
  }

  static String body(String json) {
    return json;
  }

  @Test
  void aRefusedTokenSaysWhereToGetANewOne() {
    String w = Words.of(401, FakeHubSpot.Reply.error(401, "INVALID_AUTHENTICATION", "Authentication credentials not found.").body());
    assertThat(w).startsWith("HubSpot answered 401 (INVALID_AUTHENTICATION): the private app's access token was not accepted")
        .contains("Private Apps").contains("give it to the HubSpot account service");
  }

  @Test
  void aMissingScopeIsNamedWhenHubSpotNamesIt() {
    String answer =
        "{\"status\":\"error\",\"message\":\"This app hasn't been granted all required scopes to make this call.\",\"category\":\"MISSING_SCOPES\","
            + "\"errors\":[{\"message\":\"One or more of the following scopes are required.\",\"context\":{\"requiredGranularScopes\":[\"crm.objects.contacts.write\"]}}]}";
    String w = Words.of(403, answer);
    assertThat(w).startsWith("HubSpot answered 403 (MISSING_SCOPES): the private app lacks the scope crm.objects.contacts.write, which this needs.")
        .contains("Add it under the app's Scopes in HubSpot");
  }

  @Test
  void aMissingScopeHubSpotDoesNotNameIsNamedFromWhatTheCallWas() {
    String answer = "{\"status\":\"error\",\"message\":\"forbidden\",\"category\":\"MISSING_SCOPES\"}";
    Words.DOING.set(new Words.Doing(List.of("contacts", "companies"), true));
    assertThat(Words.of(403, answer)).contains("the scopes crm.objects.contacts.write and crm.objects.companies.write").contains("HubSpot did not name the scope");
    Words.DOING.set(new Words.Doing(List.of("tickets"), false));
    assertThat(Words.of(403, answer)).contains("the scope tickets");
    Words.DOING.set(new Words.Doing(List.of("custom"), false));
    assertThat(Words.of(403, answer)).contains("the scope crm.objects.custom.read");
    Words.DOING.remove();
    assertThat(Words.of(403, answer)).contains("lacks a scope").doesNotContain("it would need");
  }

  @Test
  void aDuplicateNamesTheExistingId() {
    String w = Words.of(409, FakeHubSpot.Reply.error(409, "CONFLICT", "Contact already exists. Existing ID: 301").body());
    assertThat(w).isEqualTo("HubSpot answered 409 (CONFLICT): a record with the same unique value exists already: its id is 301. Update that record (with its id) instead of creating another, or change the value.");
    assertThat(Words.of(409, "{\"message\":\"Object already exists\",\"category\":\"CONFLICT\"}")).contains("did not say which");
  }

  @Test
  void aDuplicateInABatchIsSaidPerRecord() {
    var e = FakeHubSpot.JSON.readTree("{\"status\":\"error\",\"category\":\"CONFLICT\",\"message\":\"Contact already exists. Existing ID: 9\"}");
    assertThat(Words.ofRecord(e)).contains("its id is 9");
    var other = FakeHubSpot.JSON.readTree("{\"status\":\"error\",\"category\":\"VALIDATION_ERROR\",\"message\":\"Property \\\"x\\\" does not exist\"}");
    assertThat(Words.ofRecord(other)).isEqualTo("VALIDATION_ERROR: Property \"x\" does not exist");
    assertThat(Words.ofRecord(FakeHubSpot.JSON.readTree("{}"))).isEqualTo("no reason given");
  }

  @Test
  void theOtherStatusesAreSaid() {
    assertThat(Words.of(404, "{\"category\":\"OBJECT_NOT_FOUND\",\"message\":\"resource not found\"}")).contains("no record with that id or value");
    assertThat(Words.of(400, "{\"category\":\"VALIDATION_ERROR\",\"message\":\"Property values were not valid\"}")).contains("HubSpot says: Property values were not valid.");
    assertThat(Words.of(413, "")).contains("larger than HubSpot takes");
    assertThat(Words.of(500, "{\"message\":\"oops\"}")).contains("HubSpot is having trouble; this is not a problem with the request.");
    assertThat(Words.of(502, "<html>bad gateway</html>")).contains("HubSpot is having trouble");
    assertThat(Words.of(418, "")).isNull(); // the kit's own words
    assertThat(Words.of(418, "{\"message\":\"teapot\"}")).isEqualTo("HubSpot answered 418: teapot");
  }

  @Test
  void aRateLimitIsSaidByItsPolicyAndWaitedForAsLongAsItNeeds() {
    String secondly = FakeHubSpot.Reply.rateLimit("SECONDLY").body();
    String ten = FakeHubSpot.Reply.rateLimit("TEN_SECONDLY_ROLLING").body();
    String daily = FakeHubSpot.Reply.rateLimit("DAILY").body();
    assertThat(Words.of(429, secondly)).contains("5 searches a second");
    assertThat(Words.of(429, ten)).contains("in 10 seconds");
    assertThat(Words.of(429, daily)).contains("daily limit").contains("midnight");
    assertThat(Words.retryAfter(secondly)).contains(Duration.ofSeconds(1));
    assertThat(Words.retryAfter(ten)).contains(Duration.ofSeconds(10));
    assertThat(Words.retryAfter(daily)).contains(Duration.ofHours(1)); // longer than the kit waits: it fails at once
    assertThat(Words.retryAfter("{}")).isEmpty();
    assertThat(Words.retryAfter("not json")).isEmpty();
  }

  @Test
  void whatIsNotJsonIsNotMistakenForAnAnswer() {
    assertThat(Words.said("<html>").message()).isEmpty();
    assertThat(Words.said((String) null).message()).isEmpty();
    assertThat(Words.said("{\"message\":").message()).isEmpty();
  }
}
