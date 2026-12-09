package eu.wohlben.qits.system.targets.entity;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * A command run in a RELEASE lease (qits-3601). Its environment's values are never stored: only
 * the keys, and whether one of them names a secret.
 */
@Entity
@Table(name = "lease_exec")
public class LeaseExec extends PanacheEntityBase {

  /** RUNNING until the runner reports it ended. */
  public static final String RUNNING = "RUNNING";

  public static final String EXITED = "EXITED";
  public static final String FAILED = "FAILED";
  public static final String CANCELLED = "CANCELLED";

  /** The exec id, the runner's too. */
  @Id public UUID id;

  @Column(name = "lease_id", nullable = false)
  public UUID leaseId;

  /** The request a preparer's command works for, {@code rel-<request>}; else null. */
  @Column(name = "work_key")
  public String workKey;

  /** The command, a JSON array of strings. */
  @JdbcTypeCode(SqlTypes.JSON)
  @Column(nullable = false, columnDefinition = "jsonb")
  public String argv;

  /** The keys of its environment, a JSON array; never the values. */
  @JdbcTypeCode(SqlTypes.JSON)
  @Column(name = "env_keys", nullable = false, columnDefinition = "jsonb")
  public String envKeys;

  /** Whether a key of its environment names a secret: its log is then withheld after a restart. */
  @Column(name = "secret_env", nullable = false)
  public boolean secretEnv;

  public String workdir;

  /** The caller's key for its start (qits-3601): unique in the lease; null for none. */
  @Column(name = "start_key")
  public String startKey;

  /** RUNNING, EXITED, FAILED or CANCELLED. */
  @Column(nullable = false)
  public String state;

  @Column(name = "exit_code")
  public Integer exitCode;

  @Column(name = "oom_killed")
  public Boolean oomKilled;

  public String detail;

  @Column(name = "created_at", nullable = false)
  public Instant createdAt;

  /** When the runner said it started; null while it is being started. */
  @Column(name = "started_at")
  public Instant startedAt;

  @Column(name = "ended_at")
  public Instant endedAt;

  public boolean running() {
    return RUNNING.equals(state);
  }
}
