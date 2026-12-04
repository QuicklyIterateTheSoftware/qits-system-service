package eu.wohlben.qits.system.targets;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import eu.wohlben.qits.system.targets.control.LeaseRetention;
import eu.wohlben.qits.system.targets.entity.Lease;
import eu.wohlben.qits.system.targets.entity.LeaseState;
import eu.wohlben.qits.system.targets.entity.SlotType;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * ENDED leases are collected after their retention (PT24H), for every owner, and the listing leaves
 * them out unless they are asked for (qits-3035). {@link LeaseRetention#collect} is handed the
 * instant it judges by; the newest granted lease of each target and slot type is kept, since
 * placement prices reservations at its charge.
 */
@QuarkusTest
class LeaseRetentionTest {

  private static final String API = "/system/api/leases";

  private static final Instant NOW = Instant.parse("2026-12-04T12:00:00Z");

  @Inject LeaseRetention retention;

  @Inject ContractBearers bearers;

  private UUID target;

  @BeforeEach
  void standUp() {
    TargetRows.clear();
    bearers.reset();
    target = UUID.randomUUID();
    TargetRows.target(target, "lab", 4, null, false);
  }

  @AfterEach
  void disarm() {
    bearers.reset();
  }

  /** A lease of {@code ownerApp} on {@code lab}, granted at {@code grantedAt}, ENDED at {@code endedAt}. */
  private UUID lease(
      String ownerApp, SlotType type, LeaseState state, Instant grantedAt, Instant endedAt) {
    UUID id = UUID.randomUUID();
    TargetRows.lease(id, type, ownerApp, "ref-" + id, state, target);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              Lease lease = Lease.findById(id);
              lease.requestedAt = grantedAt;
              lease.grantedAt = grantedAt;
              lease.endedAt = endedAt;
            });
    return id;
  }

  private static Lease find(UUID id) {
    return QuarkusTransaction.requiringNew().call(() -> Lease.findById(id));
  }

  @Test
  void anEndedLeasePastItsRetentionIsCollectedForEveryOwner() {
    Instant old = NOW.minus(Duration.ofDays(3));
    Instant ended = NOW.minus(Duration.ofHours(25));
    // The newest CI and WORKSPACE leases on lab: kept as the type's price.
    UUID ciPrice = lease("qits-ci", SlotType.CI, LeaseState.ENDED, NOW.minus(Duration.ofDays(2)), ended);
    UUID wsPrice =
        lease("qits-workspaces", SlotType.WORKSPACE, LeaseState.ENDED, NOW.minus(Duration.ofDays(2)), ended);
    UUID ciOld = lease("qits-ci", SlotType.CI, LeaseState.ENDED, old, ended);
    UUID wsOld = lease("qits-workspaces", SlotType.WORKSPACE, LeaseState.ENDED, old, ended);
    UUID deskOld = lease("qits-projects", SlotType.DESK, LeaseState.ENDED, old, ended);
    UUID deskPrice = lease("qits-projects", SlotType.DESK, LeaseState.RUNNING, NOW.minus(Duration.ofDays(1)), null);
    UUID ciRecent =
        lease("qits-ci", SlotType.CI, LeaseState.ENDED, old, NOW.minus(Duration.ofHours(23)));
    UUID ciRunning = lease("qits-ci", SlotType.CI, LeaseState.RUNNING, old, null);
    UUID ciFailed = lease("qits-ci", SlotType.CI, LeaseState.FAILED, old, null);

    assertEquals(3, retention.collect(NOW));

    assertNull(find(ciOld), "an ENDED CI lease past the retention is gone");
    assertNull(find(wsOld), "so is qits-workspaces'");
    assertNull(find(deskOld), "and qits-projects', its type priced by the newer RUNNING one");
    assertNotNull(find(ciPrice), "the newest granted CI lease on lab prices CI there");
    assertNotNull(find(wsPrice), "the newest granted WORKSPACE lease on lab prices WORKSPACE there");
    assertNotNull(find(deskPrice));
    assertNotNull(find(ciRecent), "ended 23 h ago: inside the retention");
    assertNotNull(find(ciRunning), "a live lease is never collected");
    assertNotNull(find(ciFailed), "FAILED waits for its owner's end");

    assertEquals(0, retention.collect(NOW), "a second pass finds nothing more");
  }

  @Test
  void anEndedLeaseWithoutAnEndedAtIsJudgedByWhenItWasAskedFor() {
    UUID price = lease("qits-ci", SlotType.CI, LeaseState.ENDED, NOW.minus(Duration.ofHours(1)), null);
    UUID old = lease("qits-ci", SlotType.CI, LeaseState.ENDED, NOW.minus(Duration.ofDays(2)), null);

    assertEquals(1, retention.collect(NOW));

    assertNull(find(old));
    assertNotNull(find(price));
  }

  @Test
  void theListingLeavesEndedLeasesOutUnlessTheyAreAskedFor() {
    Instant at = NOW.minus(Duration.ofHours(1));
    UUID ended = lease("qits-ci", SlotType.CI, LeaseState.ENDED, at, at);
    UUID running = lease("qits-ci", SlotType.CI, LeaseState.RUNNING, at, null);
    UUID exited = lease("qits-ci", SlotType.CI, LeaseState.EXITED, at, null);
    UUID ending = lease("qits-ci", SlotType.CI, LeaseState.ENDING, at, null);

    given()
        .header("Authorization", ContractBearers.bearer("dev-qits-ci", "qits:system"))
        .get(API)
        .then()
        .statusCode(200)
        .body("id", containsInAnyOrder(running.toString(), exited.toString(), ending.toString()));
    given()
        .header("Authorization", ContractBearers.bearer("dev-qits-ci", "qits:system"))
        .queryParam("state", "ENDED")
        .get(API)
        .then()
        .statusCode(200)
        .body("id", containsInAnyOrder(ended.toString()));
    given()
        .header("Authorization", ContractBearers.bearer("dyn-agent", "qits:agent"))
        .get(API)
        .then()
        .statusCode(200)
        .body("$", hasSize(3));
    given()
        .header("Authorization", ContractBearers.bearer("dyn-agent", "qits:agent"))
        .queryParam("state", "ended")
        .get(API)
        .then()
        .statusCode(200)
        .body("$", hasSize(1));
  }
}
