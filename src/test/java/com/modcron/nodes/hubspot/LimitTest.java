// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.hubspot;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.testing.SmallHeap;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The limit test: on a server with working memory as a server sizes it (512 MB, the floor it is proven
 * on; the 128 MB cases are below that floor, best effort), three at once, HubSpot In reading 10,000 records, a search refused for its size and a search within
 * it, end in a result or a refusal in words, never an exit.
 */
class LimitTest {

  @Test
  void anInBurstAndTwoSearchesAtTheirLimitAtOnceOnA512MbHeap() throws Exception {
    SmallHeap.Result r = Heap512.run(900, TwoAtTheLimit.class, "512");
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }

  @Test
  void twoSearchesJustUnderTheCapAtOnceOnA512MbHeapGiveOneAtLeast() throws Exception {
    SmallHeap.Result r = Heap512.run(900, TwoSearchesAtTheCap.class, "512");
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }

  /** Below the 512 MB floor: best effort. */
  @Tag("below-floor")
  @Test
  void anInBurstAndTwoSearchesAtTheirLimitAtOnceOnA128MbHeap() throws Exception {
    SmallHeap.Result r = SmallHeap.run(SmallHeap.HEAP, 900, TwoAtTheLimit.class);
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }

  /** Below the 512 MB floor: best effort. */
  @Tag("below-floor")
  @Test
  void twoSearchesJustUnderTheCapAtOnceOnA128MbHeap() throws Exception {
    SmallHeap.Result r = SmallHeap.run(TwoSearchesAtTheCap.class);
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }

  /** Below the 512 MB floor: best effort. */
  @Tag("below-floor")
  @Test
  void twoSearchesOfWhatTheShareHoldsAloneAtOnceOnA128MbHeapGiveOneAndTheOtherOrWords() throws Exception {
    SmallHeap.Result r = SmallHeap.run(TwoSearchesAtTheCap.class, "share");
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }
}
