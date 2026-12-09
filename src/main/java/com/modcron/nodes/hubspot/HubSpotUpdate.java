// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.hubspot;

import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Path;
import com.modcron.node.Problem;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * HubSpot Update: change the properties given of one record, or of a batch of up to 100. An update
 * is never sent again once it may have reached HubSpot. When simulated nothing is sent.
 */
@NodeType(
    id = "hubspot-update",
    name = "HubSpot Update",
    category = "hubspot",
    icon = "brand-hubspot",
    simulateSafe = true,
    description =
        "Changes HubSpot records for each Modcron message: only the properties given are changed. One"
            + " record (an object of properties, and the record's id) or a batch of up to 100 (a list of"
            + " {id, properties} objects), found by id or by a unique property such as an e-mail address."
            + " A batch is one request: HubSpot may update some records and refuse others, and the error"
            + " says which records are known to be updated (their ids) and why the others failed. An"
            + " update is never sent again once it may have reached HubSpot: if the answer is lost, the"
            + " error says the records may have been updated, and to check HubSpot before sending them"
            + " again. A 429 (HubSpot did nothing) is waited out and tried again. The result {records,"
            + " count} (for one record, the record) is written to the result path. When simulated"
            + " nothing is sent: the result shows what would be."
            + Help.NOT_TRIED)
public class HubSpotUpdate extends HubSpotNode<HubSpotUpdate.Config> {

  static final String RESULT_PATH = "payload.hubspot";
  static final String DATA_PATH = "payload.properties";

  public record Config(
      @Field(
              label = "Account",
              kind = FieldKind.SERVICE,
              serviceType = "hubspot-account",
              required = true,
              help = Help.ACCOUNT)
          String account,
      @Field(
              label = "Object type",
              kind = FieldKind.SELECT,
              required = true,
              options = {Objects.CONTACTS, Objects.COMPANIES, Objects.DEALS, Objects.TICKETS, Objects.CUSTOM},
              defaultValue = "\"" + Objects.CONTACTS + "\"",
              help = Help.OBJECT_TYPE)
          String objectType,
      @Field(
              label = "Custom object",
              templates = true,
              showWhen = "objectType=" + Objects.CUSTOM,
              help = Help.CUSTOM_OBJECT)
          String customObject,
      @Field(
              label = "Record id",
              templates = true,
              defaultValue = "\"{{payload.id}}\"",
              help =
                  "The record (its id, or when Find by property is set, the value of that property). The"
                      + " default is the id of a record that HubSpot In, Get or Search gave. Not used when"
                      + " Records from holds a list of {id, properties} objects. May use {{path}}.")
          String recordId,
      @Field(
              label = "Find by property",
              help =
                  "Optional. Empty: records are found by their id. Or the name of a property whose values"
                      + " are unique, such as email: the ids given are then values of that property.")
          String findBy,
      @Field(
              label = "Records from",
              kind = FieldKind.PATH,
              help =
                  "Where in the Modcron message the properties are (empty: payload.properties): an"
                      + " object of properties (one record, the one in Record id), or a list (1 to 100) of"
                      + " {id, properties} objects. A property not given is left as it is. An empty value"
                      + " (\"\") clears the property.")
          String data,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"" + RESULT_PATH + "\"",
              help =
                  "Where the result is written: the record for one record, {records, count} for a list. Must"
                      + " be under payload. When simulated, what would be sent.")
          String resultPath) {}

  @Override
  protected String account(Config c) {
    return c.account();
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    Support.checkResultPath(c.resultPath(), problems);
    Support.checkTemplate("recordId", c.recordId(), problems);
    Objects.check("objectType", c.objectType(), c.customObject(), "customObject", problems);
    if (!Support.blank(c.data()) && !Path.isValid(c.data().strip())) {
      problems.add(Problem.error("data", "Not a valid path."));
    }
    return problems;
  }

  /** A record's key: its id, or when found by a property, that property's value. */
  private static String key(JsonNode v, String by) throws NodeError {
    String k = v.isString() || v.isNumber() ? v.asString() : "";
    return by.isEmpty() ? HubSpotApi.recordId(k) : requireValue(k, by);
  }

  private static String requireValue(String k, String by) throws NodeError {
    if (k.isBlank()) {
      throw new NodeError("There is no value of " + by + " to find the record by");
    }
    return k.strip();
  }

  @Override
  protected Message run(Message in, NodeHost<Config> host, HubSpotApi api) throws Exception {
    Config c = host.config();
    String type = Objects.api(c.objectType(), c.customObject(), in);
    String by = c.findBy() == null ? "" : c.findBy().strip();
    String path = Support.blank(c.data()) ? DATA_PATH : c.data().strip();
    JsonNode v = Items.value(in, path);
    if (v.isObject()) {
      return single(in, host, api, type, by, path, v, c);
    }
    if (!v.isArray()) {
      throw new NodeError(path + " must be an object of properties, or a list of {id, properties} objects, not " + Items.kind(v));
    }
    if (v.isEmpty()) {
      throw new NodeError(path + " is an empty list: there is no record to update");
    }
    Items.atMost(v.size(), path, "update");
    ArrayNode inputs = Support.F.arrayNode();
    List<String> ids = new ArrayList<>();
    int i = 0;
    for (JsonNode e : v) {
      if (!e.isObject() || !e.path("properties").isObject()) {
        throw new NodeError("Item " + i + " of " + path + " must be an object {id, properties}, not " + Items.kind(e));
      }
      String k;
      try {
        k = key(e.path("id"), by);
      } catch (NodeError bad) {
        throw new NodeError("Item " + i + " of " + path + ": " + bad.getMessage());
      }
      if (e.path("properties").isEmpty()) {
        throw new NodeError("There are no properties to change in item " + i + " of " + path);
      }
      ObjectNode input = inputs.addObject();
      input.put("id", k);
      if (!by.isEmpty()) {
        input.put("idProperty", by);
      }
      input.set("properties", e.path("properties"));
      ids.add(k);
      i++;
    }
    if (api.simulating()) {
      host.log().info("Simulated: update of " + Support.count(inputs.size(), "record") + " of " + type + " in HubSpot, nothing sent");
      List<JsonNode> shown = new ArrayList<>();
      inputs.forEach(shown::add);
      return Support.write(in, c.resultPath(), Writes.simulated("update", type, shown, 1));
    }
    ArrayNode records = Writes.batch(api, Writes.Kind.UPDATE, type, inputs, ids);
    return Support.write(in, c.resultPath(), Writes.result(records));
  }

  private Message single(
      Message in, NodeHost<Config> host, HubSpotApi api, String type, String by, String path, JsonNode props, Config c)
      throws Exception {
    String text = Support.required(c.recordId(), in, by.isEmpty() ? "record id" : "value of " + by);
    String k = key(Support.F.stringNode(text), by);
    if (props.isEmpty()) {
      throw new NodeError("There are no properties to change in " + path);
    }
    if (api.simulating()) {
      ObjectNode one = Support.F.objectNode();
      one.put("id", k);
      if (!by.isEmpty()) {
        one.put("idProperty", by);
      }
      one.set("properties", props);
      host.log().info("Simulated: update of one record of " + type + " in HubSpot, nothing sent");
      return Support.write(in, c.resultPath(), Writes.simulated("update", type, List.of(one), 1));
    }
    ObjectNode body = Support.F.objectNode();
    body.set("properties", props);
    try {
      return Support.write(in, c.resultPath(), api.update(type, k, by, body));
    } catch (NodeError e) {
      throw Writes.single(e, Writes.Kind.UPDATE);
    }
  }
}
