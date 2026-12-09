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

/**
 * HubSpot Get: one record of an object type, by its id or by the value of a unique property such as
 * an e-mail address. A read: it runs also when simulated.
 */
@NodeType(
    id = "hubspot-get",
    name = "HubSpot Get",
    category = "hubspot",
    icon = "brand-hubspot",
    simulateSafe = true,
    description =
        "Gets one HubSpot record for each Modcron message: a contact, company, deal, ticket or custom"
            + " object, by its id or by the value of a unique property (a contact by its e-mail address,"
            + " a company by its domain, say). HubSpot gives the properties asked for, and the standard"
            + " few when none are asked for. The record is written to the result path as HubSpot gives"
            + " it: {id, properties, createdAt, updatedAt, archived}. A record that is not there goes"
            + " to the error output in words. A read, so it also runs when simulated."
            + Help.NOT_TRIED)
public class HubSpotGet extends HubSpotNode<HubSpotGet.Config> {

  /** Where the result goes when no result path is set. */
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
              required = true,
              defaultValue = "\"{{payload.id}}\"",
              help =
                  "The record's id (a number). The default is the id of a record that HubSpot In or HubSpot"
                      + " Search gave. When Find by property is set, the value of that property instead"
                      + " (an e-mail address, say). May use {{path}}.")
          String recordId,
      @Field(
              label = "Find by property",
              help =
                  "Optional. Empty: the record is found by its id. Or the name of a property whose values"
                      + " are unique, such as email for contacts or domain for companies (or a custom"
                      + " property that was made unique): the record is then found by its value in Record id.")
          String findBy,
      @Field(
              label = "Properties",
              kind = FieldKind.LIST,
              help =
                  "Optional. The internal names of the properties to return (firstname, email, ...)."
                      + " Empty returns HubSpot's standard few for the object type.")
          List<String> properties,
      @Field(
              label = "Archived records",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              help = "On: finds an archived (deleted) record. Off: only records that are not archived.")
          Boolean archived,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"" + RESULT_PATH + "\"",
              help = "Where the record is written. Must be under payload.")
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
    return problems;
  }

  @Override
  protected Message run(Message in, NodeHost<Config> host, HubSpotApi api) throws Exception {
    Config c = host.config();
    String type = Objects.api(c.objectType(), c.customObject(), in);
    String by = c.findBy() == null ? "" : c.findBy().strip();
    String key =
        by.isEmpty()
            ? HubSpotApi.recordId(Support.required(c.recordId(), in, "record id"))
            : Support.required(c.recordId(), in, "value of " + by);
    List<String> properties = c.properties() == null ? List.of() : c.properties().stream().filter(p -> !Support.blank(p)).map(String::strip).toList();
    return Support.write(
        in,
        c.resultPath(),
        api.get(type, key, by, properties, Boolean.TRUE.equals(c.archived()), Objects.doing(type, false)));
  }
}
