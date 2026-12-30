// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.hubspot;

import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.ServiceType;

/**
 * A HubSpot account: a private app's access token, and the API server it is reached through. Every
 * HubSpot node names one; nodes hold no token.
 */
@ServiceType(
    id = "hubspot-account",
    name = "HubSpot account",
    description =
        "A HubSpot account, reached with a private app's access token (made in HubSpot under Settings,"
            + " Integrations, Private Apps). The HubSpot nodes act as that app, within the scopes it was"
            + " given: crm.objects.contacts.read and .write for contacts, the same for companies and"
            + " deals, tickets for tickets, crm.objects.custom.read and .write for custom objects."
            + " Signing in with OAuth is not offered yet.",
    icon = "brand-hubspot")
public record HubSpotAccount(
    @Field(
            label = "Private app access token",
            kind = FieldKind.SECRET,
            required = true,
            help =
                "The access token of a HubSpot private app (it starts with pat-). In HubSpot: Settings,"
                    + " Integrations, Private Apps, create an app, give it the scopes the nodes need"
                    + " (crm.objects.contacts.read and crm.objects.contacts.write, and so on for the"
                    + " objects you use), then copy its token. Kept in the server's encrypted secrets file; never shown"
                    + " again, never written to a log line, an error or a Modcron message. A new token is"
                    + " used from the next poll or Modcron message on, with no reset (also by a trigger that had ended its polling because the old one was refused).")
        String token,
    @Field(
            label = "API server",
            defaultValue = "\"" + HubSpotAccount.HUBSPOT + "\"",
            help =
                "Where the HubSpot API is: HubSpot's own, " + HubSpotAccount.HUBSPOT
                    + ", unless a gateway stands in front of it. Put no token in it: it has its own"
                    + " field.")
        String apiServer) {

  /** HubSpot's own API server. */
  public static final String HUBSPOT = "https://api.hubapi.com";

  /** The API server, HubSpot's own when none is set. */
  public String server() {
    return apiServer == null || apiServer.isBlank() ? HUBSPOT : apiServer.strip();
  }

  /** Without the token: for anything printed. */
  @Override
  public String toString() {
    return "HubSpotAccount[apiServer=" + server() + "]";
  }
}
