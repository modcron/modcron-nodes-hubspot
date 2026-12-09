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

/**
 * HubSpot Delete: archive one record, or a batch of up to 100. HubSpot's delete is an archive: the
 * record leaves the CRM but can be restored for a while. It is never sent again once it may have
 * reached HubSpot. When simulated nothing is sent.
 */
@NodeType(
    id = "hubspot-delete",
    name = "HubSpot Delete",
    category = "hubspot",
    icon = "brand-hubspot",
    simulateSafe = true,
    description =
        "Deletes HubSpot records for each Modcron message: one (by its id) or a batch of up to 100 (a"
            + " list of ids). HubSpot's delete is an archive: the record leaves the CRM's lists and"
            + " searches, and HubSpot can restore it for a while. A batch is one request: if HubSpot"
            + " names records it could not archive, the error says which are known to be archived (their"
            + " ids). A delete is never sent again once it may have reached HubSpot: if the answer is"
            + " lost, the error says the records may have been archived, and to check HubSpot before"
            + " sending them again. A 429 (HubSpot did nothing) is waited out and tried again. The result"
            + " {records, count} (each {id, archived}) is written to the result path. When simulated"
            + " nothing is sent: the result shows what would be."
            + Help.NOT_TRIED)
public class HubSpotDelete extends HubSpotNode<HubSpotDelete.Config> {

  static final String RESULT_PATH = "payload.hubspot";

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
                  "The record to delete (its id). The default is the id of a record that HubSpot In, Get or"
                      + " Search gave. Not used when Records from is set. May use {{path}}.")
          String recordId,
      @Field(
              label = "Records from",
              kind = FieldKind.PATH,
              help =
                  "Optional. Where in the Modcron message a list (1 to 100) of record ids is, or of objects"
                      + " with an id. Empty: the one record in Record id.")
          String data,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"" + RESULT_PATH + "\"",
              help =
                  "Where the result is written: {records, count}, each record {id, archived}. Must be under"
                      + " payload. When simulated, what would be sent.")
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

  @Override
  protected Message run(Message in, NodeHost<Config> host, HubSpotApi api) throws Exception {
    Config c = host.config();
    String type = Objects.api(c.objectType(), c.customObject(), in);
    List<String> ids = new ArrayList<>();
    if (Support.blank(c.data())) {
      ids.add(HubSpotApi.recordId(Support.required(c.recordId(), in, "record id")));
    } else {
      String path = c.data().strip();
      JsonNode v = Items.value(in, path);
      if (!v.isArray()) {
        throw new NodeError(path + " must be a list of record ids, not " + Items.kind(v));
      }
      int i = 0;
      for (JsonNode e : v) {
        String id = e.isString() || e.isNumber() ? e.asString() : e.path("id").asString("");
        try {
          ids.add(HubSpotApi.recordId(id));
        } catch (NodeError bad) {
          throw new NodeError("Item " + i + " of " + path + ": " + bad.getMessage());
        }
        i++;
      }
      if (ids.isEmpty()) {
        throw new NodeError(path + " is an empty list: there is no record to delete");
      }
      Items.atMost(ids.size(), path, "delete");
    }
    ArrayNode inputs = Support.F.arrayNode();
    ids.forEach(id -> inputs.addObject().put("id", id));
    if (api.simulating()) {
      host.log().info("Simulated: archive of " + Support.count(ids.size(), "record") + " of " + type + " in HubSpot, nothing sent");
      List<JsonNode> shown = new ArrayList<>();
      inputs.forEach(shown::add);
      return Support.write(in, c.resultPath(), Writes.simulated("delete", type, shown, 1));
    }
    return Support.write(in, c.resultPath(), Writes.result(Writes.batch(api, Writes.Kind.ARCHIVE, type, inputs, ids)));
  }
}
