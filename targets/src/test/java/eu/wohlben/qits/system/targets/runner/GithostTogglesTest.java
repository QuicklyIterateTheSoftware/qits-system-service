package eu.wohlben.qits.system.targets.runner;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * {@link GithostToggles} (qits-3145): off unless qits-toggles says true; kept a few seconds; a failed
 * read keeps the last answer.
 */
class GithostTogglesTest {

  private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-04T12:00:00Z"), ZoneOffset.UTC);

  @Test
  void noUrlIsOff() {
    assertEquals(GithostToggles.State.OFF, new GithostToggles(null, CLOCK).state());
  }

  @Test
  void bothOffIsOff() {
    assertEquals(GithostToggles.State.OFF, new GithostToggles(slug -> false, CLOCK).state());
  }

  @Test
  void ciReadsOnIsOnAndWritesIsNotAsked() {
    List<String> asked = new ArrayList<>();
    assertEquals(
        new GithostToggles.State(true),
        new GithostToggles(
                slug -> {
                  asked.add(slug);
                  return true;
                },
                CLOCK)
            .state());
    assertEquals(List.of(GithostToggles.CI_READS), asked, "qits-3220: githost-go-writes unread");
  }

  @Test
  void aFailedCallWithNoAnswerYetIsOff() {
    GithostToggles toggles =
        new GithostToggles(
            slug -> {
              throw new java.io.IOException("connection refused");
            },
            CLOCK);
    assertEquals(GithostToggles.State.OFF, toggles.state());
  }

  @Test
  void onThenAFailureKeepsOn() {
    assertEquals(
        List.of(true, true, true),
        answersAcrossAFailure(GithostToggles.CI_READS, true, new java.io.IOException("refused")));
  }

  @Test
  void offThenAFailureKeepsOff() {
    assertEquals(
        List.of(false, false, false),
        answersAcrossAFailure(GithostToggles.CI_READS, false, new java.io.IOException("refused")));
  }

  @Test
  void onThenABlankAnswerOrATimeoutKeepsOn() {
    assertEquals(
        List.of(true, true, true),
        answersAcrossAFailure(
            GithostToggles.CI_READS, true, new IllegalStateException("GET … answered ")));
    assertEquals(
        List.of(true, true, true),
        answersAcrossAFailure(
            GithostToggles.CI_READS, true, new java.net.http.HttpTimeoutException("timed out")));
  }

  /**
   * The answers for {@code slug}: read once as {@code first}, then past {@link
   * GithostToggles#KEEP} the read throws {@code failure} twice (past KEEP each time).
   */
  private static List<Boolean> answersAcrossAFailure(String slug, boolean first, Exception failure) {
    Instant[] now = {CLOCK.instant()};
    boolean[] failing = {false};
    GithostToggles toggles =
        new GithostToggles(
            asked -> {
              if (failing[0]) {
                throw failure;
              }
              return first;
            },
            movingClock(now));
    List<Boolean> answers = new ArrayList<>();
    answers.add(toggles.on(slug));
    failing[0] = true;
    now[0] = now[0].plus(GithostToggles.KEEP);
    answers.add(toggles.on(slug));
    now[0] = now[0].plus(GithostToggles.KEEP);
    answers.add(toggles.on(slug));
    return answers;
  }

  private static Clock movingClock(Instant[] now) {
    return new Clock() {
      @Override
      public java.time.ZoneId getZone() {
        return ZoneOffset.UTC;
      }

      @Override
      public Clock withZone(java.time.ZoneId zone) {
        return this;
      }

      @Override
      public Instant instant() {
        return now[0];
      }
    };
  }

  @Test
  void anAnswerIsKeptOnlyAFewSeconds() {
    List<String> asked = new ArrayList<>();
    Set<String> on = new java.util.HashSet<>(Set.of(GithostToggles.CI_READS));
    Instant[] now = {CLOCK.instant()};
    Clock moving =
        new Clock() {
          @Override
          public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
          }

          @Override
          public Clock withZone(java.time.ZoneId zone) {
            return this;
          }

          @Override
          public Instant instant() {
            return now[0];
          }
        };
    GithostToggles toggles =
        new GithostToggles(
            slug -> {
              asked.add(slug);
              return on.contains(slug);
            },
            moving);
    assertEquals(new GithostToggles.State(true), toggles.state());
    on.clear();
    assertEquals(new GithostToggles.State(true), toggles.state(), "kept");
    assertEquals(1, asked.size());
    now[0] = now[0].plus(GithostToggles.KEEP);
    assertEquals(GithostToggles.State.OFF, toggles.state(), "a flip back takes effect");
    assertEquals(2, asked.size());
  }
}
