// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.hubspot;

import com.modcron.kit.Sleeper;
import com.modcron.node.NodeType;
import com.modcron.testing.NodeHarness;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/** Harnesses for the node types on the stand-in HubSpot. */
final class Rig {
  private Rig() {}

  /** The waits HubSpot In's calls were asked for (a short one is slept, a long one only noted). */
  static final List<Duration> WAITS = new CopyOnWriteArrayList<>();

  /** HubSpot In for tests: a wait of the rate limit is slept, a long one (a 429's) is only noted. */
  @NodeType(id = "hubspot-in-test", name = "HubSpot In", category = "hubspot")
  public static class TestIn extends HubSpotIn {
    @Override
    public Sleeper waits() {
      return d -> {
        if (d.compareTo(Duration.ofSeconds(1)) > 0) {
          WAITS.add(d);
        } else {
          Thread.sleep(d.toMillis());
        }
      };
    }
  }

  /** A harness for HubSpot In (the test subclass) with the service "acct". */
  static NodeHarness.Builder in(FakeHubSpot h, Map<String, ?> config) {
    Map<String, Object> c = new HashMap<>();
    c.put("account", "acct");
    c.put("objectType", "contacts");
    c.putAll(config);
    return NodeHarness.of(TestIn.class).config(c).service("acct", h.account());
  }

  /** A harness for a processing node type with the service "acct". */
  static NodeHarness.Builder node(Class<? extends HubSpotNode<?>> type, FakeHubSpot h, Map<String, ?> config) {
    Map<String, Object> c = new HashMap<>();
    c.put("account", "acct");
    c.put("objectType", "contacts");
    c.putAll(config);
    return NodeHarness.of(type).config(c).service("acct", h.account());
  }
}
