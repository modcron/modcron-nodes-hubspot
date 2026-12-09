// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.hubspot;

import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.Message;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Problem;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * HubSpot Associate: link two records (a contact to a company, a deal to a contact ...). Linking
 * twice is the same as linking once, so a lost answer is tried again. When simulated nothing is
 * sent.
 */
@NodeType(
    id = "hubspot-associate",
    name = "HubSpot Associate",
    category = "hubspot",
    icon = "brand-hubspot",
    simulateSafe = true,
    description =
        "Links two HubSpot records for each Modcron message: a contact to a company, a deal to a"
            + " contact, a ticket to a deal, and so on, between any two of the object types. With no"
            + " association type id it makes HubSpot's default (unlabelled) association between the two"
            + " object types; with one it makes that association (a label such as \"Primary\", or one the"
            + " account made). Linking two records that are linked already changes nothing, so the"
            + " request is sent again if its answer is lost. A 429 is waited out. HubSpot's answer is"
            + " written to the result path. When simulated nothing is sent: the result shows the link"
            + " that would be made."
            + Help.NOT_TRIED)
public class HubSpotAssociate extends HubSpotNode<HubSpotAssociate.Config> {

  static final String RESULT_PATH = "payload.hubspot";

  static final String HUBSPOT_DEFINED = "HUBSPOT_DEFINED";
  static final String USER_DEFINED = "USER_DEFINED";
  static final String INTEGRATOR_DEFINED = "INTEGRATOR_DEFINED";

  public record Config(
      @Field(
              label = "Account",
              kind = FieldKind.SERVICE,
              serviceType = "hubspot-account",
              required = true,
              help = Help.ACCOUNT)
          String account,
      @Field(
              label = "From object type",
              kind = FieldKind.SELECT,
              required = true,
              options = {Objects.CONTACTS, Objects.COMPANIES, Objects.DEALS, Objects.TICKETS, Objects.CUSTOM},
              defaultValue = "\"" + Objects.CONTACTS + "\"",
              help = "The kind of the record to link from. " + Help.OBJECT_TYPE)
          String fromType,
      @Field(
              label = "From custom object",
              templates = true,
              showWhen = "fromType=" + Objects.CUSTOM,
              help = Help.CUSTOM_OBJECT)
          String fromCustom,
      @Field(
              label = "From record id",
              templates = true,
              required = true,
              defaultValue = "\"{{payload.id}}\"",
              help = "The record to link from (its id). May use {{path}}.")
          String fromId,
      @Field(
              label = "To object type",
              kind = FieldKind.SELECT,
              required = true,
              options = {Objects.CONTACTS, Objects.COMPANIES, Objects.DEALS, Objects.TICKETS, Objects.CUSTOM},
              defaultValue = "\"" + Objects.COMPANIES + "\"",
              help = "The kind of the record to link to. " + Help.OBJECT_TYPE)
          String toType,
      @Field(
              label = "To custom object",
              templates = true,
              showWhen = "toType=" + Objects.CUSTOM,
              help = Help.CUSTOM_OBJECT)
          String toCustom,
      @Field(
              label = "To record id",
              templates = true,
              required = true,
              help = "The record to link to (its id). May use {{path}}.")
          String toId,
      @Field(
              label = "Association type id",
              kind = FieldKind.NUMBER,
              help =
                  "Optional. Empty: HubSpot's default association between the two object types. Or the id of"
                      + " an association type (for example 1 is contact to company, 3 is deal to contact:"
                      + " HubSpot lists them in its documentation, and in Settings for the labels an account"
                      + " made).")
          Integer typeId,
      @Field(
              label = "Association category",
              kind = FieldKind.SELECT,
              options = {HUBSPOT_DEFINED, USER_DEFINED, INTEGRATOR_DEFINED},
              defaultValue = "\"" + HUBSPOT_DEFINED + "\"",
              help =
                  "Whose association type the id is: HubSpot's own (HUBSPOT_DEFINED), a label the account made"
                      + " (USER_DEFINED) or one an integration made (INTEGRATOR_DEFINED). Only used with an"
                      + " association type id.")
          String category,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"" + RESULT_PATH + "\"",
              help = "Where HubSpot's answer is written. Must be under payload. When simulated, what would be sent.")
          String resultPath) {}

  @Override
  protected String account(Config c) {
    return c.account();
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    Support.checkResultPath(c.resultPath(), problems);
    Support.checkTemplate("fromId", c.fromId(), problems);
    Support.checkTemplate("toId", c.toId(), problems);
    Objects.check("fromType", c.fromType(), c.fromCustom(), "fromCustom", problems);
    Objects.check("toType", c.toType(), c.toCustom(), "toCustom", problems);
    if (c.typeId() != null && c.typeId() < 1) {
      problems.add(Problem.error("typeId", "An association type id is a positive number."));
    }
    if (!Support.blank(c.category()) && !List.of(HUBSPOT_DEFINED, USER_DEFINED, INTEGRATOR_DEFINED).contains(c.category())) {
      problems.add(Problem.error("category", "Not one of: " + HUBSPOT_DEFINED + ", " + USER_DEFINED + ", " + INTEGRATOR_DEFINED + "."));
    }
    return problems;
  }

  @Override
  protected Message run(Message in, NodeHost<Config> host, HubSpotApi api) throws Exception {
    Config c = host.config();
    String from = Objects.api(c.fromType(), c.fromCustom(), in);
    String to = Objects.api(c.toType(), c.toCustom(), in);
    String fromId = HubSpotApi.recordId(Support.required(c.fromId(), in, "record to link from"));
    String toId = HubSpotApi.recordId(Support.required(c.toId(), in, "record to link to"));
    String category = Support.blank(c.category()) ? HUBSPOT_DEFINED : c.category().strip();
    if (api.simulating()) {
      ObjectNode p = Support.F.objectNode();
      p.put("simulated", true);
      p.put("operation", "associate");
      p.put("from", from + "/" + fromId);
      p.put("to", to + "/" + toId);
      if (c.typeId() == null) {
        p.put("association", "default");
      } else {
        p.put("associationCategory", category);
        p.put("associationTypeId", c.typeId());
      }
      host.log().info("Simulated: link " + from + " " + fromId + " to " + to + " " + toId + " in HubSpot, nothing sent");
      return Support.write(in, c.resultPath(), p);
    }
    JsonNode answer =
        c.typeId() == null
            ? api.associate(from, fromId, to, toId)
            : api.associate(from, fromId, to, toId, category, c.typeId());
    return Support.write(in, c.resultPath(), answer.isMissingNode() ? Support.F.objectNode() : answer);
  }
}
