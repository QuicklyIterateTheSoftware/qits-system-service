package eu.wohlben.qits.system.targets.control;

import java.time.Instant;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;

/**
 * What the allocator needs from the runner sockets, and nothing more: whether a target is
 * connected (a greeted connection at the pin), whether it is still present and since when it has
 * been without a connection, a way to have its estate pushed or a health check asked for, and a way
 * to tell its runner it is quarantined, that its slots total moved or that its node mirror option did. {@code runner/TargetRegistry} is the one
 * implementation; keeping it an interface keeps the control layer free of socket types.
 */
public interface TargetPresence {

  /** Whether the target holds a greeted, serving connection right now. */
  boolean connected(UUID targetId);

  /**
   * The serving connection's number, empty when {@link #connected} is not: a new connection gets a
   * new number, so a caller that remembers it can tell the runner it told something from one that
   * dialled since (qits-2944).
   */
  OptionalLong servingConnection(UUID targetId);

  /**
   * Whether the target is still present as of {@code now}: it holds an open connection, or it has
   * been without one for less than {@code qits.system.targets.reconnect-grace}. A target not seen
   * since this process started counts as dropped at the start, so a restart gives every runner the
   * grace to dial again. {@code now} is the caller's clock, which is how the suite judges it.
   */
  boolean present(UUID targetId, Instant now);

  /**
   * Since when the target has held no open connection: empty while it holds one; otherwise the
   * instant its last one closed, or — for a target with no drop on record (not seen since this
   * process started, or deleted, or a null id) — the instant this process started, so that a
   * deadline counted from it runs from boot after a restart rather than never (qits-2227). No grace
   * is applied here: {@link #present} is this plus {@code qits.system.targets.reconnect-grace}, and
   * a caller with a deadline of its own ({@code qits.system.leases.absent-deadline}) adds that.
   */
  Optional<Instant> absentSince(UUID targetId);

  /** The target's leases or purges changed: push its estate, off the caller's thread. */
  void estateChanged(UUID targetId);

  /**
   * Asks the target's serving connection for a health check now (qits-3565), unless one is already
   * pending; nothing when no connection serves it. The check's verdict gates the target like any
   * other.
   */
  void requestHealthCheck(UUID targetId);

  /**
   * The target was just quarantined (or its quarantine's reason renewed): its serving connection
   * is sent {@code quarantined} and acked again with 0 slots.
   */
  void quarantined(UUID targetId, String reason, Instant since);

  /**
   * The leases changed, so the login probe's image may have: every serving connection whose
   * {@code ack} named another one is acked again, off the caller's thread.
   */
  void probeImageMayHaveChanged();

  /**
   * The target's effective slots total changed (qits-2940): its serving connection is acked again
   * with the new total and sent its estate (the warm images follow the total), off the caller's
   * thread, and an allocation pass is requested — a rise may grant a queued lease.
   */
  void slotsChanged(UUID targetId);

  /**
   * The target's node mirror option changed (qits-3003): its serving connection is acked again,
   * off the caller's thread, and the runner starts or stops the mirror from that ack. No estate and
   * no allocation pass: neither depends on it.
   */
  void nodeMirrorChanged(UUID targetId);
}
