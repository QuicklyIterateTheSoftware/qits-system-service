package eu.wohlben.qits.system.targets.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** How {@link LeaseLogPageController} turns the runner's page into the next one (qits-3408). */
class LeaseLogPageTest {

  private static final UUID LEASE = UUID.fromString("00000000-0000-4000-8000-000000000002");

  private static final Instant T = Instant.parse("2026-12-07T10:00:00.000000005Z");

  @Test
  void theFirstPageIsKeptWholeAndNextIsItsLastLine() {
    LeaseLogPageController.LogPage page =
        LeaseLogPageController.page(
            LEASE, "2026-12-07T10:00:00Z a\n2026-12-07T10:00:00.000000005Z b\n", true, null);
    assertEquals(LEASE.toString(), page.leaseId());
    assertEquals("2026-12-07T10:00:00Z a\n2026-12-07T10:00:00.000000005Z b\n", page.text());
    assertTrue(page.truncated());
    assertEquals(T.toString(), page.next());
  }

  @Test
  void linesAtOrBeforeAfterAreDropped() {
    LeaseLogPageController.LogPage page =
        LeaseLogPageController.page(
            LEASE,
            "2026-12-07T10:00:00.000000004Z old\n2026-12-07T10:00:00.000000005Z read\n"
                + "2026-12-07T10:00:00.000000006Z new\n",
            false,
            T);
    assertEquals("2026-12-07T10:00:00.000000006Z new\n", page.text());
    assertEquals("2026-12-07T10:00:00.000000006Z", page.next());
    assertFalse(page.truncated());
  }

  @Test
  void anEmptyPageKeepsAfterAndNoAfterIsNoNext() {
    assertEquals(T.toString(), LeaseLogPageController.page(LEASE, "", false, T).next());
    assertNull(LeaseLogPageController.page(LEASE, "", false, null).next());
    assertNull(LeaseLogPageController.page(LEASE, null, false, null).next());
    assertEquals("", LeaseLogPageController.page(LEASE, null, false, null).text());
  }

  @Test
  void aFullPageAllAtAfterMovesOnByOneNanosecond() {
    LeaseLogPageController.LogPage page =
        LeaseLogPageController.page(
            LEASE, "2026-12-07T10:00:00.000000005Z cut long line\n", true, T);
    assertEquals("", page.text());
    assertTrue(page.truncated());
    assertEquals("2026-12-07T10:00:00.000000006Z", page.next());
  }

  @Test
  void aLineWithNoTimestampStopsTheDropAndIsSkippedForNext() {
    LeaseLogPageController.LogPage page =
        LeaseLogPageController.page(
            LEASE, "no stamp\n2026-12-07T10:00:01Z x\ntrailing\n", false, T);
    assertEquals("no stamp\n2026-12-07T10:00:01Z x\ntrailing\n", page.text());
    assertEquals("2026-12-07T10:00:01Z", page.next());
  }

  @Test
  void stampsAreReadFromTheLineStart() {
    assertEquals(T, LeaseLogPageController.stamp("2026-12-07T10:00:00.000000005Z", 0));
    assertNull(LeaseLogPageController.stamp("\n", 0));
    assertNull(LeaseLogPageController.stamp(" x", 0));
    assertNull(LeaseLogPageController.lastStamp(""));
    assertNull(LeaseLogPageController.lastStamp("a\n\n"));
    assertEquals(
        Instant.parse("2026-12-07T10:00:00Z"),
        LeaseLogPageController.lastStamp("2026-12-07T10:00:00Z a\nno stamp"));
  }
}
