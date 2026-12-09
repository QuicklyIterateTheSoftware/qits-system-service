package eu.wohlben.qits.system.targets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.runner.protocol.Ack;
import eu.wohlben.qits.runner.protocol.Quarantined;
import eu.wohlben.qits.runner.protocol.Reinstated;
import eu.wohlben.qits.system.targets.control.LeaseEndingDeadline;
import eu.wohlben.qits.system.targets.control.TargetAllocation;
import eu.wohlben.qits.system.targets.control.TargetPresence;
import eu.wohlben.qits.system.targets.entity.Lease;
import eu.wohlben.qits.system.targets.entity.LeaseState;
import eu.wohlben.qits.system.targets.entity.SlotType;
import eu.wohlben.qits.system.targets.entity.Target;
import eu.wohlben.qits.system.targets.events.TargetConnectionChanged;
import eu.wohlben.qits.system.targets.runner.TargetRegistry;
import eu.wohlben.qits.systemrunner.protocol.DesiredState;
import eu.wohlben.qits.systemrunner.protocol.Estate;
import eu.wohlben.qits.systemrunner.protocol.HealthCheck;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A target that goes away while one of its leases is ENDING is waited for, not quarantined
 * (qits-2944). The incident: the workstation went to sleep with a CI lease running; its socket
 * stayed open here for about sixteen minutes, because a sleeping machine sends no FIN, so the end
 * of the lease went ENDING, the deadline nudged a dead socket, and at the grace the target was
 * quarantined "for not acting on its estate" — 41 s before the socket finally closed.
 *
 * <p>The registry now drops a connection that sent nothing for {@code silence-limit} (PT1M; its
 * check, {@link TargetRegistry#closeSilent}, takes the clock like {@link LeaseEndingDeadline#sweep}),
 * and the deadline quarantines only the runner its nudge went to. The sweeps here run on a clock
 * that starts at the real now, because the connections they judge are real ones.
 */
@QuarkusTest
class LeaseEndingDisconnectTest {

  private static final String BEARER = "Bearer runner-client-token";

  private static final String CLIENT = "target-runner-client-lab";

  private static final Duration DEADLINE = Duration.ofMinutes(10);

  private static final Duration GRACE = Duration.ofMinutes(2);

  private static final Duration SILENCE = Duration.ofMinutes(1);

  @TestHTTPResource("/")
  URI base;

  @Inject ContractBearers bearers;

  @Inject LeaseEndingDeadline deadline;

  @Inject TargetAllocation allocation;

  @Inject TargetPresence presence;

  @Inject TargetRegistry registry;

  @Inject RecordingEventBus bus;

  private UUID target;

  @BeforeEach
  void standUp() {
    TargetRows.clear();
    bearers.reset();
    target = UUID.randomUUID();
    TargetRows.target(target, "lab", 0, CLIENT, true);
    bearers.grant(BEARER, CLIENT, "qits:target-runner");
  }

  @AfterEach
  void disarm() {
    bearers.reset();
  }

  /** A runner's first connection: hello, then the first health check passes. */
  private FakeTargetRunner greetedRunner() throws InterruptedException {
    FakeTargetRunner runner = FakeTargetRunner.dial(base, BEARER);
    runner.hello(3, "qits-system-runner-dot-claude-lab");
    runner.await(Ack.class);
    runner.await(Quarantined.class);
    runner.await(Estate.class);
    HealthCheck check = runner.await(HealthCheck.class);
    runner.healthChecked(check.requestId(), true);
    runner.await(Reinstated.class);
    runner.await(Ack.class);
    return runner;
  }

  /**
   * The same runner dialling again inside the reconnect grace: no comeback and no quarantine, though
   * it is sent a health check (qits-3565).
   */
  private FakeTargetRunner redialled() throws InterruptedException {
    FakeTargetRunner runner = FakeTargetRunner.dial(base, BEARER);
    runner.hello(3, "qits-system-runner-dot-claude-lab");
    runner.await(Ack.class);
    await(() -> presence.connected(target), "the redialled runner was never served");
    return runner;
  }

  /** The machine goes to sleep: from now on its runner sends nothing, and its socket stays open. */
  private void sleeps(FakeTargetRunner runner) throws InterruptedException {
    assertTrue(presence.connected(target), "an open, silent socket still reads as connected");
    // Another suite's runner left open may be dropped beside it: only this target is asserted.
    assertFalse(
        registry.closeSilent(Instant.now().plus(SILENCE).minusSeconds(5)).contains(target),
        "inside the silence limit nothing is dropped");
    assertTrue(presence.connected(target));
    assertTrue(registry.closeSilent(Instant.now().plus(SILENCE)).contains(target));
    assertFalse(presence.connected(target), "dropped at once, not when the socket closes");
    assertTrue(presence.absentSince(target).isPresent());
    runner.awaitClose();
    assertEquals(TargetRegistry.SILENT, runner.closeReason());
    bus.await(
        TargetConnectionChanged.class,
        e -> e.targetId().equals(target.toString()) && !e.connected(),
        1,
        Duration.ZERO);
    runner.close();
  }

  private static UUID ciLease(String ownerRef) {
    return UUID.fromString(
        LeaseDoorsTest.lease("dev-qits-ci", "CI", ownerRef, LeaseDoorsTest.CI_IMAGE, "")
            .then()
            .statusCode(201)
            .extract()
            .path("id"));
  }

  private void takesWork() throws InterruptedException {
    UUID next = ciLease("run-next");
    allocation.pass();
    await(
        () -> {
          Lease row = TargetRows.reload(next);
          return row.state == LeaseState.GRANTED && target.equals(row.targetId);
        },
        "the target took no work after it came back");
  }

  private void notQuarantined() {
    Target row = TargetRows.reloadTarget(target);
    assertFalse(row.quarantined(), row.quarantineReason);
    assertNull(row.quarantineReason);
  }

  private static void await(BooleanSupplier condition, String what) throws InterruptedException {
    long until = System.currentTimeMillis() + FakeTargetRunner.TIMEOUT.toMillis();
    while (!condition.getAsBoolean()) {
      if (System.currentTimeMillis() > until) {
        throw new AssertionError(what);
      }
      Thread.sleep(25);
    }
  }

  @Test
  void aRunnerThatKeepsSendingFramesIsNeverDroppedAsSilent() throws Exception {
    try (FakeTargetRunner runner = greetedRunner()) {
      Instant before = Instant.now();
      Thread.sleep(20);
      runner.heartbeat();
      await(
          () -> registry.heardAt(target).map(h -> h.isAfter(before)).orElse(false),
          "the heartbeat never arrived");
      assertFalse(
          registry.closeSilent(before.plus(SILENCE)).contains(target),
          "a heartbeat after `before` keeps the connection a full limit past it");
      assertTrue(presence.connected(target));
    }
  }

  @Test
  void aTargetThatSleepsThroughTheDeadlineIsNotQuarantinedAndTakesWorkWhenItComesBack()
      throws Exception {
    UUID ending = UUID.randomUUID();
    Instant since = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    FakeTargetRunner first = greetedRunner();
    TargetRows.ending(ending, SlotType.CI, "qits-ci", "run-1", target, since);
    sleeps(first);

    // Nobody to nudge at the deadline: the lease is settled, the target left as it was.
    LeaseEndingDeadline.Swept swept = deadline.sweep(since.plus(DEADLINE));
    assertTrue(swept.nudged().isEmpty(), "a dropped runner is not nudged");
    assertEquals(List.of(ending), swept.ended());
    assertTrue(swept.quarantined().isEmpty());
    assertEquals(LeaseState.ENDED, TargetRows.reload(ending).state);
    notQuarantined();
    assertTrue(deadline.sweep(since.plus(DEADLINE).plus(GRACE)).quarantined().isEmpty());

    // It wakes: the estate no longer lists the lease, so its runner removes the container.
    try (FakeTargetRunner again = redialled()) {
      Estate estate = again.await(Estate.class);
      assertTrue(
          estate.leases().stream().noneMatch(l -> l.leaseId().equals(ending.toString())),
          "an ENDED lease is nothing on the estate");
      notQuarantined();
      takesWork();
    }
  }

  @Test
  void aTargetThatComesBackDuringEndingReportsTheContainerGoneAndIsNotQuarantined()
      throws Exception {
    UUID ending = UUID.randomUUID();
    Instant since = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    FakeTargetRunner first = greetedRunner();
    TargetRows.ending(ending, SlotType.CI, "qits-ci", "run-1", target, since);
    sleeps(first);

    try (FakeTargetRunner again = redialled()) {
      again.await(
          Estate.class,
          e ->
              e.leases().stream()
                  .anyMatch(
                      l ->
                          l.leaseId().equals(ending.toString())
                              && l.desired() == DesiredState.ENDED));
      // The runner removed the container and says so: the lease ends on its word.
      again.inventory(List.of(), List.of());
      await(
          () -> TargetRows.reload(ending).state == LeaseState.ENDED,
          "the runner's report never ended the lease");
      assertNull(TargetRows.reload(ending).endingNudgedAt);

      LeaseEndingDeadline.Swept swept = deadline.sweep(since.plus(DEADLINE).plus(GRACE));
      assertTrue(swept.ended().isEmpty() && swept.quarantined().isEmpty(), "nothing left to do");
      assertTrue(TargetRows.audit(ending).isEmpty(), "ended by the runner, not the deadline");
      notQuarantined();
      takesWork();
    }
  }

  @Test
  void aLeaseNudgedBeforeTheTargetRedialledIsNudgedAgainAndOnlyThatRunnerIsQuarantined()
      throws Exception {
    UUID ending = UUID.randomUUID();
    Instant since = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    FakeTargetRunner first = greetedRunner();
    TargetRows.ending(ending, SlotType.CI, "qits-ci", "run-1", target, since);

    Instant due = since.plus(DEADLINE);
    assertEquals(List.of(ending), deadline.sweep(due).nudged());
    // The nudge went to a socket whose machine then slept; it never saw it.
    sleeps(first);

    try (FakeTargetRunner again = redialled()) {
      Instant graced = due.plus(GRACE);
      LeaseEndingDeadline.Swept swept = deadline.sweep(graced);
      assertEquals(List.of(ending), swept.nudged(), "the runner that came back is nudged itself");
      assertTrue(swept.ended().isEmpty());
      assertTrue(swept.quarantined().isEmpty());
      Lease nudged = TargetRows.reload(ending);
      assertEquals(LeaseState.ENDING, nudged.state);
      assertEquals(graced, nudged.endingNudgedAt);
      notQuarantined();

      assertTrue(
          deadline.sweep(graced.plus(GRACE).minusSeconds(1)).quarantined().isEmpty(),
          "its own grace");

      // That runner — connected, nudged, and still silent about the lease — has stopped acting on
      // its estate: it is quarantined before the end, as any connected runner is (qits-1829).
      LeaseEndingDeadline.Swept ignored = deadline.sweep(graced.plus(GRACE));
      assertEquals(List.of(ending), ignored.ended());
      assertEquals(List.of(target), ignored.quarantined());
      String reason = LeaseEndingDeadline.ignoredItsEstate(ending);
      assertEquals(reason, TargetRows.reloadTarget(target).quarantineReason);
      assertEquals(reason, again.await(Quarantined.class, q -> reason.equals(q.reason())).reason());
      assertEquals(LeaseState.ENDED, TargetRows.reload(ending).state);
    }
  }

  /**
   * A runner that dropped and dialled again inside the reconnect grace is asked for a health check
   * on its greeting (qits-3565), and quarantines nothing: qits-laptop redialled ten times in ten
   * minutes on 2026-12-08 and was never checked once.
   */
  @Test
  void aRunnerThatReconnectsInsideTheGraceIsSentAHealthCheckAndNotQuarantined() throws Exception {
    FakeTargetRunner first = greetedRunner();
    sleeps(first);
    assertTrue(presence.present(target, Instant.now()), "inside the reconnect grace");

    try (FakeTargetRunner again = redialled()) {
      HealthCheck check = again.await(HealthCheck.class);
      notQuarantined();
      again.healthChecked(check.requestId(), true);
      await(
          () -> {
            Target row = TargetRows.reloadTarget(target);
            return row.health != null && row.health.contains(check.requestId());
          },
          "the health check never settled");
      notQuarantined();
      assertTrue(TargetRows.reloadTarget(target).lastHealthCheckOk);
      takesWork();
    }
  }

  @Test
  void aConnectedRunnerThatMissesTheDeadlineIsStillQuarantined() throws Exception {
    UUID ending = UUID.randomUUID();
    Instant since = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    try (FakeTargetRunner runner = greetedRunner()) {
      TargetRows.ending(ending, SlotType.CI, "qits-ci", "run-1", target, since);
      Instant due = since.plus(DEADLINE);
      assertEquals(List.of(ending), deadline.sweep(due).nudged());
      // It keeps heartbeating and never reports the container gone.
      runner.heartbeat();
      LeaseEndingDeadline.Swept swept = deadline.sweep(due.plus(GRACE));
      assertEquals(List.of(ending), swept.ended());
      assertEquals(List.of(target), swept.quarantined());
      assertTrue(TargetRows.reloadTarget(target).quarantined());
      assertTrue(presence.connected(target), "quarantined, not dropped");
    }
  }
}
