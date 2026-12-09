package eu.wohlben.qits.system.targets.runner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.runner.protocol.health.CheckResult;
import eu.wohlben.qits.system.targets.entity.LoginValue;
import eu.wohlben.qits.system.targets.entity.Target;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * The {@code starts} check (qits-3565): it fails while the target's newest unstarted lease — one its
 * runner did not start within the GRANTED deadline, settled with the target quarantined — was
 * settled within the cool-off, names that lease, and gates like {@code dialback}.
 */
class TargetHealthStartsTest {

  private static final UUID LEASE = UUID.fromString("01a256d4-0d78-7000-8000-000000000001");
  private static final Instant GRANTED_AT = Instant.parse("2026-12-08T18:04:00Z");
  private static final Instant SETTLED_AT = Instant.parse("2026-12-08T18:39:00Z");
  private static final Duration COOLOFF = Duration.ofMinutes(30);

  private static Target row(UUID leaseId, Instant grantedAt, Instant settledAt) {
    Target row = new Target();
    row.name = "qits-laptop";
    row.slotsTotal = 6;
    row.loginClaude = LoginValue.UNKNOWN;
    row.loginKimi = LoginValue.UNKNOWN;
    row.unstartedLeaseId = leaseId;
    row.unstartedLeaseGrantedAt = grantedAt;
    row.unstartedLeaseAt = settledAt;
    return row;
  }

  private static List<CheckResult> serverChecks(Target row, Instant now) {
    return TargetHealth.serverChecks(row, 3, Duration.ofMinutes(30), COOLOFF, now);
  }

  private static CheckResult starts(Target row, Instant now) {
    return serverChecks(row, now).stream()
        .filter(c -> TargetHealth.STARTS.equals(c.name()))
        .findFirst()
        .orElseThrow();
  }

  @Test
  void itFailsDuringTheCoolOffAndNamesTheLeaseItsGrantAndTheEnd() {
    CheckResult check =
        starts(row(LEASE, GRANTED_AT, SETTLED_AT), SETTLED_AT.plus(Duration.ofMinutes(29)));
    assertFalse(check.ok());
    assertEquals(
        "its runner did not start lease "
            + LEASE
            + " (granted 2026-12-08T18:04:00Z) within the granted deadline; cooling off until"
            + " 2026-12-08T19:09:00Z",
        check.detail());
    assertEquals(LEASE.toString(), check.data().get("leaseId"));
    assertEquals("2026-12-08T18:04:00Z", check.data().get("grantedAt"));
    assertEquals("2026-12-08T18:39:00Z", check.data().get("settledAt"));
    assertEquals("2026-12-08T19:09:00Z", check.data().get("until"));
  }

  @Test
  void itPassesOnceTheCoolOffHasPassed() {
    CheckResult check = starts(row(LEASE, GRANTED_AT, SETTLED_AT), SETTLED_AT.plus(COOLOFF));
    assertTrue(check.ok());
    assertNull(check.detail());
  }

  @Test
  void itPassesOnATargetThatNeverLeftALeaseUnstarted() {
    CheckResult check = starts(row(null, null, null), SETTLED_AT);
    assertTrue(check.ok());
    assertTrue(check.data().isEmpty());
  }

  @Test
  void itGatesUnlikeLoginAndSlots() {
    assertFalse(TargetHealth.REPORT_ONLY.contains(TargetHealth.STARTS));
    List<CheckResult> checks = new ArrayList<>();
    checks.add(new CheckResult("docker", true, null, null));
    checks.addAll(serverChecks(row(LEASE, GRANTED_AT, SETTLED_AT), SETTLED_AT));
    TargetHealth.Verdict verdict = TargetHealth.verdict(checks, true, null, false);
    assertFalse(verdict.ok());
    assertFalse(verdict.admitted(), "starts is not REPORT_ONLY");
    assertTrue(
        verdict.gateDetail().startsWith("starts: its runner did not start lease " + LEASE),
        verdict.gateDetail());

    List<CheckResult> after = new ArrayList<>();
    after.add(new CheckResult("docker", true, null, null));
    after.addAll(serverChecks(row(LEASE, GRANTED_AT, SETTLED_AT), SETTLED_AT.plus(COOLOFF)));
    TargetHealth.Verdict passed = TargetHealth.verdict(after, true, null, false);
    assertTrue(passed.ok());
    assertTrue(passed.admitted());
  }
}
