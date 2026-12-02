package eu.wohlben.qits.system.targets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.runner.protocol.Ack;
import eu.wohlben.qits.system.targets.entity.LoginIssue;
import eu.wohlben.qits.system.targets.entity.LoginValue;
import eu.wohlben.qits.system.targets.entity.Target;
import eu.wohlben.qits.system.targets.issues.EgressClaudeLogin;
import eu.wohlben.qits.system.targets.issues.LoginIssues;
import eu.wohlben.qits.systemrunner.protocol.Estate;
import eu.wohlben.qits.systemrunner.protocol.LoginPresence;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The sign-in issues (qits-2904), end to end from a real runner socket's {@code loginState} to what
 * reaches qits-projects' issue doors ({@link FakeLoginIssueDesk}) and what qits-egress answers
 * ({@link FakeEgressClaudeLogin}). The suite drives {@link LoginIssues#sweep(Instant)} on pass
 * times of its own; nothing ticks. A case is filed only once confirmed (qits-2975): a target's
 * ABSENT by a probe {@code login-issues.confirm} (PT10M) newer than the first, qits-egress's dead
 * login on passes that far apart.
 */
@QuarkusTest
class LoginIssuesTest {

  private static final String BEARER = "Bearer runner-client-token";

  private static final String CLIENT = "target-runner-client-lab";

  private static final String VOLUME = "qits-system-runner-dot-claude-lab";

  /** The first probe's stamp; {@link #T0} plus minutes names every later one. */
  private static final Instant T0 = Instant.parse("2026-10-23T08:00:00Z");

  /** A pass time, unrelated to the probes' stamps. */
  private static final Instant P0 = Instant.parse("2026-12-01T12:00:00Z");

  private static final String COMMAND = "`qits targets sign-in --target lab --harness claude`";

  @TestHTTPResource("/")
  URI base;

  @Inject ContractBearers bearers;

  @Inject LoginIssues issues;

  @Inject FakeLoginIssueDesk desk;

  @Inject FakeEgressClaudeLogin egress;

  private UUID target;

  @BeforeEach
  void standUp() {
    TargetRows.clear();
    bearers.reset();
    desk.reset();
    egress.reset();
    target = UUID.randomUUID();
    TargetRows.target(target, "lab", 0, CLIENT, false);
    bearers.grant(BEARER, CLIENT, "qits:target-runner");
    // No target is connected: this pass drops any sighting an earlier test left behind.
    assertEquals(new LoginIssues.Pass(0, 0), issues.sweep(P0));
  }

  @AfterEach
  void disarm() {
    bearers.reset();
    desk.reset();
    egress.reset();
  }

  private FakeTargetRunner servingRunner() throws InterruptedException {
    FakeTargetRunner runner = FakeTargetRunner.dial(base, BEARER);
    runner.hello(4, VOLUME);
    assertEquals(4, runner.await(Ack.class).slots());
    runner.await(Estate.class);
    return runner;
  }

  /** Sends a login state probed {@code minutes} after {@link #T0}; waits until the row reads it. */
  private void login(
      FakeTargetRunner runner, LoginPresence claude, LoginPresence kimi, int minutes)
      throws InterruptedException {
    Instant checkedAt = T0.plus(Duration.ofMinutes(minutes));
    runner.loginState(claude, kimi, checkedAt.toString(), VOLUME);
    LoginValue want = LoginValue.parse(claude.name());
    for (int i = 0; i < 100; i++) {
      Target row = TargetRows.reloadTarget(target);
      if (row.loginClaude == want
          && row.loginKimi == LoginValue.parse(kimi.name())
          && checkedAt.equals(row.loginCheckedAt)) {
        return;
      }
      Thread.sleep(50);
    }
    throw new AssertionError("the login state never reached the row");
  }

  private static Instant pass(int minutes) {
    return P0.plus(Duration.ofMinutes(minutes));
  }

  private static List<LoginIssue> rows() {
    return QuarkusTransaction.requiringNew().call(() -> LoginIssue.<LoginIssue>listAll());
  }

  @Test
  void anAbsentClaudeLoginFilesOneIssueCitingTheCommandAndResolvesOnTheFirstPresent()
      throws Exception {
    try (FakeTargetRunner runner = servingRunner()) {
      login(runner, LoginPresence.ABSENT, LoginPresence.ABSENT, 0);
      assertEquals(new LoginIssues.Pass(0, 0), issues.sweep(pass(0)), "sighted, not confirmed");
      login(runner, LoginPresence.ABSENT, LoginPresence.ABSENT, 10);

      assertEquals(new LoginIssues.Pass(1, 0), issues.sweep(pass(10)));
      FakeLoginIssueDesk.Opened opened = desk.opened().get(0);
      assertEquals("qits", opened.project());
      assertEquals("Sign claude in on target lab", opened.title());
      assertTrue(opened.description().endsWith(COMMAND), opened.description());
      assertTrue(opened.description().startsWith("Target lab has no claude login"));
      assertTrue(opened.description().length() <= 280, opened.description());
      assertEquals(1, desk.opened().size(), "kimi is not a harness the platform depends on");

      assertEquals(new LoginIssues.Pass(0, 0), issues.sweep(pass(15)), "one issue per case");
      assertEquals(1, desk.opened().size());

      // Resolving is not confirmed: the first PRESENT reading resolves it.
      login(runner, LoginPresence.PRESENT, LoginPresence.ABSENT, 15);
      assertEquals(new LoginIssues.Pass(0, 1), issues.sweep(pass(15)));
      FakeLoginIssueDesk.Resolved resolved = desk.resolved().get(0);
      assertEquals(opened.issue(), resolved.issue());
      assertTrue(
          resolved.reason().startsWith("Target lab reads claude PRESENT, probed 2026-10-23T08:15:00Z"),
          resolved.reason());
      LoginIssue row = rows().get(0);
      assertNotNull(row.resolvedAt);
      assertEquals(resolved.reason(), row.resolution);

      assertEquals(new LoginIssues.Pass(0, 0), issues.sweep(pass(20)));
    }
  }

  @Test
  void oneAbsentProbeBetweenPresentOnesFilesNothingHoweverLongItIsRead() throws Exception {
    try (FakeTargetRunner runner = servingRunner()) {
      login(runner, LoginPresence.PRESENT, LoginPresence.ABSENT, 0);
      assertEquals(new LoginIssues.Pass(0, 0), issues.sweep(pass(0)));
      login(runner, LoginPresence.ABSENT, LoginPresence.ABSENT, 5);
      assertEquals(new LoginIssues.Pass(0, 0), issues.sweep(pass(5)));
      // Time passing on the same reading confirms nothing: only a newer probe does.
      assertEquals(new LoginIssues.Pass(0, 0), issues.sweep(pass(65)));
      login(runner, LoginPresence.PRESENT, LoginPresence.ABSENT, 11);
      assertEquals(new LoginIssues.Pass(0, 0), issues.sweep(pass(66)));
      // The PRESENT dropped the sighting: the next ABSENT starts over.
      login(runner, LoginPresence.ABSENT, LoginPresence.ABSENT, 16);
      assertEquals(new LoginIssues.Pass(0, 0), issues.sweep(pass(71)));
      login(runner, LoginPresence.PRESENT, LoginPresence.ABSENT, 22);
      assertEquals(new LoginIssues.Pass(0, 0), issues.sweep(pass(77)));
      assertTrue(desk.opened().isEmpty());
      assertTrue(rows().isEmpty());
    }
  }

  @Test
  void absentOnTwoProbesTheConfirmationApartFilesExactlyOneIssue() throws Exception {
    try (FakeTargetRunner runner = servingRunner()) {
      login(runner, LoginPresence.ABSENT, LoginPresence.ABSENT, 0);
      assertEquals(new LoginIssues.Pass(0, 0), issues.sweep(pass(0)));
      login(runner, LoginPresence.ABSENT, LoginPresence.ABSENT, 5);
      assertEquals(new LoginIssues.Pass(0, 0), issues.sweep(pass(5)), "5 minutes is not 10");
      login(runner, LoginPresence.ABSENT, LoginPresence.ABSENT, 10);
      assertEquals(new LoginIssues.Pass(1, 0), issues.sweep(pass(10)));
      login(runner, LoginPresence.ABSENT, LoginPresence.ABSENT, 15);
      assertEquals(new LoginIssues.Pass(0, 0), issues.sweep(pass(15)));
      assertEquals(1, desk.opened().size());
      assertEquals(1, rows().size());
    }
  }

  @Test
  void aDisconnectedTargetFilesNothingAndADeletedOnesIssueResolves() throws Exception {
    try (FakeTargetRunner runner = servingRunner()) {
      login(runner, LoginPresence.ABSENT, LoginPresence.PRESENT, 0);
      assertEquals(new LoginIssues.Pass(0, 0), issues.sweep(pass(0)));
      login(runner, LoginPresence.ABSENT, LoginPresence.PRESENT, 10);
      assertEquals(new LoginIssues.Pass(1, 0), issues.sweep(pass(10)));
    }
    UUID other = UUID.randomUUID();
    TargetRows.target(other, "away", 4, "target-runner-client-away", false);
    QuarkusTransaction.requiringNew()
        .run(() -> Target.<Target>findById(other).loginClaude = LoginValue.ABSENT);
    QuarkusTransaction.requiringNew().run(() -> Target.deleteById(target));

    LoginIssues.Pass pass = issues.sweep(pass(20));
    assertEquals(0, pass.opened(), "a target without a connection reads a stale probe");
    assertEquals(1, pass.resolved());
    assertTrue(desk.resolved().get(0).reason().startsWith("Target lab was deleted"));
  }

  @Test
  void aTargetThatRunsOnlyCiFilesNothing() throws Exception {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Target row = Target.findById(target);
              row.maxWorkspace = 0;
              row.maxDesk = 0;
              row.maxAgent = 0;
            });
    try (FakeTargetRunner runner = servingRunner()) {
      login(runner, LoginPresence.ABSENT, LoginPresence.ABSENT, 0);
      assertEquals(new LoginIssues.Pass(0, 0), issues.sweep(pass(0)));
      login(runner, LoginPresence.ABSENT, LoginPresence.ABSENT, 10);
      assertEquals(new LoginIssues.Pass(0, 0), issues.sweep(pass(10)));
    }
  }

  @Test
  void aDeadEgressLoginIsOneIssueNamingATargetToSignInOn() throws Exception {
    try (FakeTargetRunner runner = servingRunner()) {
      login(runner, LoginPresence.ABSENT, LoginPresence.ABSENT, 0);
      egress.answer(Optional.of(new EgressClaudeLogin.State(true, false, "invalid_grant (400)")));
      assertEquals(new LoginIssues.Pass(0, 0), issues.sweep(pass(0)), "sighted, not confirmed");

      assertEquals(new LoginIssues.Pass(1, 0), issues.sweep(pass(10)));
      FakeLoginIssueDesk.Opened opened = desk.opened().get(0);
      assertEquals("Sign claude in again: qits-egress's login is dead", opened.title());
      assertTrue(opened.description().contains("invalid_grant (400)"), opened.description());
      assertTrue(opened.description().endsWith(COMMAND), opened.description());
      assertTrue(opened.description().length() <= 280);
      assertEquals(LoginIssue.EGRESS, rows().get(0).subject);

      // A refresh error alone, the access token not yet expired: still the one egress case.
      egress.answer(Optional.of(new EgressClaudeLogin.State(true, true, "x".repeat(400))));
      assertEquals(new LoginIssues.Pass(0, 0), issues.sweep(pass(15)));

      // qits-egress not answering decides nothing about it, and files no per-target issue.
      egress.answer(Optional.empty());
      assertEquals(new LoginIssues.Pass(0, 0), issues.sweep(pass(20)));
      login(runner, LoginPresence.ABSENT, LoginPresence.ABSENT, 30);
      assertEquals(new LoginIssues.Pass(0, 0), issues.sweep(pass(30)));
      assertEquals(1, desk.opened().size());

      // Resolving is not confirmed: the first usable reading resolves it.
      egress.answer(Optional.of(new EgressClaudeLogin.State(true, true, null)));
      login(runner, LoginPresence.PRESENT, LoginPresence.ABSENT, 35);
      assertEquals(new LoginIssues.Pass(0, 1), issues.sweep(pass(35)));
      assertTrue(
          desk.resolved().get(desk.resolved().size() - 1)
              .reason()
              .startsWith("qits-egress holds a usable claude login again"));
    }
  }

  @Test
  void aDeadEgressLoginForOnePassFilesNothing() throws Exception {
    try (FakeTargetRunner runner = servingRunner()) {
      login(runner, LoginPresence.PRESENT, LoginPresence.ABSENT, 0);
      egress.answer(Optional.of(new EgressClaudeLogin.State(true, true, "connect timed out")));
      assertEquals(new LoginIssues.Pass(0, 0), issues.sweep(pass(0)));
      egress.answer(Optional.of(new EgressClaudeLogin.State(true, true, null)));
      assertEquals(new LoginIssues.Pass(0, 0), issues.sweep(pass(5)));
      // The usable pass dropped the sighting: a dead one 15 minutes after the first starts over.
      egress.answer(Optional.of(new EgressClaudeLogin.State(true, true, "connect timed out")));
      assertEquals(new LoginIssues.Pass(0, 0), issues.sweep(pass(15)));
      egress.answer(Optional.of(new EgressClaudeLogin.State(true, true, null)));
      assertEquals(new LoginIssues.Pass(0, 0), issues.sweep(pass(20)));
      assertTrue(desk.opened().isEmpty());
      assertTrue(rows().isEmpty());
    }
  }

  @Test
  void aDeadEgressLoginSustainedForTheConfirmationFilesOneIssue() throws Exception {
    try (FakeTargetRunner runner = servingRunner()) {
      login(runner, LoginPresence.PRESENT, LoginPresence.ABSENT, 0);
      egress.answer(Optional.of(new EgressClaudeLogin.State(true, false, null)));
      assertEquals(new LoginIssues.Pass(0, 0), issues.sweep(pass(0)));
      assertEquals(new LoginIssues.Pass(0, 0), issues.sweep(pass(5)), "5 minutes is not 10");
      assertEquals(new LoginIssues.Pass(1, 0), issues.sweep(pass(10)));
      assertEquals(new LoginIssues.Pass(0, 0), issues.sweep(pass(15)));
      assertEquals(1, desk.opened().size());
      assertEquals(LoginIssue.EGRESS, rows().get(0).subject);
    }
  }

  @Test
  void anIssueQitsProjectsCouldNotTakeIsFiledOnTheNextPass() throws Exception {
    try (FakeTargetRunner runner = servingRunner()) {
      login(runner, LoginPresence.ABSENT, LoginPresence.ABSENT, 0);
      assertEquals(new LoginIssues.Pass(0, 0), issues.sweep(pass(0)));
      login(runner, LoginPresence.ABSENT, LoginPresence.ABSENT, 10);
      desk.failing(true);
      assertEquals(new LoginIssues.Pass(0, 0), issues.sweep(pass(10)));
      assertTrue(rows().isEmpty());
      desk.failing(false);
      // Confirmed once, still wanted: filed without another probe.
      assertEquals(new LoginIssues.Pass(1, 0), issues.sweep(pass(15)));
      assertNull(rows().get(0).resolvedAt);
    }
  }
}
