// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.hubspot;

import com.modcron.kit.Sleeper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * HubSpot's limit on searches, kept before it is hit: an account allows 5 searches a second,
 * whoever makes them, so every search for one account goes through that account's gate, which hands
 * out a turn every 225 ms. The nodes of one server share the gates. (HubSpot's other limits, a
 * number of calls in 10 seconds that depends on the account's tier, are met with the 429 HubSpot
 * answers and the wait it asks for.)
 */
final class Gate {
  /** HubSpot's limit: searches a second to one account. */
  static final int PER_SECOND = 5;

  /**
   * The time between two turns: a little over a fifth of a second, so that the 5 searches of a
   * second never land inside one second whatever the delays of the network.
   */
  static final long SPACING_NANOS = 225_000_000L;

  private static final Map<String, Gate> GATES = new ConcurrentHashMap<>();

  /** The most gates kept; idle ones are dropped past this. */
  private static final int MOST_GATES = 1000;

  static volatile LongSupplier clock = System::nanoTime;

  private long nextTurn; // guarded by this
  private long lastUsed; // guarded by this
  private boolean fresh = true;

  /**
   * What names an account to the gate: a hash of its API server and token, so the token itself is
   * kept nowhere. Two services with the same token are one account.
   */
  static String keyOf(String server, String token) {
    try {
      byte[] h =
          MessageDigest.getInstance("SHA-256")
              .digest((server + "\0" + token).getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(h);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The gate of an account (by its key). */
  static Gate of(String key) {
    if (GATES.size() > MOST_GATES) {
      long now = clock.getAsLong();
      GATES.values().removeIf(g -> g.idle(now));
    }
    return GATES.computeIfAbsent(key, k -> new Gate());
  }

  private synchronized boolean idle(long now) {
    return !fresh && now - lastUsed > Duration.ofMinutes(5).toNanos() && nextTurn - now < 0;
  }

  /** Waits for this account's turn: at most 5 turns a second, no matter how many ask at once. */
  void pass(Sleeper waits) throws InterruptedException {
    long wait;
    synchronized (this) {
      long now = clock.getAsLong();
      if (fresh || nextTurn - now < 0) {
        nextTurn = now; // idle: this turn is now
        fresh = false;
      }
      wait = nextTurn - now;
      nextTurn += SPACING_NANOS;
      lastUsed = now;
    }
    if (wait > 0) {
      waits.sleep(Duration.ofNanos(wait));
    }
  }

  /** Forgets every gate: for tests. */
  static void reset() {
    GATES.clear();
  }
}
