package eu.wohlben.qits.system.targets.control;

import eu.wohlben.qits.system.targets.entity.LeaseExec;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import java.time.Duration;
import java.time.Instant;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * <b>An ended command is collected once its retention has passed</b> (qits-3545). Nothing removed
 * them before: a standing preparer lives for days, and on 2026-12-10 one held 1,742 commands (14 MB
 * in {@code lease_exec}). A command goes with its lease, which a preparer's never does.
 *
 * <p>Every {@code qits.system.leases.gc-interval}, each command that is not RUNNING and that ended
 * (else was asked for) more than {@code qits.system.leases.exec-retention} ago is deleted, {@code
 * gc-batch} rows per transaction. The newest {@code qits.system.leases.exec-keep} commands of each
 * lease are kept however old they are, so a quiet lease still shows what it ran last.
 *
 * <p>A deleted command's key is free again: a start with it starts a new command. qits-release
 * asks for a step's command only while the step runs, which is far inside the retention.
 *
 * <p>{@link #collect} takes the clock, which is how the suite drives it.
 */
@ApplicationScoped
public class LeaseExecRetention {

  private static final Logger LOG = Logger.getLogger(LeaseExecRetention.class);

  /** One batch: ended past the cutoff, never among the newest {@code :keep} of its lease. */
  static final String DELETE_BATCH =
      "delete from lease_exec where id in ("
          + " select id from ("
          + " select id, state, coalesce(ended_at, created_at) as ended,"
          + " row_number() over (partition by lease_id order by created_at desc, id desc) as newest"
          + " from lease_exec) e"
          + " where e.state <> 'RUNNING' and e.ended < :cutoff and e.newest > :keep"
          + " limit :batch)";

  @ConfigProperty(name = "qits.system.leases.exec-retention")
  Duration retention;

  @ConfigProperty(name = "qits.system.leases.exec-keep")
  int keep;

  @ConfigProperty(name = "qits.system.leases.gc-batch")
  int batch;

  @Scheduled(
      every = "{qits.system.leases.gc-interval}",
      delayed = "{qits.system.leases.gc-delay}",
      concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
  void tick() {
    collect(Instant.now());
  }

  /** One pass as of {@code now}: the number of ended commands deleted. Never throws. */
  public int collect(Instant now) {
    Instant cutoff = now.minus(retention);
    int total = 0;
    try {
      while (true) {
        int deleted =
            QuarkusTransaction.requiringNew()
                .call(
                    () ->
                        LeaseExec.getEntityManager()
                            .createNativeQuery(DELETE_BATCH)
                            .setParameter("cutoff", cutoff)
                            .setParameter("keep", keep)
                            .setParameter("batch", batch)
                            .executeUpdate());
        total += deleted;
        if (deleted < batch) {
          break;
        }
      }
    } catch (RuntimeException e) {
      LOG.warnf(e, "Could not collect commands that ended before %s; the next pass tries again", cutoff);
    }
    if (total > 0) {
      LOG.infof("Collected %d command(s) that ended before %s", total, cutoff);
    }
    return total;
  }
}
