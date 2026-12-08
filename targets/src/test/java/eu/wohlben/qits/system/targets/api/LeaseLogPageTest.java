package eu.wohlben.qits.system.targets.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.system.targets.api.LeaseLogPageController.Cursor;
import eu.wohlben.qits.system.targets.api.LeaseLogPageController.LogPage;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * How {@link LeaseLogPageController} turns the runner's page into the next one (qits-3408), and how
 * its cursor pages through lines that share a timestamp (qits-3497).
 */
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
            Cursor.after(T));
    assertEquals("2026-12-07T10:00:00.000000006Z new\n", page.text());
    assertEquals("2026-12-07T10:00:00.000000006Z", page.next());
    assertFalse(page.truncated());
  }

  @Test
  void anEmptyPageKeepsAfterAndNoAfterIsNoNext() {
    assertEquals(T.toString(), LeaseLogPageController.page(LEASE, "", false, Cursor.after(T)).next());
    assertNull(LeaseLogPageController.page(LEASE, "", false, null).next());
    assertNull(LeaseLogPageController.page(LEASE, null, false, null).next());
    assertEquals("", LeaseLogPageController.page(LEASE, null, false, null).text());
  }

  @Test
  void aFullPageAllAtAfterMovesOnByOneNanosecond() {
    LeaseLogPageController.LogPage page =
        LeaseLogPageController.page(
            LEASE, "2026-12-07T10:00:00.000000005Z cut long line\n", true, Cursor.after(T));
    assertEquals("", page.text());
    assertTrue(page.truncated());
    assertEquals("2026-12-07T10:00:00.000000006Z", page.next());
  }

  @Test
  void aLineWithNoTimestampStopsTheDropAndIsSkippedForNext() {
    LeaseLogPageController.LogPage page =
        LeaseLogPageController.page(
            LEASE, "no stamp\n2026-12-07T10:00:01Z x\ntrailing\n", false, Cursor.after(T));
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

  // --- the cursor (qits-3497) --------------------------------------------------------------------

  private static final String S = "2026-12-07T10:00:00.000000005Z";

  /**
   * A runner that answers {@code docker logs --since} over {@code log}, at most {@code perPage}
   * lines a page, whole lines, truncated when more follows: what the runner's 1 MiB cap does.
   */
  private static LogPage runner(List<String> log, int perPage, Cursor from) {
    List<String> since = new ArrayList<>();
    Instant current = null;
    for (String line : log) {
      Instant stamp = LeaseLogPageController.stamp(line, 0);
      current = stamp != null ? stamp : current;
      if (from == null || current == null || !current.isBefore(from.at())) {
        since.add(line);
      }
    }
    boolean truncated = since.size() > perPage;
    StringBuilder body = new StringBuilder();
    for (String line : since.subList(0, Math.min(perPage, since.size()))) {
      body.append(line).append('\n');
    }
    return LeaseLogPageController.page(LEASE, body.toString(), truncated, from);
  }

  /** Reads {@code log} whole by cursor, at most {@code perPage} lines a runner page. */
  private static String readByCursor(List<String> log, int perPage) {
    StringBuilder read = new StringBuilder();
    Cursor from = null;
    for (int pages = 0; pages < 1000; pages++) {
      LogPage page = runner(log, perPage, from);
      read.append(page.text());
      if (page.cursor() != null) {
        from = Cursor.parse(page.cursor());
      }
      if (!page.truncated()) {
        return read.toString();
      }
    }
    throw new AssertionError("the paging did not end");
  }

  private static String whole(List<String> log) {
    StringBuilder text = new StringBuilder();
    log.forEach(line -> text.append(line).append('\n'));
    return text.toString();
  }

  @Test
  void aTruncatedPageEndingInsideOneInstantLosesNoLineByCursor() {
    List<String> log =
        List.of(
            "2026-12-07T10:00:00Z start",
            S + " one",
            S + " two",
            S + " three",
            S + " four",
            "2026-12-07T10:00:01Z after");
    // Every page that holds more lines than one instant has: 1 MiB, against docker's nanoseconds.
    for (int perPage = 4; perPage <= log.size() + 1; perPage++) {
      assertEquals(whole(log), readByCursor(log, perPage), "pages of " + perPage + " lines");
    }
  }

  @Test
  void aFullPageOfOneInstantPagesOnByCursorWithoutSkipping() {
    List<String> log =
        List.of("2026-12-07T10:00:00Z start", S + " zero", S + " one", S + " two", "2026-12-07T10:00:02Z done");
    LogPage first = runner(log, 3, null);
    assertEquals("2026-12-07T10:00:00Z start\n" + S + " zero\n" + S + " one\n", first.text());
    assertEquals(S + "~2", first.cursor());
    // The next page is full, every line of it at one instant: the cursor reads on past the two.
    LogPage second = runner(log, 3, Cursor.parse(first.cursor()));
    assertEquals(S + " two\n", second.text());
    assertTrue(second.truncated());
    assertEquals(S + "~3", second.cursor());
    LogPage third = runner(log, 3, Cursor.parse(second.cursor()));
    assertEquals("", third.text(), "a full page read already");
    LogPage fourth = runner(log, 3, Cursor.parse(third.cursor()));
    assertEquals("2026-12-07T10:00:02Z done\n", fourth.text());
    assertFalse(fourth.truncated());
    assertEquals(whole(log), readByCursor(log, 3));

    // The same log read by after loses "two": the instant of a full page is moved past.
    LogPage byAfter = runner(log, 3, Cursor.after(Instant.parse(first.next())));
    assertEquals("", byAfter.text());
    assertEquals("2026-12-07T10:00:00.000000006Z", byAfter.next());
  }

  @Test
  void anAfterPageAnswersACursorThatContinuesIt() {
    LogPage page =
        LeaseLogPageController.page(
            LEASE, S + " read\n" + S + " read too\n2026-12-07T10:00:01Z new\n", false, Cursor.after(T));
    assertEquals("2026-12-07T10:00:01Z new\n", page.text());
    assertEquals("2026-12-07T10:00:01Z~1", page.cursor());
    LogPage empty = LeaseLogPageController.page(LEASE, S + " read\n" + S + " read too\n", false, Cursor.after(T));
    assertEquals("", empty.text());
    assertEquals(S + "~2", empty.cursor(), "every line at the instant asked counts as read");
    assertEquals(S, empty.next());
  }

  @Test
  void anEmptyPageKeepsTheCursorAndAnEmptyLogHasNone() {
    assertEquals(S + "~4", LeaseLogPageController.page(LEASE, "", false, new Cursor(T, 4)).cursor());
    assertNull(LeaseLogPageController.page(LEASE, "", false, null).cursor());
  }

  @Test
  void aFullPageOfLinesAlreadyReadMovesOnByOneNanosecond() {
    LogPage page = LeaseLogPageController.page(LEASE, S + " a\n" + S + " b\n", true, new Cursor(T, 2));
    assertEquals("", page.text());
    assertEquals("2026-12-07T10:00:00.000000006Z~0", page.cursor());
  }

  @Test
  void aLineWithoutATimestampCountsAtTheInstantBeforeIt() {
    List<String> log = List.of(S + " a", "continued", S + " b", "2026-12-07T10:00:01Z c");
    LogPage first = runner(log, 2, null);
    assertEquals(S + " a\ncontinued\n", first.text());
    assertEquals(S + "~2", first.cursor());
    assertEquals(whole(log), readByCursor(log, 3));
  }

  @Test
  void aCursorIsParsedOrRefused() {
    assertEquals(new Cursor(T, 3), Cursor.parse(S + "~3"));
    assertEquals(new Cursor(T, 3), Cursor.parse(new Cursor(T, 3).token()));
    assertNull(Cursor.parse(S));
    assertNull(Cursor.parse("~3"));
    assertNull(Cursor.parse(S + "~-1"));
    assertNull(Cursor.parse(S + "~x"));
    assertNull(Cursor.parse("10m~3"));
  }
}
