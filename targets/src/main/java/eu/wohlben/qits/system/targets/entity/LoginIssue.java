package eu.wohlben.qits.system.targets.entity;

import eu.wohlben.qits.db.exposure.Technical;
import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * An issue this service filed at qits-projects because a harness sign-in the platform depends on is
 * missing or dead (qits-2904), and when it was resolved. The case is {@code (subject, harness)}: a
 * target ({@link #targetSubject}) or qits-egress ({@link #EGRESS}); at most one open row per case.
 */
@Entity
@Table(name = "login_issue")
@Technical(
    reason =
        "Once-per-case ledger of the sign-in issues this service filed at qits-projects; the issue"
            + " itself is what a person reads, and the row only tells a pass whether one is open.")
public class LoginIssue extends PanacheEntityBase {

  /** The subject of the claude login qits-egress holds for every handed-over target. */
  public static final String EGRESS = "qits-egress";

  @Id public UUID id;

  /** {@code target:<id>} or {@link #EGRESS}. */
  @Column(nullable = false)
  public String subject;

  /** {@code claude} or {@code kimi}. */
  @Column(nullable = false)
  public String harness;

  /** The target the issue names: the signed-out one, or for qits-egress the one to sign in on. */
  @Column(name = "target_id")
  public UUID targetId;

  @Column(name = "target_name", nullable = false)
  public String targetName;

  /** The issue's qualified id at qits-projects. */
  @Column(nullable = false)
  public String issue;

  @Column(name = "opened_at", nullable = false)
  public Instant openedAt;

  @Column(name = "resolved_at")
  public Instant resolvedAt;

  /** The one-line reason it was resolved with. */
  public String resolution;

  public static String targetSubject(UUID targetId) {
    return "target:" + targetId;
  }

  public static List<LoginIssue> open() {
    return list("resolvedAt is null order by openedAt");
  }
}
