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
 * HubSpot Create: one record, or a batch of up to 100, from properties in the Modcron message. A
 * create is never sent again once it may have reached HubSpot, so a lost answer is an error that
 * says it may have been carried out. When simulated nothing is sent.
 */
@NodeType(
    id = "hubspot-create",
    name = "HubSpot Create",
    category = "hubspot",
    icon = "brand-hubspot",
    simulateSafe = true,
    description =
        "Creates HubSpot records for each Modcron message: one (an object of properties) or a batch of up"
            + " to 100 (a list of them) of a contact, company, deal, ticket or custom object. A batch is"
            + " one request: HubSpot may make some records and refuse others, and the error says which"
            + " records are known to be created (their ids) and why the others failed. A create is never"
            + " sent again once it may have reached HubSpot: if the answer is lost, the error says the"
            + " records may have been created, and to check HubSpot before sending them again. A record"
            + " that has a unique value (an e-mail address) that exists already is refused, and the"
            + " error names the id of the record that is there. A 429 (HubSpot did nothing) is waited"
            + " out and tried again. The result {records, count} (for one record, the record) is written"
            + " to the result path. When simulated nothing is sent: the result shows what would be."
            + Help.NOT_TRIED)
public class HubSpotCreate extends HubSpotNode<HubSpotCreate.Config> {

  /** Where the result goes when no result path is set. */
  static final String RESULT_PATH = "payload.hubspot";

  /** Where the properties come from when no path is set. */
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
              label = "Records from",
              kind = FieldKind.PATH,
              help =
                  "Where in the Modcron message the properties are (empty: payload.properties): an"
                      + " object of properties, such as {\"email\": \"a@example.com\", \"firstname\":"
                      + " \"Ann\"}, to make one record, or a list of such objects (1 to 100) to make a batch."
                      + " Properties are named by their internal names, and their values are text, numbers"
                      + " or true/false, as HubSpot reads them.")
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
    String path = Support.blank(c.data()) ? DATA_PATH : c.data().strip();
    Items.Found found = Items.objects(in, path, "create");
    for (JsonNode p : found.items()) {
      if (p.isEmpty()) {
        throw new NodeError("There are no properties to set in " + path);
      }
    }
    if (api.simulating()) {
      host.log().info("Simulated: create of " + Support.count(found.items().size(), "record") + " of " + type + " in HubSpot, nothing sent");
      return Support.write(in, c.resultPath(), Writes.simulated("create", type, found.items(), 1));
    }
    if (found.single()) {
      ObjectNode body = Support.F.objectNode();
      body.set("properties", found.items().getFirst());
      try {
        return Support.write(in, c.resultPath(), api.create(type, body));
      } catch (NodeError e) {
        throw Writes.single(e, Writes.Kind.CREATE);
      }
    }
    ArrayNode inputs = Support.F.arrayNode();
    found.items().forEach(p -> inputs.addObject().set("properties", p));
    ArrayNode records = Writes.batch(api, Writes.Kind.CREATE, type, inputs, List.of());
    return Support.write(in, c.resultPath(), Writes.result(records));
  }
}
