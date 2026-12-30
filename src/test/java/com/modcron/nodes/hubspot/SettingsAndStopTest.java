// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.hubspot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.NodeHost;
import com.sun.net.httpserver.HttpServer;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Called directly: the settings that only the node's own code can refuse (the draft check keeps a
 * harness from starting with most of them), and an answer well under the stop, which is read.
 */
class SettingsAndStopTest {
  private HttpServer server;
  private byte[] head;
  private byte[] tail;
  private int megabytes;

  @BeforeEach
  void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext(
        "/",
        x -> {
          x.getRequestBody().readAllBytes();
          x.getResponseHeaders().add("Content-Type", "application/json");
          x.sendResponseHeaders(200, 0);
          try (var out = x.getResponseBody()) {
            if (head == null) {
              out.write("{\"id\":\"u\"}".getBytes(StandardCharsets.UTF_8));
              return;
            }
            out.write(head);
            byte[] text = new byte[1 << 20];
            Arrays.fill(text, (byte) 'x');
            for (int i = 0; i < megabytes; i++) {
              out.write(text);
            }
            out.write(tail);
          }
        });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private String url() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  private static <T> T stub(Class<T> type, InvocationHandler h) {
    return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, h));
  }

  /** A host with the account given (or none) and working memory for whatever is asked. */
  private <T> T host(Class<T> type, Object account, Object config) {
    HoldingTest.Share memory = new HoldingTest.Share(Long.MAX_VALUE / 2);
    return stub(
        type,
        (proxy, m, args) ->
            switch (m.getName()) {
              case "memory" -> memory;
              case "service" -> account;
              case "config" -> config;
              case "httpClient" -> HttpClient.newBuilder();
              case "sleep" -> {
                Thread.sleep(((Duration) args[0]).toMillis());
                yield null;
              }
              case "simulating" -> false;
              case "now" -> Instant.now();
              case "log" -> stub(m.getReturnType(), (p, l, a) -> null);
              case "hashCode" -> System.identityHashCode(proxy);
              case "equals" -> proxy == args[0];
              case "toString" -> "test host";
              default -> m.isDefault() ? InvocationHandler.invokeDefault(proxy, m, args) : (Object) null;
            });
  }

  @Test
  void noServiceChosenIsASettingToChange() {
    assertThatThrownBy(() -> HubSpotApi.settings(host(NodeHost.class, null, null), " ")).isInstanceOf(Unusable.class).hasMessageContaining("Choose a HubSpot account service");
  }

  @Test
  void aServiceThatIsNotThereIsASettingToChange() {
    assertThatThrownBy(() -> HubSpotApi.settings(host(NodeHost.class, null, null), "gone")).isInstanceOf(Unusable.class).hasMessageContaining("There is no HubSpot account service named 'gone'");
  }

  @Test
  void anUnknownObjectTypeIsASettingToChange() {
    assertThatThrownBy(() -> Objects.api("invoices", null)).isInstanceOf(Unusable.class).hasMessageContaining("Unknown object type");
  }

  @Test
  void noCustomObjectIsASettingToChange() {
    assertThatThrownBy(() -> Objects.api("custom object", " ")).isInstanceOf(Unusable.class).hasMessageContaining("There is no custom object");
  }

  @Test
  void aNameThatIsNoCustomObjectIsASettingToChange() {
    assertThatThrownBy(() -> Objects.api("custom object", "not a name")).isInstanceOf(Unusable.class).hasMessageContaining("is not the name of a custom object");
  }

  @Test
  void anAnswerWellUnderTheStopIsRead() throws Exception {
    head = "{\"id\":\"1\",\"properties\":{\"firstname\":\"".getBytes(StandardCharsets.UTF_8);
    tail = "\"}}".getBytes(StandardCharsets.UTF_8);
    megabytes = 11;
    try (HubSpotApi a = HubSpotApi.of(host(NodeHost.class, new HubSpotAccount("pat-na1-test", url()), null), "acct", null, 1)) {
      var doing = new Words.Doing(java.util.List.of("contacts"), false);
      assertThat(a.get("contacts", "1", null, null, false, doing).path("properties").path("firstname").asString()).hasSize(11 << 20);
    }
  }
}
