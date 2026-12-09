// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.hubspot;

import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.Problem;
import java.util.List;
import java.util.regex.Pattern;

/** The object types of HubSpot's CRM the nodes work on: four standard ones, and a custom one by name. */
final class Objects {
  private Objects() {}

  static final String CONTACTS = "contacts";
  static final String COMPANIES = "companies";
  static final String DEALS = "deals";
  static final String TICKETS = "tickets";

  /** The choice that names a custom object type in the node's Custom object field. */
  static final String CUSTOM = "custom object";

  static final List<String> TYPES = List.of(CONTACTS, COMPANIES, DEALS, TICKETS, CUSTOM);

  /** A custom object type as HubSpot's API names it: p_pets, p12345678_pets, or its id 2-12345678. */
  private static final Pattern API_NAME = Pattern.compile("p[0-9]*_[A-Za-z0-9_]{1,100}|[0-9]{1,3}-[0-9]{1,20}");

  private static final Pattern PLAIN_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,100}");

  /**
   * The name HubSpot's API knows an object type by. A custom object type is given by its name
   * (pets, which the API knows as p_pets), by its API name (p_pets, p12345678_pets) or by its object
   * type id (2-12345678).
   */
  static String api(String objectType, String custom, Message in) throws NodeError {
    String t = objectType == null || objectType.isBlank() ? CONTACTS : objectType.strip();
    if (!CUSTOM.equals(t)) {
      if (!TYPES.contains(t)) {
        throw new NodeError("Unknown object type '" + Support.cut(t, 40) + "': one of " + String.join(", ", TYPES));
      }
      return t;
    }
    String name = Support.text(custom, in);
    if (name.isEmpty()) {
      throw new NodeError(
          "There is no custom object: name it (such as pets), or give its API name (p_pets) or its"
              + " object type id (2-12345678)");
    }
    return custom(name);
  }

  /** As {@link #api} for a node whose custom object field takes no {{path}}. */
  static String api(String objectType, String custom) throws NodeError {
    String t = objectType == null || objectType.isBlank() ? CONTACTS : objectType.strip();
    if (CUSTOM.equals(t) && Support.blank(custom)) {
      return api(t, custom, null);
    }
    return CUSTOM.equals(t) ? custom(custom.strip()) : api(t, null, null);
  }

  /** The API name of a custom object type given by a name, an API name or an object type id. */
  static String custom(String name) throws NodeError {
    if (TYPES.contains(name) && !CUSTOM.equals(name)) {
      return name;
    }
    if (API_NAME.matcher(name).matches()) {
      return name;
    }
    if (PLAIN_NAME.matcher(name).matches()) {
      return "p_" + name;
    }
    throw new NodeError(
        "'"
            + Support.cut(name, 60)
            + "' is not the name of a custom object: use its name (letters, digits and _, such as pets),"
            + " its API name (p_pets) or its object type id (2-12345678)");
  }

  /** The scope kind of an object type's API name, for words that name a scope. */
  static Words.Doing doing(String api, boolean writes) {
    return new Words.Doing(List.of(HubSpotApi.kind(api)), writes);
  }

  /** The property that says when a record last changed: contacts have their own name for it. */
  static String modifiedProperty(String api) {
    return CONTACTS.equals(api) ? "lastmodifieddate" : "hs_lastmodifieddate";
  }

  /** Checks the object type fields of a draft. */
  static void check(String field, String type, String custom, String customField, List<Problem> problems) {
    if (!Support.blank(type) && !TYPES.contains(type.strip())) {
      problems.add(Problem.error(field, "Not one of: " + String.join(", ", TYPES) + "."));
    }
    if (CUSTOM.equals(type == null ? null : type.strip())) {
      if (Support.blank(custom)) {
        problems.add(Problem.error(customField, "Name the custom object (such as pets)."));
      } else {
        Support.checkTemplate(customField, custom, problems);
        if (!custom.contains("{{")) {
          try {
            custom(custom.strip());
          } catch (NodeError bad) {
            problems.add(Problem.error(customField, bad.getMessage()));
          }
        }
      }
    }
  }
}
