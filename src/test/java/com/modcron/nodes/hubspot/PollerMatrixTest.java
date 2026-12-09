// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.hubspot;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.Sleeper;
import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.kit.testing.PollerMatrix;
import com.modcron.node.NodeType;
import com.modcron.testing.NodeHarness;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** The kit's poller matrix against HubSpot In: outage, refused sign-in, stuck, disabled, upgrade. */
class PollerMatrixTest {

  /** HubSpot In whose calls do not wait: the matrix's clock stands still while a call waits. */
  @NodeType(id = "hubspot-in-matrix", name = "HubSpot In", category = "hubspot")
  public static class MatrixIn extends HubSpotIn {
    @Override
    public Sleeper waits() {
      return d -> {};
    }
  }

  /** The stand-in's logic behind the kit's fake service: the same answers, on the matrix's server. */
  static Answer through(FakeHubSpot hub, FakeService.Seen s) {
    String query =
        s.query().entrySet().stream()
            .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
            .collect(Collectors.joining("&"));
    FakeHubSpot.Reply r = hub.handle(new FakeHubSpot.Seen(s.method(), s.path(), query, s.text(), System.nanoTime()), s.header("Authorization"));
    if (r.drop()) {
      return Answer.dropped();
    }
    return Answer.status(r.status(), r.body()).header("Content-Type", "application/json");
  }

  @Test
  void hubSpotInPassesEveryRow() throws Exception {
    FakeHubSpot[] hub = new FakeHubSpot[1];
    String search = "/crm/v3/objects/contacts/search";
    int[] n = {0};
    List<PollerMatrix.Row> rows =
        PollerMatrix.of(HubSpotIn.class)
            .harness(
                fake ->
                    NodeHarness.of(MatrixIn.class)
                        .config(Map.of("account", "acct", "objectType", "contacts", "properties", List.of("firstname")))
                        .service("acct", new HubSpotAccount(FakeHubSpot.TOKEN, fake.base())))
            .script(
                fake -> {
                  try {
                    hub[0] = FakeHubSpot.start();
                  } catch (java.io.IOException e) {
                    throw new AssertionError(e);
                  }
                  hub[0].add("contacts", "{\"firstname\":\"already there\"}");
                  fake.on("POST", search, s -> through(hub[0], s));
                })
            .pollCall("POST", search)
            .newItem(
                fake -> {
                  hub[0].tick(1000);
                  return hub[0].add("contacts", "{\"firstname\":\"item " + (n[0]++) + "\"}").id;
                })
            .itemId(m -> m.payload().path("id").asString())
            .run();
    Files.createDirectories(Path.of("target"));
    Files.writeString(Path.of("target", "poller-matrix-hubspot-in.txt"), PollerMatrix.table(rows));
    assertThat(rows).isNotEmpty();
  }
}
