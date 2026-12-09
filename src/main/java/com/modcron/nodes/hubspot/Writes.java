// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.hubspot;

import com.modcron.kit.CallFailed;
import com.modcron.node.NodeError;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * What the write nodes share: a batch is one request of up to 100 records, and what is known of it
 * afterwards is said in words. A write is never sent again once it may have been received, so an
 * answer that is lost leaves every record of the request "may have been carried out"; an answer
 * that names failures leaves the others known done, and their ids are said.
 */
final class Writes {
  private Writes() {}

  /** Which write: its verb and past tense in words. */
  enum Kind {
    CREATE("create", "created"),
    UPDATE("update", "updated"),
    ARCHIVE("archive", "archived");

    final String verb;
    final String past;

    Kind(String verb, String past) {
      this.verb = verb;
      this.past = past;
    }
  }

  /** The words, ended with a full stop, so that a sentence of ours can follow. */
  static String sentence(String words) {
    String w = words.stripTrailing();
    return w.endsWith(".") || w.endsWith("!") || w.endsWith("?") ? w : w + ".";
  }

  /** The most ids said in one sentence. */
  private static final int MOST_IDS = 20;

  /** Whether a failed call may have been carried out: sent, and no clear answer was read. */
  static boolean lost(NodeError e) {
    return e instanceof CallFailed f
        && (f.mayHaveBeenCarriedOut()
            || f.kind() == CallFailed.Kind.TOO_LARGE
            || f.kind() == CallFailed.Kind.NOT_JSON);
  }

  /** The error of a single record's write: its own words, with the "may have been carried out" if so. */
  static NodeError single(NodeError e, Kind kind) {
    if (!lost(e)) {
      return e;
    }
    return new NodeError(
        sentence(e.getMessage())
            + " The request was sent, so the record may have been "
            + kind.past
            + ": check HubSpot before sending it again.",
        e);
  }

  /**
   * Sends one batch and says what is known of it.
   *
   * @param inputs the request's inputs ({properties}, {id, properties} or {id})
   * @param ids the record id of each input where it is known beforehand (update, archive), else ""
   * @return the records HubSpot gave back, or for an archive {id, archived} of each
   * @throws NodeError in words if HubSpot did not do it all, or its answer cannot be read
   */
  static ArrayNode batch(HubSpotApi api, Kind kind, String type, ArrayNode inputs, List<String> ids)
      throws NodeError {
    int n = inputs.size();
    HubSpotApi.Batch answer;
    try {
      answer =
          switch (kind) {
            case CREATE -> api.batchCreate(type, inputs);
            case UPDATE -> api.batchUpdate(type, inputs);
            case ARCHIVE -> api.batchArchive(type, inputs);
          };
    } catch (NodeError e) {
      throw failed(e, kind, n);
    }
    JsonNode results = answer.results();
    JsonNode errors = answer.errors();
    int failures = errors.isArray() ? errors.size() : 0;
    ArrayNode records = Support.F.arrayNode();
    if (kind == Kind.ARCHIVE) {
      if (failures == 0) {
        for (String id : ids) {
          records.addObject().put("id", id).put("archived", true);
        }
        return records;
      }
      Set<String> failedIds = failedIds(errors);
      if (!failedIds.isEmpty()) {
        for (String id : ids) {
          if (!failedIds.contains(id)) {
            records.addObject().put("id", id).put("archived", true);
          }
        }
      }
      throw partial(kind, n, records, errors, !failedIds.isEmpty());
    }
    if (results.isArray()) {
      results.forEach(records::add);
    }
    if (failures == 0 && records.size() == n) {
      return records;
    }
    if (failures == 0) {
      throw new NodeError(
          "HubSpot's answer does not account for every record: "
              + n
              + " were sent and it gave "
              + (results.isArray() ? records.size() + " back" : "no list of records")
              + " and no failures. "
              + known(kind, records)
              + " Check HubSpot before sending these again.");
    }
    throw partial(kind, n, records, errors, true);
  }

  /** The failure of a whole request. */
  private static NodeError failed(NodeError e, Kind kind, int n) {
    if (lost(e)) {
      return new NodeError(
          sentence(e.getMessage())
              + (n == 1 ? " The record is not known to be " : " None of the " + n + " records is known to be ")
              + kind.past
              + (n == 1 ? ", and it may have been" : ", and any or all of them may have been")
              + ": check HubSpot before sending "
              + (n == 1 ? "it" : "them")
              + " again.",
          e);
    }
    if (e instanceof CallFailed f && f.kind() != CallFailed.Kind.STOPPED) {
      return new NodeError(
          sentence(e.getMessage())
              + (n == 1 ? " The record was not " : " None of the " + n + " records was ")
              + kind.past
              + ".",
          e);
    }
    return e; // nothing was sent: its own words say so
  }

  /** What is known when HubSpot did some and named failures. */
  private static NodeError partial(Kind kind, int n, ArrayNode done, JsonNode errors, boolean idsKnown) {
    StringBuilder w = new StringBuilder();
    w.append("HubSpot ").append(kind.past).append(' ').append(done.size()).append(" of ").append(n).append(n == 1 ? " record" : " records").append("; ");
    int failures = errors.size();
    w.append(failures).append(failures == 1 ? " failed: " : " failed: ");
    List<String> reasons = new ArrayList<>();
    for (JsonNode e : errors) {
      String r = Words.ofRecord(e);
      if (!reasons.contains(r)) {
        reasons.add(r);
      }
    }
    w.append(String.join("; ", reasons.stream().limit(5).toList()));
    if (reasons.size() > 5) {
      w.append("; and ").append(reasons.size() - 5).append(" other reasons");
    }
    w.append(". ");
    if (idsKnown) {
      w.append(known(kind, done));
    } else {
      w.append("HubSpot did not say which records failed, so none can be called ").append(kind.past).append(": check HubSpot before sending them again.");
    }
    return new NodeError(w.toString());
  }

  /** "Known done: ids 1, 2, 3." or "No record is known to be created." */
  static String known(Kind kind, ArrayNode done) {
    if (done.isEmpty()) {
      return "No record is known to be " + kind.past + ".";
    }
    List<String> ids = new ArrayList<>();
    for (JsonNode r : done) {
      ids.add(r.path("id").asString("?"));
    }
    return "Known "
        + kind.past
        + ": ids "
        + String.join(", ", ids.stream().limit(MOST_IDS).toList())
        + (ids.size() > MOST_IDS ? " and " + (ids.size() - MOST_IDS) + " more" : "")
        + ". The others are not known to be "
        + kind.past
        + " (check HubSpot before sending them again).";
  }

  /** The record ids a batch's errors name ({@code context.ids}). */
  private static Set<String> failedIds(JsonNode errors) {
    Set<String> ids = new LinkedHashSet<>();
    if (errors.isArray()) {
      for (JsonNode e : errors) {
        for (JsonNode id : e.path("context").path("ids")) {
          ids.add(id.asString());
        }
      }
    }
    return ids;
  }

  /** The result of a batch write: {records, count}. */
  static ObjectNode result(ArrayNode records) {
    ObjectNode r = Support.F.objectNode();
    r.set("records", records);
    r.put("count", records.size());
    return r;
  }

  /** The most records a simulated result shows. */
  static final int SHOWN = 10;

  /** What a simulated write says: what it would send, and nothing sent. */
  static ObjectNode simulated(String operation, String type, List<JsonNode> items, int requests) {
    ObjectNode p = Support.F.objectNode();
    p.put("simulated", true);
    p.put("operation", operation);
    p.put("objectType", type);
    p.put("records", items.size());
    p.put("requests", requests);
    ArrayNode shown = p.putArray("first");
    items.stream().limit(SHOWN).forEach(shown::add);
    return p;
  }
}
