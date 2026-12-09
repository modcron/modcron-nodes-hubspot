// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.hubspot;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * HubSpot's error answers in words. HubSpot answers {"status": "error", "message": "...",
 * "category": "...", "correlationId": "..."}, and for a missing scope names the scopes in {@code
 * errors[].context.requiredGranularScopes}. Each case is said in a sentence that says what to do:
 * 401 (the token), 403 (the scope, named), 404, 409 (a duplicate, with the id of the record that is
 * there already), 429 and the rest.
 */
final class Words {
  private Words() {}

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private static final Pattern EXISTING_ID = Pattern.compile("Existing ID:\\s*([0-9]+)");

  /** What a call is about, so that a refusal can name the scope a token would need. */
  record Doing(List<String> kinds, boolean writes) {
    /** The scope HubSpot documents for this kind of object and this kind of call. */
    static String scope(String kind, boolean writes) {
      return switch (kind) {
        case "tickets" -> "tickets";
        case "custom" -> "crm.objects.custom." + (writes ? "write" : "read");
        default -> "crm.objects." + kind + "." + (writes ? "write" : "read");
      };
    }

    List<String> scopes() {
      List<String> s = new ArrayList<>();
      for (String k : kinds) {
        String one = scope(k, writes);
        if (!s.contains(one)) {
          s.add(one);
        }
      }
      return s;
    }
  }

  /** The call this thread is making (set around each call, read by the words for its refusal). */
  static final ThreadLocal<Doing> DOING = new ThreadLocal<>();

  /** What HubSpot's error answer says. */
  record Said(String message, String category, String policy, List<String> scopes) {
    static final Said NOTHING = new Said("", "", "", List.of());
  }

  static Said said(String answer) {
    if (answer == null || !answer.strip().startsWith("{")) {
      return Said.NOTHING;
    }
    try {
      return said(JSON.readTree(answer));
    } catch (RuntimeException notJson) {
      return Said.NOTHING;
    }
  }

  /** The words of one error object: an answer's, or one of a batch's {@code errors}. */
  static Said said(JsonNode e) {
    List<String> scopes = new ArrayList<>();
    for (JsonNode one : e.path("errors")) {
      for (String key : List.of("requiredGranularScopes", "requiredScopes")) {
        for (JsonNode s : one.path("context").path(key)) {
          if (s.isString() && !scopes.contains(s.asString())) {
            scopes.add(s.asString());
          }
        }
      }
    }
    return new Said(
        e.path("message").asString("").strip(),
        e.path("category").asString(""),
        e.path("policyName").asString(""),
        scopes);
  }

  /** The id HubSpot names as the record that is there already ("Existing ID: 123"), if it does. */
  static Optional<String> existingId(String message) {
    Matcher m = EXISTING_ID.matcher(message == null ? "" : message);
    return m.find() ? Optional.of(m.group(1)) : Optional.empty();
  }

  /**
   * The words for the kit's {@code errorWords}: "HubSpot answered 403 (MISSING_SCOPES): the private
   * app lacks the scope crm.objects.contacts.read ...", never null for a status HubSpot gives.
   */
  static String of(int status, String answer) {
    Said s = said(answer);
    String head = "HubSpot answered " + status + (s.category().isEmpty() ? "" : " (" + s.category() + ")");
    String what = what(status, s);
    String says =
        s.message().isEmpty() || status == 409 && existingId(s.message()).isPresent()
            ? ""
            : " HubSpot says: " + Support.cut(s.message(), 400) + (s.message().endsWith(".") ? "" : ".");
    if (what == null) {
      return s.message().isEmpty() ? null : head + ": " + Support.cut(s.message(), 400);
    }
    return head + ": " + what + says;
  }

  private static String what(int status, Said s) {
    return switch (status) {
      case 401 ->
          "the private app's access token was not accepted: it may be wrong, rotated or deleted, or"
              + " its app switched off. Copy the token from the app in HubSpot (Settings, Integrations,"
              + " Private Apps) and give it to the HubSpot account service.";
      case 403 -> forbidden(s);
      case 404 ->
          "there is nothing at that address: the object type (or custom object) may not exist in this"
              + " account, or there is no record with that id or value.";
      case 409 -> conflict(s.message());
      case 413 -> "the request is larger than HubSpot takes (about 1 MB): send fewer records.";
      case 429 -> tooMany(s);
      default -> {
        if (status >= 500) {
          yield "HubSpot is having trouble; this is not a problem with the request.";
        }
        yield switch (s.category()) {
          case "VALIDATION_ERROR" ->
              "HubSpot refused a value or a name in the request (a property that does not exist,"
                  + " a value that does not suit its property, a missing required property).";
          case "PROPERTY_DOESNT_EXIST" -> "a property named in the request does not exist on this object type.";
          case "OBJECT_NOT_FOUND" -> "there is no record with that id or value.";
          case "INVALID_AUTHENTICATION" -> "the private app's access token was not accepted.";
          default -> null;
        };
      }
    };
  }

  private static String forbidden(Said s) {
    if (!s.scopes().isEmpty()) {
      return "the private app lacks the scope "
          + String.join(" or ", s.scopes())
          + ", which this needs. Add it under the app's Scopes in HubSpot, then try again.";
    }
    Doing d = DOING.get();
    String guess =
        d == null
            ? ""
            : " For this it would need "
                + (d.scopes().size() == 1 ? "the scope " : "the scopes ")
                + String.join(" and ", d.scopes())
                + " (HubSpot did not name the scope: this is what HubSpot's documentation gives).";
    return "the private app may not do this: it lacks a scope, or the account has not given it access."
        + guess
        + " Add the scope under the app's Scopes in HubSpot, then try again.";
  }

  private static String conflict(String message) {
    Optional<String> id = existingId(message);
    if (id.isPresent()) {
      return "a record with the same unique value exists already: its id is "
          + id.get()
          + ". Update that record (with its id) instead of creating another, or change the value.";
    }
    return "a record with the same unique value exists already (HubSpot did not say which). Find it"
        + " with a search or a get by that value, and update it instead.";
  }

  private static String tooMany(Said s) {
    return switch (s.policy()) {
      case "DAILY" ->
          "the account's daily limit of calls is used up; it starts again at midnight in the account's"
              + " time zone. Fewer calls, or a higher HubSpot tier, are the way out.";
      case "TEN_SECONDLY_ROLLING" ->
          "more calls were made in 10 seconds than the account's tier allows; wait a few seconds.";
      case "SECONDLY" -> "more than 5 searches a second were made to the account; wait a moment.";
      default -> "HubSpot asks us to slow down.";
    };
  }

  /** One failure out of a batch's {@code errors}, in words: "a record with the same unique value ...". */
  static String ofRecord(JsonNode e) {
    Said s = said(e);
    if ("CONFLICT".equals(s.category()) || existingId(s.message()).isPresent()) {
      return conflict(s.message());
    }
    String m = s.message().isEmpty() ? "no reason given" : Support.cut(s.message(), 300);
    return s.category().isEmpty() ? m : s.category() + ": " + m;
  }

  /**
   * The wait HubSpot's 429 asks for when it sends no Retry-After: its rolling 10 seconds is waited
   * out, a second for the per-second limit, and the daily limit is not waited for here (an hour is
   * longer than any wait the kit takes, so the failure comes at once with the words above).
   */
  static Optional<Duration> retryAfter(String answer) {
    return switch (said(answer).policy()) {
      case "DAILY" -> Optional.of(Duration.ofHours(1));
      case "TEN_SECONDLY_ROLLING" -> Optional.of(Duration.ofSeconds(10));
      case "SECONDLY" -> Optional.of(Duration.ofSeconds(1));
      default -> Optional.empty();
    };
  }
}
