package eu.wohlben.qits.system.targets.runner;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** {@link GithostToggles} (qits-3145): off unless qits-toggles says true; kept a few seconds. */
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
  void eachToggleOnIsReadOnItsOwn() {
    assertEquals(
        new GithostToggles.State(true, false),
        new GithostToggles(slug -> slug.equals(GithostToggles.CI_READS), CLOCK).state());
    assertEquals(
        new GithostToggles.State(false, true),
        new GithostToggles(slug -> slug.equals(GithostToggles.WRITES), CLOCK).state());
  }

  @Test
  void aFailedCallIsOff() {
    GithostToggles toggles =
        new GithostToggles(
            slug -> {
              throw new java.io.IOException("connection refused");
            },
            CLOCK);
    assertEquals(GithostToggles.State.OFF, toggles.state());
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
    assertEquals(new GithostToggles.State(true, false), toggles.state());
    on.clear();
    assertEquals(new GithostToggles.State(true, false), toggles.state(), "kept");
    assertEquals(2, asked.size());
    now[0] = now[0].plus(GithostToggles.KEEP);
    assertEquals(GithostToggles.State.OFF, toggles.state(), "a flip back takes effect");
    assertEquals(4, asked.size());
  }
}
