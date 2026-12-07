package eu.wohlben.qits.system.targets.events;

import eu.wohlben.qits.eventstream.QitsEvent;
import eu.wohlben.qits.id.Ids;
import java.time.Instant;
import java.util.UUID;

/**
 * A lease's state moved, or its {@code detail} changed with the state held — a queued lease's (why
 * it waits), or a granted one's (the image it is pulling, from a STARTING report) — or its {@code
 * oomKills} rose (qits-1818): the OOM killer took a process of it, whatever its state did. Published
 * on every such change; owners react to it and also reconcile every PT30S from {@code GET
 * /system/api/leases}, so a lost event only delays them. {@code targetId} is null while QUEUED,
 * {@code exitCode} is set for EXITED, {@code detail} names why a lease waits, what it is doing, or
 * why it failed.
 *
 * <p>{@code oomKills} is the lease's count as last reported (null before a runner reported one),
 * and {@code oomScope} whose memory ran out — {@code LEASE} (its own limit) or {@code NODE} — null
 * while nothing was killed; the lease view's two fields, spelled by {@code Lease.oomScope}.
 *
 * <p>{@code projectId} is the SLUG of the project the lease belongs to (qits-2907): a WORKSPACE or
 * AGENT lease's own project, a qits-projects DESK lease's {@code ownerRef}. It is null, and absent
 * from the payload, for a lease no project owns (a CI slot) or whose project's slug could not be
 * read. It is the key and value the events store filters a project's events by ({@code
 * attr=projectid=<slug>}).
 *
 * <p>{@code targetName} is the target's name, the readable twin of {@code targetId} (epic qits-2909,
 * qits-2956): screens and filters name the target by it, and {@code targetId} stays the machine id
 * no screen shows. Null, and absent from the payload, while the lease is QUEUED (no target yet) or
 * when the target is gone. {@code targetName}, not {@code name}: {@link QitsEvent#name()} is the
 * event's own label.
 *
 * <p>{@code oomKilled} is docker's {@code State.OOMKilled} of the lease's exited container, as the
 * lease view carries it (qits-3408): with {@code exitCode} it tells a step that failed from one the
 * OOM killer stopped. Null, and absent from the payload, until a runner reported it.
 */
public record TargetLeaseChanged(
    UUID eventId,
    String leaseId,
    String ownerApp,
    String ownerRef,
    String slotType,
    String targetId,
    String state,
    Integer exitCode,
    String detail,
    Long oomKills,
    String oomScope,
    Instant occurredAt,
    String projectId,
    String targetName,
    Boolean oomKilled)
    implements QitsEvent {

  public TargetLeaseChanged {
    if (eventId == null) {
      eventId = Ids.newId();
    }
  }

  /** The constructor a publisher uses: the facts, with the identity taken care of. */
  public TargetLeaseChanged(
      String leaseId,
      String ownerApp,
      String ownerRef,
      String slotType,
      String targetId,
      String state,
      Integer exitCode,
      String detail,
      Long oomKills,
      String oomScope,
      Instant occurredAt) {
    this(
        null,
        leaseId,
        ownerApp,
        ownerRef,
        slotType,
        targetId,
        state,
        exitCode,
        detail,
        oomKills,
        oomScope,
        occurredAt);
  }

  /** The shape before {@code projectId}, identity included: a lease that names no project. */
  public TargetLeaseChanged(
      UUID eventId,
      String leaseId,
      String ownerApp,
      String ownerRef,
      String slotType,
      String targetId,
      String state,
      Integer exitCode,
      String detail,
      Long oomKills,
      String oomScope,
      Instant occurredAt) {
    this(
        eventId,
        leaseId,
        ownerApp,
        ownerRef,
        slotType,
        targetId,
        state,
        exitCode,
        detail,
        oomKills,
        oomScope,
        occurredAt,
        null,
        null);
  }

  /** The shape before {@code oomKilled} (qits-3408), identity included: none reported. */
  public TargetLeaseChanged(
      UUID eventId,
      String leaseId,
      String ownerApp,
      String ownerRef,
      String slotType,
      String targetId,
      String state,
      Integer exitCode,
      String detail,
      Long oomKills,
      String oomScope,
      Instant occurredAt,
      String projectId,
      String targetName) {
    this(
        eventId,
        leaseId,
        ownerApp,
        ownerRef,
        slotType,
        targetId,
        state,
        exitCode,
        detail,
        oomKills,
        oomScope,
        occurredAt,
        projectId,
        targetName,
        null);
  }

  /**
   * This event with the slug of the project the lease belongs to (qits-2907): the payload's {@code
   * projectId}, which the events store filters a project's events by ({@code
   * attr=projectid=<slug>}). Null leaves it out of the payload.
   */
  public TargetLeaseChanged withProjectId(String projectId) {
    return new TargetLeaseChanged(
        eventId,
        leaseId,
        ownerApp,
        ownerRef,
        slotType,
        targetId,
        state,
        exitCode,
        detail,
        oomKills,
        oomScope,
        occurredAt,
        projectId,
        targetName,
        oomKilled);
  }

  /**
   * This event with the target's name (qits-2956), the readable twin of {@code targetId}. Null
   * leaves it out of the payload.
   */
  public TargetLeaseChanged withTargetName(String targetName) {
    return new TargetLeaseChanged(
        eventId,
        leaseId,
        ownerApp,
        ownerRef,
        slotType,
        targetId,
        state,
        exitCode,
        detail,
        oomKills,
        oomScope,
        occurredAt,
        projectId,
        targetName,
        oomKilled);
  }

  /**
   * This event with docker's {@code State.OOMKilled} of the lease's container (qits-3408). Null
   * leaves it out of the payload.
   */
  public TargetLeaseChanged withOomKilled(Boolean oomKilled) {
    return new TargetLeaseChanged(
        eventId,
        leaseId,
        ownerApp,
        ownerRef,
        slotType,
        targetId,
        state,
        exitCode,
        detail,
        oomKills,
        oomScope,
        occurredAt,
        projectId,
        targetName,
        oomKilled);
  }
}
