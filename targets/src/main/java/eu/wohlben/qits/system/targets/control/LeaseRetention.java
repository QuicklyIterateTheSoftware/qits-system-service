package eu.wohlben.qits.system.targets.control;

import eu.wohlben.qits.system.targets.entity.Lease;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import java.time.Duration;
import java.time.Instant;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * <b>An ENDED lease is collected once its retention has passed</b> (qits-3035). Nothing removed
 * them before: on 2026-12-03 the table held 24,566 leases, 23,855 of them qits-ci's ENDED ones (193
 * MB of spec and detail), and qits-ci's reconcile listed them all every 30 s until this heap was full
 * and the listing timed out.
 *
 * <p>Every {@code qits.system.leases.gc-interval}, each ENDED lease of every owner whose {@code
 * ended_at} (else {@code requested_at}) is older than {@code qits.system.leases.ended-retention}
 * is deleted, {@code gc-batch} rows per transaction, so the pass never holds a long one.
 *
 * <p><b>One ENDED lease per target and slot type is kept however old it is</b>: the most recently
 * granted one, which {@link TargetAllocation#lastChargesInTransaction} and {@link
 * TargetAllocation#newestChargeInTransaction} price that type's reservations and {@code
 * slots_by_memory} at. Deleting it would price the type at 0 and let placement overcommit memory.
 * Nothing else names a lease row: {@code target_audit.lease_id} is not a foreign key, and a work
 * volume is keyed by its work key, not by a lease.
 *
 * <p>{@link #collect} takes the clock, which is how the suite drives it.
 */
@ApplicationScoped
public class LeaseRetention {

  private static final Logger LOG = Logger.getLogger(LeaseRetention.class);

  /**
   * One batch: ENDED past the cutoff, never the newest granted lease of its target and slot type —
   * the {@code distinct on} {@link TargetAllocation#lastChargesInTransaction} reads.
   */
  static final String DELETE_BATCH =
      "with priced as ("
          + " select distinct on (target_id, slot_type) id from lease"
          + " where target_id is not null and granted_at is not null"
          + " order by target_id, slot_type, granted_at desc, id desc)"
          + " delete from lease where id in ("
          + " select id from lease"
          + " where state = 'ENDED' and coalesce(ended_at, requested_at) < :cutoff"
          + " and id not in (select id from priced)"
          + " limit :batch)";

  @ConfigProperty(name = "qits.system.leases.ended-retention")
  Duration retention;

  @ConfigProperty(name = "qits.system.leases.gc-batch")
  int batch;

  @Scheduled(
      every = "{qits.system.leases.gc-interval}",
      delayed = "{qits.system.leases.gc-delay}",
      concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
  void tick() {
    collect(Instant.now());
  }

  /** One pass as of {@code now}: the number of ENDED leases deleted. Never throws. */
  public int collect(Instant now) {
    Instant cutoff = now.minus(retention);
    int total = 0;
    try {
      while (true) {
        int deleted =
            QuarkusTransaction.requiringNew()
                .call(
                    () ->
                        Lease.getEntityManager()
                            .createNativeQuery(DELETE_BATCH)
                            .setParameter("cutoff", cutoff)
                            .setParameter("batch", batch)
                            .executeUpdate());
        total += deleted;
        if (deleted < batch) {
          break;
        }
      }
    } catch (RuntimeException e) {
      LOG.warnf(e, "Could not collect ENDED leases older than %s; the next pass tries again", cutoff);
    }
    if (total > 0) {
      LOG.infof("Collected %d ENDED lease(s) that ended before %s", total, cutoff);
    }
    return total;
  }
}
