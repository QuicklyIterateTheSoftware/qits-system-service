package eu.wohlben.qits.system.targets;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import eu.wohlben.qits.system.targets.entity.TargetAudit;
import eu.wohlben.qits.system.targets.events.TargetLeaseChanged;
import eu.wohlben.qits.systemrunner.protocol.Estate;
import eu.wohlben.qits.systemrunner.protocol.HealthCheck;
import eu.wohlben.qits.systemrunner.protocol.LeaseReport;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A GRANTED lease its runner never starts is settled (qits-3565), on the sweep's clock. The
 * incident: on 2026-12-08 qits-laptop held one connection and pulled its CI images over it, while
 * the RELEASE leases granted to it in the same window sat GRANTED for up to 52 minutes and no pass
 * of {@link LeaseEndingDeadline} reached them — a GRANTED lease with a work key was never settled,
 * and none on a connected target. {@link FakeTargetRunner} reports nothing unless told to, so it is
 * that silent runner.
 *
 * <p>The deadline and grace are the deployed ones, {@code granted-deadline} PT30M and {@code
 * granted-grace} PT5M; the sweeps run on a clock that starts at the lease's real grant.
 */
@QuarkusTest
class LeaseGrantedDeadlineTest {

  private static final String BEARER = "Bearer runner-client-token";

  private static final String CLIENT = "target-runner-client-lab";

  private static final Duration DEADLINE = Duration.ofMinutes(30);

  private static final Duration GRACE = Duration.ofMinutes(5);

  private static final Duration ABSENT = Duration.ofMinutes(30);

  private static final long GIB = 1024L * 1024 * 1024;

  private static final String RELEASE_IMAGE =
      "registry.qits.wohlben.eu/qits/build-images/maven:2026.1";

  @TestHTTPResource("/")
  URI base;

  @Inject ContractBearers bearers;

  @Inject LeaseEndingDeadline deadline;

  @Inject TargetAllocation allocation;

  @Inject TargetPresence presence;

  @Inject RecordingEventBus bus;

  private UUID target;

  @BeforeEach
  void standUp() {
    TargetRows.clear();
    bearers.reset();
    target = UUID.randomUUID();
    TargetRows.target(target, "lab", 0, CLIENT, true);
    TargetRows.memory(target, 16 * GIB, null);
    releaseMemory(target, 8000);
    bearers.grant(BEARER, CLIENT, "qits:target-runner");
  }

  @AfterEach
  void disarm() {
    bearers.reset();
  }

  // --- the setup ---------------------------------------------------------------------------------

  /** Dials, says hello with 4 slots, passes the first health check. */
  private FakeTargetRunner greetedRunner() throws InterruptedException {
    FakeTargetRunner runner = FakeTargetRunner.dial(base, BEARER);
    runner.hello(4, "qits-system-runner-dot-claude-lab");
    runner.await(Ack.class);
    runner.await(Quarantined.class);
    runner.await(Estate.class);
    HealthCheck check = runner.await(HealthCheck.class);
    runner.healthChecked(check.requestId(), true);
    runner.await(Reinstated.class);
    assertEquals(4, runner.await(Ack.class).slots());
    return runner;
  }

  /** The same runner dialling again inside the reconnect grace. */
  private FakeTargetRunner redialled() throws InterruptedException {
    FakeTargetRunner runner = FakeTargetRunner.dial(base, BEARER);
    runner.hello(4, "qits-system-runner-dot-claude-lab");
    runner.await(Ack.class);
    await(() -> presence.connected(target), "the redialled runner was never served");
    return runner;
  }

  private static void releaseMemory(UUID id, int mb) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Target row = Target.findById(id);
              row.maxReleaseMemory = mb;
            });
  }

  private static void workKey(UUID lease, String workKey) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Lease row = Lease.findById(lease);
              row.workKey = workKey;
            });
  }

  private static void grantedAt(UUID lease, Instant at) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Lease row = Lease.findById(lease);
              row.grantedAt = at;
            });
  }

  /** A RELEASE lease of qits-release with work key {@code workKey}, as its owner asks for one. */
  private static UUID releaseLease(String ownerRef, String workKey) {
    return UUID.fromString(
        given()
            .header("Authorization", ContractBearers.bearer("dev-qits-release", "qits:system"))
            .contentType("application/json")
            .body(
                "{\"slotType\":\"RELEASE\",\"ownerRef\":\""
                    + ownerRef
                    + "\",\"spec\":{\"image\":\""
                    + RELEASE_IMAGE
                    + "\",\"user\":\"1001\",\"limits\":{\"memory\":\"64g\"}},\"workKey\":\""
                    + workKey
                    + "\",\"releaseMemory\":1024}")
            .post("/system/api/leases")
            .then()
            .statusCode(201)
            .extract()
            .path("id"));
  }

  private static UUID ciLease(String ownerRef) {
    return UUID.fromString(
        LeaseDoorsTest.lease("dev-qits-ci", "CI", ownerRef, LeaseDoorsTest.CI_IMAGE, "")
            .then()
            .statusCode(201)
            .extract()
            .path("id"));
  }

  /** Runs a pass and answers the lease's grant instant once it is GRANTED on the target. */
  private Instant grantedOnTarget(UUID id) {
    allocation.pass();
    Lease granted = TargetRows.reload(id);
    assertEquals(LeaseState.GRANTED, granted.state, granted.detail);
    assertEquals(target, granted.targetId);
    assertNull(granted.detail, "nothing reported since the grant");
    return granted.grantedAt;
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

  private static boolean nothing(LeaseEndingDeadline.Swept swept) {
    return swept.nudged().isEmpty()
        && swept.ended().isEmpty()
        && swept.requeued().isEmpty()
        && swept.quarantined().isEmpty()
        && swept.abandoned().isEmpty()
        && swept.failed().isEmpty();
  }

  /**
   * The nudge: the estate again, listing the lease, and a health check, which passes and is settled
   * before the test sweeps again.
   */
  private void nudged(FakeTargetRunner runner, UUID id) throws InterruptedException {
    runner.await(
        Estate.class, e -> e.leases().stream().anyMatch(l -> l.leaseId().equals(id.toString())));
    HealthCheck check = runner.await(HealthCheck.class);
    runner.healthChecked(check.requestId(), true);
    awaitHealthCheck(check.requestId());
  }

  private void awaitHealthCheck(String requestId) throws InterruptedException {
    await(
        () -> {
          String health = TargetRows.reloadTarget(target).health;
          return health != null && health.contains(requestId);
        },
        "health check " + requestId + " never settled");
  }

  private void notQuarantined() {
    Target row = TargetRows.reloadTarget(target);
    assertFalse(row.quarantined(), row.quarantineReason);
    assertNull(row.unstartedLeaseId);
  }

  /** A target no runner ever greeted keeps its first quarantine, and records no unstarted lease. */
  private void quarantinedOnlyAwaitingItsFirstCheck() {
    Target row = TargetRows.reloadTarget(target);
    assertEquals("awaiting first health check", row.quarantineReason);
    assertNull(row.unstartedLeaseId);
  }

  // --- the cases ---------------------------------------------------------------------------------

  @Test
  void aReleaseLeaseOnAConnectedSilentRunnerIsNudgedThenItsTargetQuarantinedAndTheLeaseFailed()
      throws Exception {
    try (FakeTargetRunner runner = greetedRunner()) {
      UUID id = releaseLease("rr-1", "rel-x");
      Instant grantedAt = grantedOnTarget(id);

      assertTrue(
          nothing(deadline.sweep(grantedAt.plus(DEADLINE).minusSeconds(1))),
          "inside the deadline nothing happens");
      Instant due = grantedAt.plus(DEADLINE);
      LeaseEndingDeadline.Swept first = deadline.sweep(due);
      assertEquals(List.of(id), first.nudged());
      assertTrue(first.failed().isEmpty() && first.quarantined().isEmpty());
      nudged(runner, id);
      assertEquals(LeaseState.GRANTED, TargetRows.reload(id).state);

      assertTrue(nothing(deadline.sweep(due.plus(GRACE).minusSeconds(1))), "its grace");

      // The runner says nothing: no inventory, no report.
      Instant settled = due.plus(GRACE);
      LeaseEndingDeadline.Swept swept = deadline.sweep(settled);
      assertEquals(List.of(target), swept.quarantined());
      assertEquals(List.of(id), swept.failed());
      assertTrue(swept.requeued().isEmpty(), "a work key is never queued again");

      String reason = deadline.ignoredItsGrant(id);
      assertEquals(
          "its runner did not start lease " + id + " within PT30M of its grant", reason);
      Target row = TargetRows.reloadTarget(target);
      assertTrue(row.quarantined());
      assertEquals(reason, row.quarantineReason);
      assertEquals(id, row.unstartedLeaseId);
      assertEquals(grantedAt, row.unstartedLeaseGrantedAt);
      assertEquals(settled, row.unstartedLeaseAt);
      assertEquals(reason, runner.await(Quarantined.class, q -> reason.equals(q.reason())).reason());

      String detail = "target lab did not start the lease within PT30M (granted " + grantedAt + ")";
      Lease failed = TargetRows.reload(id);
      assertEquals(LeaseState.FAILED, failed.state);
      assertEquals(detail, failed.detail);
      assertEquals(settled, failed.endedAt);
      List<TargetAudit> audit = TargetRows.audit(id);
      assertEquals(1, audit.size());
      assertEquals("LEASE_GRANTED_DEADLINE", audit.get(0).operation);
      assertEquals("qits-system", audit.get(0).actor);
      assertEquals("FAILED", audit.get(0).outcome);
      assertEquals(target, audit.get(0).targetId);
      assertEquals(detail, audit.get(0).detail);
      JsonNode args = new ObjectMapper().readTree(audit.get(0).args);
      assertEquals("GRANTED", args.path("from").asText(), audit.get(0).args);
      assertEquals("FAILED", args.path("to").asText(), audit.get(0).args);
      assertEquals(
          "FAILED",
          bus.await(
                  TargetLeaseChanged.class,
                  e -> e.leaseId().equals(id.toString()) && detail.equals(e.detail()),
                  1,
                  Duration.ZERO)
              .get(0)
              .state());
      assertTrue(nothing(deadline.sweep(settled.plus(GRACE))), "a FAILED lease is settled");

      // The target's view names the lease; the gating starts check keeps the quarantine through
      // its cool-off, whatever the runner's own checks say.
      given()
          .header("Authorization", ContractBearers.bearer("an-operator", "qits:admin"))
          .get("/system/api/targets/" + target)
          .then()
          .statusCode(200)
          .body("unstartedLease.leaseId", equalTo(id.toString()))
          .body("unstartedLease.grantedAt", equalTo(grantedAt.toString()))
          .body("unstartedLease.settledAt", equalTo(settled.toString()));
      String requestId =
          given()
              .header("Authorization", ContractBearers.bearer("an-operator", "qits:admin"))
              .post("/system/api/targets/" + target + "/healthcheck")
              .then()
              .statusCode(202)
              .extract()
              .path("requestId");
      runner.await(HealthCheck.class, c -> c.requestId().equals(requestId));
      runner.healthChecked(requestId, true);
      awaitHealthCheck(requestId);
      Target checked = TargetRows.reloadTarget(target);
      assertFalse(checked.lastHealthCheckOk);
      assertTrue(checked.quarantined(), "starts gates");
      JsonNode starts = null;
      for (JsonNode check : new ObjectMapper().readTree(checked.health).path("checks")) {
        if ("starts".equals(check.path("name").asText())) {
          starts = check;
        }
      }
      assertNotNull(starts, checked.health);
      assertFalse(starts.path("ok").asBoolean());
      assertTrue(
          starts.path("detail").asText().startsWith("its runner did not start lease " + id),
          starts.toString());
      assertTrue(checked.quarantineReason.contains("starts: "), checked.quarantineReason);
    }
  }

  @Test
  void aCiLeaseOnAConnectedSilentRunnerIsQueuedAgainAvoidingThatTarget() throws Exception {
    try (FakeTargetRunner runner = greetedRunner()) {
      UUID id = ciLease("run-1");
      Instant grantedAt = grantedOnTarget(id);

      Instant due = grantedAt.plus(DEADLINE);
      assertEquals(List.of(id), deadline.sweep(due).nudged());
      nudged(runner, id);

      LeaseEndingDeadline.Swept swept = deadline.sweep(due.plus(GRACE));
      assertEquals(List.of(target), swept.quarantined());
      assertEquals(List.of(id), swept.requeued());
      assertTrue(swept.failed().isEmpty());

      Lease queued = TargetRows.reload(id);
      assertEquals(LeaseState.QUEUED, queued.state);
      assertNull(queued.targetId);
      assertNull(queued.grantedAt);
      assertEquals(target, queued.avoidTargetId, "placed elsewhere first");
      String detail =
          "target lab did not start the lease (granted " + grantedAt + "); queued again";
      assertEquals(detail, queued.detail);
      TargetAudit audit = TargetRows.audit(id).get(0);
      assertEquals("LEASE_REQUEUED", audit.operation);
      assertEquals(detail, audit.detail);
      assertTrue(TargetRows.reloadTarget(target).quarantined());
      assertEquals(id, TargetRows.reloadTarget(target).unstartedLeaseId);
    }
  }

  @Test
  void aLeaseThatReportedStartingWithADetailIsLeftAlone() throws Exception {
    try (FakeTargetRunner runner = greetedRunner()) {
      UUID id = ciLease("run-1");
      Instant grantedAt = grantedOnTarget(id);
      runner.inventory(
          List.of(
              new LeaseReport(
                  id.toString(),
                  eu.wohlben.qits.systemrunner.protocol.LeaseState.STARTING,
                  null,
                  null,
                  "pulling registry.qits.wohlben.eu/qits/build-images/ci-slot:2026.1")),
          List.of());
      await(() -> TargetRows.reload(id).detail != null, "the STARTING detail never arrived");

      Instant due = grantedAt.plus(DEADLINE);
      assertTrue(nothing(deadline.sweep(due)), "a lease making progress is not nudged");
      assertTrue(nothing(deadline.sweep(due.plus(GRACE))));
      assertTrue(nothing(deadline.sweep(due.plus(Duration.ofHours(6)))));
      Lease row = TargetRows.reload(id);
      assertEquals(LeaseState.GRANTED, row.state);
      assertEquals(target, row.targetId);
      assertTrue(TargetRows.audit(id).isEmpty());
      notQuarantined();
    }
  }

  @Test
  void aLeaseThatStartedBeforeTheGraceIsLeftAlone() throws Exception {
    try (FakeTargetRunner runner = greetedRunner()) {
      UUID id = ciLease("run-1");
      Instant grantedAt = grantedOnTarget(id);

      Instant due = grantedAt.plus(DEADLINE);
      assertEquals(List.of(id), deadline.sweep(due).nudged());
      nudged(runner, id);
      // The nudge worked: the runner starts it.
      runner.inventory(
          List.of(
              FakeTargetRunner.report(
                  id.toString(), eu.wohlben.qits.systemrunner.protocol.LeaseState.RUNNING)),
          List.of());
      await(() -> TargetRows.reload(id).state == LeaseState.RUNNING, "it never started");

      assertTrue(nothing(deadline.sweep(due.plus(GRACE))));
      assertEquals(LeaseState.RUNNING, TargetRows.reload(id).state);
      assertTrue(TargetRows.audit(id).isEmpty());
      notQuarantined();
    }
  }

  @Test
  void aTargetThatRedialledBetweenTheNudgeAndTheGraceIsNudgedAgainNotQuarantined()
      throws Exception {
    UUID id;
    Instant due;
    try (FakeTargetRunner first = greetedRunner()) {
      id = releaseLease("rr-1", "rel-x");
      Instant grantedAt = grantedOnTarget(id);
      due = grantedAt.plus(DEADLINE);
      assertEquals(List.of(id), deadline.sweep(due).nudged());
    }
    // The nudge went to a connection that closed since.
    await(() -> !presence.connected(target), "the server never saw the runner go");

    try (FakeTargetRunner again = redialled()) {
      Instant graced = due.plus(GRACE);
      LeaseEndingDeadline.Swept swept = deadline.sweep(graced);
      assertEquals(List.of(id), swept.nudged(), "the runner that came back is nudged itself");
      assertTrue(swept.quarantined().isEmpty());
      assertTrue(swept.failed().isEmpty());
      assertEquals(LeaseState.GRANTED, TargetRows.reload(id).state);
      notQuarantined();
      again.await(
          Estate.class, e -> e.leases().stream().anyMatch(l -> l.leaseId().equals(id.toString())));

      assertTrue(nothing(deadline.sweep(graced.plus(GRACE).minusSeconds(1))), "its own grace");

      // That runner — nudged on its own connection, and still silent — ignored it.
      LeaseEndingDeadline.Swept ignored = deadline.sweep(graced.plus(GRACE));
      assertEquals(List.of(target), ignored.quarantined());
      assertEquals(List.of(id), ignored.failed());
      assertEquals(deadline.ignoredItsGrant(id), TargetRows.reloadTarget(target).quarantineReason);
    }
  }

  @Test
  void aReleaseLeaseGrantedOnATargetAbsentPastTheAbsentDeadlineIsFailedOfflineSince() {
    // No runner has dialled for this target: it is absent since this process started, and the
    // lease was granted then, so the GRANTED deadline is no earlier than the absent one.
    Instant since = presence.absentSince(target).orElseThrow();
    UUID id = UUID.randomUUID();
    TargetRows.lease(id, SlotType.RELEASE, "qits-release", "rr-1", LeaseState.GRANTED, target);
    workKey(id, "rel-x");
    grantedAt(id, since);

    LeaseEndingDeadline.Swept inside = deadline.sweep(since.plus(ABSENT).minusSeconds(1));
    assertTrue(nothing(inside), "inside the absent deadline");
    assertEquals(LeaseState.GRANTED, TargetRows.reload(id).state);

    Instant past = since.plus(ABSENT);
    LeaseEndingDeadline.Swept swept = deadline.sweep(past);
    assertEquals(List.of(id), swept.abandoned());
    assertTrue(swept.failed().isEmpty() && swept.quarantined().isEmpty());
    Lease failed = TargetRows.reload(id);
    assertEquals(LeaseState.FAILED, failed.state);
    assertEquals(LeaseEndingDeadline.offlineSince("lab", since), failed.detail);
    // postgres keeps microseconds and rounds the clock's nanoseconds to them, either way.
    assertTrue(
        Duration.between(past, failed.endedAt).abs().compareTo(Duration.ofNanos(1_000)) < 0,
        past + " vs " + failed.endedAt);
    TargetAudit audit = TargetRows.audit(id).get(0);
    assertEquals("LEASE_ABANDONED", audit.operation);
    assertEquals("FAILED", audit.outcome);
    quarantinedOnlyAwaitingItsFirstCheck();
  }

  @Test
  void aLeaseOnATargetNoConnectionServesIsSettledAtTheDeadlineAndQuarantinesNothing() {
    // Absent since this process started; granted 20 minutes before that, so its GRANTED deadline
    // passes ten minutes into the absence, well inside the absent deadline.
    Instant since = presence.absentSince(target).orElseThrow();
    UUID release = UUID.randomUUID();
    TargetRows.lease(release, SlotType.RELEASE, "qits-release", "rr-1", LeaseState.GRANTED, target);
    workKey(release, "rel-x");
    grantedAt(release, since.minus(Duration.ofMinutes(20)));
    // The deadline counts from the grant as stored: postgres rounds the clock's nanoseconds to
    // microseconds, up as well as down, so it is read back rather than recomputed.
    Instant due = TargetRows.reload(release).grantedAt.plus(DEADLINE);
    assertTrue(nothing(deadline.sweep(due.minusSeconds(1))));
    LeaseEndingDeadline.Swept swept = deadline.sweep(due);
    assertTrue(swept.nudged().isEmpty(), "nobody to nudge");
    assertEquals(List.of(release), swept.failed());
    assertTrue(swept.quarantined().isEmpty());
    assertEquals(LeaseState.FAILED, TargetRows.reload(release).state);
    assertEquals("LEASE_GRANTED_DEADLINE", TargetRows.audit(release).get(0).operation);
    quarantinedOnlyAwaitingItsFirstCheck();
  }
}
