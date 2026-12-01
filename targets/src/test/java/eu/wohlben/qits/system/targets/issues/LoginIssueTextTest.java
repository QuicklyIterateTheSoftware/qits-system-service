package eu.wohlben.qits.system.targets.issues;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.system.targets.entity.LoginIssue;
import eu.wohlben.qits.system.targets.entity.LoginValue;
import eu.wohlben.qits.system.targets.entity.Target;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * What a sign-in issue says and when it resolves (qits-2904), as pure functions: at most 280
 * characters, the target and the harness named, and the command whole, ready to paste.
 */
class LoginIssueTextTest {

  private static Target target(String name) {
    Target target = new Target();
    target.id = UUID.randomUUID();
    target.name = name;
    target.slotsTotal = 2;
    target.clientId = "target-runner-" + name;
    target.loginClaude = LoginValue.ABSENT;
    target.loginKimi = LoginValue.ABSENT;
    target.loginCheckedAt = Instant.parse("2026-11-30T21:39:46.625056Z");
    return target;
  }

  @Test
  void aTargetsIssueNamesTargetAndHarnessAndEndsWithTheWholeCommand() {
    LoginIssues.Case wants = LoginIssues.targetCase(target("workstation"), "kimi");
    assertEquals("Sign kimi in on target workstation", wants.title());
    assertEquals(
        "Target workstation has no kimi login: it reads ABSENT (probed 2026-11-30T21:39:46Z), so its"
            + " workspace, desk and agent leases cannot use kimi. Sign it in:"
            + " `qits targets sign-in --target workstation --harness kimi`",
        wants.description());
    assertTrue(wants.description().length() <= LoginIssues.DESCRIPTION_LIMIT);
  }

  @Test
  void aLongTargetNameDropsTheExplanationBeforeTheCommand() {
    String name = "n".repeat(150);
    String text = LoginIssues.targetCase(target(name), "claude").description();
    assertTrue(text.length() <= LoginIssues.DESCRIPTION_LIMIT, text);
    assertTrue(text.endsWith("`qits targets sign-in --target " + name + " --harness claude`"), text);
  }

  @Test
  void theEgressIssueKeepsTheCommandWholeWhateverTheRefreshErrorSays() {
    EgressClaudeLogin.State dead = new EgressClaudeLogin.State(true, false, "e\n".repeat(500));
    String text = LoginIssues.egressCase(target("localhost"), dead).description();
    assertTrue(text.length() <= LoginIssues.DESCRIPTION_LIMIT, text);
    assertTrue(text.endsWith("`qits targets sign-in --target localhost --harness claude`"), text);
    assertTrue(text.contains("its refresh failed: e e e"), text);

    String expired =
        LoginIssues.egressCase(target("localhost"), new EgressClaudeLogin.State(true, false, null))
            .description();
    assertTrue(expired.contains("(it expired and was not refreshed)"), expired);
  }

  @Test
  void deadIsHeldAndUnusableOrARefreshError() {
    assertTrue(new EgressClaudeLogin.State(true, false, null).dead());
    assertTrue(new EgressClaudeLogin.State(true, true, "invalid_grant").dead());
    assertTrue(!new EgressClaudeLogin.State(true, true, null).dead());
    assertTrue(!new EgressClaudeLogin.State(true, true, " ").dead());
    assertTrue(!new EgressClaudeLogin.State(false, false, null).dead(), "nothing held yet");
  }

  @Test
  void anIssueStaysOpenWhileTheLoginIsAbsentAndResolvesOnPresent() {
    Target lab = target("lab");
    LoginIssue row = new LoginIssue();
    row.subject = LoginIssue.targetSubject(lab.id);
    row.harness = "claude";
    row.targetId = lab.id;
    row.targetName = "lab";
    Map<UUID, Target> targets = Map.of(lab.id, lab);
    List<String> claude = List.of("claude");

    assertNull(LoginIssues.resolution(row, targets, claude, Optional.empty()));
    lab.loginClaude = LoginValue.UNKNOWN;
    assertNull(LoginIssues.resolution(row, targets, claude, Optional.empty()));
    lab.loginClaude = LoginValue.PRESENT;
    assertEquals(
        "Target lab reads claude PRESENT, probed 2026-11-30T21:39:46Z.",
        LoginIssues.resolution(row, targets, claude, Optional.empty()));
  }

  @Test
  void anIssueResolvesWhenItsTargetNoLongerRunsAgentLeases() {
    Target lab = target("lab");
    LoginIssue row = new LoginIssue();
    row.subject = LoginIssue.targetSubject(lab.id);
    row.harness = "claude";
    row.targetId = lab.id;
    row.targetName = "lab";
    lab.reservedCi = 2;
    String reason =
        LoginIssues.resolution(row, Map.of(lab.id, lab), List.of("claude"), Optional.empty());
    assertTrue(reason.startsWith("Target lab runs no workspace, desk or agent lease any more"), reason);
  }

  @Test
  void theEgressIssueResolvesOnlyOnAUsableLogin() {
    LoginIssue row = new LoginIssue();
    row.subject = LoginIssue.EGRESS;
    row.harness = "claude";
    row.targetName = "localhost";
    Map<UUID, Target> none = Map.of();
    List<String> claude = List.of("claude");
    assertNull(LoginIssues.resolution(row, none, claude, Optional.empty()));
    assertNull(
        LoginIssues.resolution(
            row, none, claude, Optional.of(new EgressClaudeLogin.State(true, true, "x"))));
    assertNull(
        LoginIssues.resolution(
            row, none, claude, Optional.of(new EgressClaudeLogin.State(false, false, null))));
    String reason =
        LoginIssues.resolution(
            row, none, claude, Optional.of(new EgressClaudeLogin.State(true, true, null)));
    assertTrue(reason.startsWith("qits-egress holds a usable claude login again, seen "), reason);
    assertTrue(reason.endsWith("(the issue named target localhost)."), reason);
  }
}
