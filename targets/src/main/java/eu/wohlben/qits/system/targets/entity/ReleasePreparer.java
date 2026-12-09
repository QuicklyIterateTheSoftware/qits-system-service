package eu.wohlben.qits.system.targets.entity;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * The spec of every target's standing release preparer, and the application that owns them
 * (qits-3601). One row, id 1, or none.
 */
@Entity
@Table(name = "release_preparer")
public class ReleasePreparer extends PanacheEntityBase {

  /** The one row's id. */
  public static final int ID = 1;

  @Id public int id = ID;

  @Column(name = "owner_app", nullable = false)
  public String ownerApp;

  /** {@code LeaseSpec{image, env, user, limits}} as the preparers run it. */
  @JdbcTypeCode(SqlTypes.JSON)
  @Column(nullable = false, columnDefinition = "jsonb")
  public String spec;

  @Column(name = "spec_hash", nullable = false)
  public String specHash;

  @Column(name = "updated_at", nullable = false)
  public Instant updatedAt;
}
