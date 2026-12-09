// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.hubspot;

import com.modcron.kit.CallFailed;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.Outputs;
import com.modcron.node.ProcessNode;

/**
 * What the HubSpot nodes that act on one Modcron message at a time share: the account's client,
 * made at start and made again when the service's token changes, and the check of the token. A
 * node writes {@link #run}.
 */
abstract class HubSpotNode<C extends Record> implements ProcessNode<C> {

  private volatile HubSpotApi api;
  private volatile boolean alarmRaised;

  /** The name of the account service in the node's config. */
  protected abstract String account(C config);

  /** The operation, for one Modcron message; the result is the message that leaves by out. */
  protected abstract Message run(Message in, NodeHost<C> host, HubSpotApi api) throws Exception;

  /**
   * Makes the account's client and checks its token. A service that is missing or whose token is not
   * usable does not stop the node: each Modcron message then goes to the error output saying so.
   */
  @Override
  public void start(NodeHost<C> host) throws Exception {
    try {
      api = HubSpotApi.of(host, account(host.config()), null);
    } catch (NodeError e) {
      host.alarm(e.getMessage());
      host.log().error(e.getMessage());
      return;
    }
    check(host);
  }

  /**
   * Checks the token with HubSpot's account details, once, as the node starts (also when simulated:
   * it changes nothing). An answer of 401 is a refused token and raises the alarm; anything else
   * (HubSpot not reachable now, or a token with no right to the details, which says nothing of
   * its other scopes) is only logged: each operation says what it meets itself.
   */
  private void check(NodeHost<C> host) {
    String service = account(host.config());
    try (HubSpotApi once = HubSpotApi.of(host, service, null, 1)) {
      once.details();
      host.log().info("HubSpot accepted the token of the service '" + service + "'");
    } catch (CallFailed f) {
      if (f.status() == 401) {
        String text =
            "HubSpot refused the token of the service '"
                + service
                + "' ("
                + f.getMessage()
                + "): give the service a private app access token that is still valid";
        host.alarm(text);
        alarmRaised = true;
        host.log().error(text);
      } else {
        host.log().warn("Could not check the token with HubSpot now: " + f.getMessage());
      }
    } catch (NodeError e) {
      host.log().warn("Could not check the token with HubSpot: " + e.getMessage());
    }
  }

  @Override
  public void stop(NodeHost<C> host) {
    HubSpotApi a = api;
    if (a != null) {
      a.close();
    }
  }

  @Override
  public Outputs onMessage(Message in, NodeHost<C> host) throws Exception {
    // A token changed on the running service (a secret: no deploy, so no restart) is used from this
    // message on. The service gone, or its token unusable, is said in words.
    HubSpotApi a = HubSpotApi.current(api, host, account(host.config()), null);
    if (a != api) {
      boolean wasBroken = api == null;
      api = a;
      if (wasBroken) {
        host.clearAlarm(); // the service has a usable token now
      }
    }
    Message out = run(in, host, a);
    if (alarmRaised) {
      alarmRaised = false;
      host.clearAlarm(); // HubSpot took the token after all
    }
    return Outputs.to("out", out);
  }
}
