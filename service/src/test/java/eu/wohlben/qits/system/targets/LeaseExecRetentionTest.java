package eu.wohlben.qits.system.targets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import eu.wohlben.qits.system.targets.control.LeaseExecRetention;
import eu.wohlben.qits.system.targets.entity.LeaseExec;
import eu.wohlben.qits.system.targets.entity.LeaseState;
import eu.wohlben.qits.system.targets.entity.SlotType;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Ended commands are collected after their retention (PT24H), the newest 100 of each lease kept
 * (qits-3545). {@link LeaseExecRetention#collect} is handed the instant it judges by.
 */
@QuarkusTest
class LeaseExecRetentionTest {

  private static final Instant NOW = Instant.parse("2026-12-10T12:00:00Z");

  @Inject LeaseExecRetention retention;

  private UUID target;

  @BeforeEach
  void standUp() {
    TargetRows.clear();
    target = UUID.randomUUID();
    TargetRows.target(target, "lab", 4, null, false);
  }

  private UUID lease() {
    UUID id = UUID.randomUUID();
    TargetRows.lease(id, SlotType.RELEASE, "qits-release", "ref-" + id, LeaseState.RUNNING, target);
    return id;
  }

  /** A command of {@code lease} made at {@code createdAt}, in {@code state}, ended at {@code endedAt}. */
  private static LeaseExec command(
      UUID lease, String state, Instant createdAt, Instant endedAt) {
    LeaseExec row = new LeaseExec();
    row.id = UUID.randomUUID();
    row.leaseId = lease;
    row.argv = "[\"true\"]";
    row.envKeys = "[]";
    row.state = state;
    row.createdAt = createdAt;
    row.startedAt = createdAt;
    row.endedAt = endedAt;
    return row;
  }

  private static void persist(List<LeaseExec> rows) {
    QuarkusTransaction.requiringNew().run(() -> rows.forEach(r -> r.persist()));
  }

  private static LeaseExec find(UUID id) {
    return QuarkusTransaction.requiringNew().call(() -> LeaseExec.findById(id));
  }

  @Test
  void anEndedCommandPastItsRetentionIsCollectedAndTheNewestOfEachLeaseStay() {
    UUID preparer = lease();
    Instant old = NOW.minus(Duration.ofDays(3));
    List<LeaseExec> rows = new ArrayList<>();
    // the oldest: RUNNING for three days, never collected
    LeaseExec stillRunning = command(preparer, LeaseExec.RUNNING, old, null);
    rows.add(stillRunning);
    // 102 commands that ended two days ago, one minute apart
    List<LeaseExec> ended = new ArrayList<>();
    for (int i = 0; i < 102; i++) {
      Instant made = old.plus(Duration.ofMinutes(i + 1));
      ended.add(command(preparer, LeaseExec.EXITED, made, NOW.minus(Duration.ofDays(2))));
    }
    rows.addAll(ended);
    // the newest: failed an hour ago, inside the retention
    LeaseExec recent =
        command(preparer, LeaseExec.FAILED, NOW.minus(Duration.ofHours(2)), NOW.minus(Duration.ofHours(1)));
    rows.add(recent);
    // a lease with one old command: it is among the newest of its lease, so it stays
    UUID quiet = lease();
    LeaseExec only = command(quiet, LeaseExec.CANCELLED, old, old);
    rows.add(only);
    // never started (no end time): judged by when it was asked for
    UUID third = lease();
    List<LeaseExec> unended = new ArrayList<>();
    for (int i = 0; i < 101; i++) {
      LeaseExec row = command(third, LeaseExec.FAILED, old.plus(Duration.ofMinutes(i)), null);
      row.startedAt = null;
      unended.add(row);
    }
    rows.addAll(unended);
    persist(rows);

    // the preparer's newest 100 are `recent` and the 99 newest ended ones; three ended ones go
    assertEquals(4, retention.collect(NOW));
    for (int i = 0; i < 3; i++) {
      assertNull(find(ended.get(i).id), "ended two days ago and not among the newest 100");
    }
    assertNotNull(find(ended.get(3).id), "the oldest of the newest 100");
    assertNotNull(find(stillRunning.id), "a RUNNING command is never collected");
    assertNotNull(find(recent.id), "ended an hour ago: inside the retention");
    assertNotNull(find(only.id), "the newest of its lease");
    assertNull(find(unended.get(0).id), "asked for three days ago, never ended");
    assertNotNull(find(unended.get(1).id));

    assertEquals(0, retention.collect(NOW), "a second pass finds nothing more");
    assertEquals(
        2 + 100 + 100,
        QuarkusTransaction.requiringNew().call(() -> LeaseExec.count()).intValue());
  }
}
