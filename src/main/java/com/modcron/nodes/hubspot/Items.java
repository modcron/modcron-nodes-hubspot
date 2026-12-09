// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.hubspot;

import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.Path;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;

/** Reading what a write node works on out of the Modcron message, checked and in words. */
final class Items {
  private Items() {}

  /** What was found at the path: an object (one record) or a list of objects. */
  record Found(boolean single, List<JsonNode> items) {}

  static JsonNode value(Message in, String path) throws NodeError {
    JsonNode v;
    try {
      v = Path.parse(path).read(in);
    } catch (IllegalArgumentException e) {
      throw new NodeError("Bad path '" + path + "': " + e.getMessage(), e);
    }
    if (v == null || v.isMissingNode() || v.isNull()) {
      throw new NodeError("There is nothing at " + path + " in the Modcron message");
    }
    return v;
  }

  static String kind(JsonNode v) {
    return v.isString()
        ? "text"
        : v.isNumber()
            ? "a number"
            : v.isBoolean() ? "true or false" : v.isArray() ? "a list" : v.isObject() ? "an object" : "nothing";
  }

  /** At most this many records: HubSpot's batch limit, said in words before anything is sent. */
  static void atMost(int n, String path, String what) throws NodeError {
    if (n > HubSpotApi.BATCH) {
      throw new NodeError(
          path
              + " holds "
              + n
              + " records: HubSpot takes at most "
              + HubSpotApi.BATCH
              + " in one request. Nothing was sent: "
              + what
              + " them in groups of "
              + HubSpotApi.BATCH
              + " or fewer");
    }
  }

  /** An object of properties, or a list of them (create). */
  static Found objects(Message in, String path, String what) throws NodeError {
    JsonNode v = value(in, path);
    if (!v.isArray() && !v.isObject()) {
      throw new NodeError(path + " must be an object of properties or a list of them, not " + kind(v));
    }
    if (!v.isArray()) {
      return new Found(true, List.of(v));
    }
    List<JsonNode> all = new ArrayList<>();
    int i = 0;
    for (JsonNode e : v) {
      if (!e.isObject()) {
        throw new NodeError("Item " + i + " of " + path + " must be an object of properties, not " + kind(e));
      }
      all.add(e);
      i++;
    }
    if (all.isEmpty()) {
      throw new NodeError(path + " is an empty list: there is no record to " + what);
    }
    atMost(all.size(), path, what);
    return new Found(false, all);
  }
}
