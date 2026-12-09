// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.hubspot;

/** Help texts the HubSpot node types share. */
final class Help {
  private Help() {}

  static final String ACCOUNT =
      "The HubSpot account to act as. Create a HubSpot account service under Services: it holds the"
          + " private app's access token. Nodes hold no token.";

  static final String OBJECT_TYPE =
      "Which kind of record: contacts, companies, deals, tickets, or a custom object (named in Custom"
          + " object).";

  static final String CUSTOM_OBJECT =
      "The custom object's name (such as pets), its API name (p_pets, or p12345678_pets with the"
          + " account's number) or its object type id (2-12345678). May use {{path}}.";

  static final String NOT_TRIED =
      " Not yet tried against the real HubSpot: its tests run against a stand-in.";
}
