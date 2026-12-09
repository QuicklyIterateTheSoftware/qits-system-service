package eu.wohlben.qits.system.targets.control;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import eu.wohlben.qits.system.targets.entity.Lease;
import eu.wohlben.qits.system.targets.entity.LeaseState;
import eu.wohlben.qits.system.targets.entity.Target;
import io.quarkus.runtime.LaunchMode;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * <b>An ENDING lease does not hold its slot forever.</b> ENDING becomes ENDED when the runner
 * reports the container gone ({@link Leases#applyInventory}); a runner that never does would keep
 * the slot occupied ({@code LeaseState.OCCUPYING}) for good. So, every check interval:
 *
 * <ol>
 *   <li>an ENDING lease past {@code ending_since + ending-deadline} and not yet nudged has its
 *       target's estate sent once more ({@link TargetPresence#estateChanged}, the registry's own
 *       push) and {@code ending_nudged_at} set — unless its target is not connected, when there is
 *       no one to nudge and it goes straight to step 2;
 *   <li>one past {@code ending_nudged_at + ending-grace} and still ENDING is ENDED with a detail
 *       that says so, announced like any other move, and recorded as a {@link
 *       TargetAuditLog#LEASE_ENDING_DEADLINE} row by {@link TargetAuditLog#SYSTEM_ACTOR}.
 * </ol>
 *
 * The next estate lists an ENDED lease as nothing, so a runner that comes back removes whatever is
 * left of it.
 *
 * <p><b>A runner that was nudged and still did nothing has stopped acting on its estate</b>
 * (qits-1829). Its socket is open, so it is connected, and ending the lease frees a slot that the
 * pass {@link Leases#endPastDeadline} asks for would grant straight back to it. So when the lease
 * was nudged and its target is still connected, the target is quarantined first ({@link
 * #ignoredItsEstate}, through {@link Targets#quarantineFor}, its own committed transaction, and its
 * runner told through {@link TargetPresence#quarantined}), then its GRANTED leases are queued again
 * (below), and only then is the lease ended. The health-check schedule reinstates the target once
 * its runner answers a check that passes; a wedged one never does. A lease ENDED on a disconnected
 * target was never nudged and quarantines nothing: a comeback past the grace is quarantined anyway.
 *
 * <p><b>Only the runner that was nudged can have ignored the nudge</b> (qits-2944). The nudge goes
 * to the target's serving connection, whose number ({@link TargetPresence#servingConnection}) is
 * remembered with it. A target that dropped since — asleep, or its socket closed as silent by the
 * registry — and dialled again is a different connection: its runner was sent its estate on its
 * {@code hello}, never the nudge, so past the grace it is nudged again, with a grace of its own,
 * rather than quarantined. A nudge this process did not see (it restarted since) counts as another
 * connection's. A target with no connection at the grace is settled as at the deadline: the lease
 * is ENDED and nothing is quarantined, since a runner that cannot be reached cannot act on anything.
 *
 * <p><b>A GRANTED lease on a target that is gone goes back to QUEUED</b> (qits-1829). Nothing was
 * started for it, so nothing will ever report it, and its owner would wait for a start that never
 * comes. Every sweep, a GRANTED lease without a work key whose target is not {@linkplain
 * TargetPresence#present present} — no open connection, and none for the reconnect grace — is
 * queued again ({@link Leases#requeue}), announced, recorded as a {@link
 * TargetAuditLog#LEASE_REQUEUED} row, and the pass places it on another target, or on its pinned one
 * when that returns. A lease with a work key is not queued again: its work volume's row pins it to
 * that target, so queuing it again would change only its detail. The absent deadline below FAILs it
 * instead (qits-3565).
 *
 * <p><b>A target gone for good takes its CI and ENDING leases with it</b> (qits-2227). A container
 * outlives its runner's socket, so a RUNNING or ENDING lease is left as it is through the reconnect
 * grace — but not for ever: a target that went to sleep held three CI leases RUNNING for an hour and
 * a half, and their slots with them. So the third pass settles the leases of a target that has been
 * without a connection ({@link TargetPresence#absentSince}) for {@code
 * qits.system.leases.absent-deadline}: a RUNNING CI or RELEASE lease is FAILED, so its owner sees the step did
 * not finish, and so is a GRANTED lease with a work key, which was never started and which its work
 * volume pins to the target (qits-3565); an ENDING lease of any type is ENDED, since its owner
 * already asked for the end ({@link Leases#abandon}), each with {@code detail = "target
 * <name> offline since <instant>"}, announced, recorded as a {@link TargetAuditLog#LEASE_ABANDONED}
 * row, and its slot handed to the pass. The deadline is long (PT30M) because the runner's socket
 * crosses the edge, which an outage can cut for longer than the reconnect grace while the node runs
 * on. A target dropped before a restart counts from the restart, since the drop is held in memory.
 * A RUNNING WORKSPACE, DESK or AGENT lease is left alone however long its target is away: its container
 * holds an agent session that survives an outage, and a FAILED lease's container is removed by the
 * runner that comes back. A GRANTED lease without a work key never reaches this pass (the requeue
 * above takes it), and EXITED, FAILED, ENDED and QUEUED leases have nothing left to settle.
 *
 * <p><b>A GRANTED lease does not wait for a start that never comes, on a connected target
 * either</b> (qits-3565). A runner that holds its connection and heartbeats can still never start
 * what it was granted: on 2026-12-08 a runner pulled its CI images on the same connection while
 * nine RELEASE leases sat GRANTED for up to 52 minutes, which no pass above reached. So the fourth
 * pass, modelled on the ENDING deadline, judges every GRANTED lease its runner has said nothing
 * about since the grant ({@link Leases#grantedUnreported}: a STARTING detail such as {@code
 * pulling …} is progress, and leaves it alone):
 *
 * <ol>
 *   <li>past {@code granted_at + granted-deadline} and not yet nudged, its target's estate is sent
 *       once more and a health check asked for ({@link TargetPresence#requestHealthCheck}), the
 *       serving connection remembered in memory — unless no connection serves the target, when it
 *       goes straight to step 2;
 *   <li>past the nudge {@code + granted-grace} and still GRANTED and unreported, a target that
 *       redialled since is nudged again (qits-2944), and otherwise the lease is settled: without a
 *       work key it is queued again with {@code avoid_target_id} set to the target ({@link
 *       Leases#requeue(Leases.Granted, String, boolean)}, a {@link TargetAuditLog#LEASE_REQUEUED}
 *       row), and with one it is FAILED ({@link Leases#failUnstarted}, a {@link
 *       TargetAuditLog#LEASE_GRANTED_DEADLINE} row), since its work volume would pin it straight
 *       back. When the nudge went to the connection still serving, its runner ignored it: the
 *       target is quarantined first ({@link #ignoredItsGrant}, the lease recorded on its row for
 *       the gating {@code starts} health check), so the slot that is freed is not granted straight
 *       back to it.
 * </ol>
 *
 * A nudge this process did not see, because it restarted since, is not remembered, so the lease is
 * nudged again. Healthy starts were seen silent for 20 minutes, which is why the deadline is long
 * (PT30M).
 *
 * <p>{@link #sweep} takes the clock as an argument, which is how the suite drives it.
 */
@ApplicationScoped
public class LeaseEndingDeadline {

  private static final Logger LOG = Logger.getLogger(LeaseEndingDeadline.class);

  @Inject Leases leases;

  @Inject Targets targets;

  @Inject TargetPresence presence;

  @Inject TargetAuditLog audit;

  @ConfigProperty(name = "qits.system.leases.ending-deadline")
  Duration deadline;

  @ConfigProperty(name = "qits.system.leases.ending-grace")
  Duration grace;

  @ConfigProperty(name = "qits.system.leases.absent-deadline")
  Duration absentDeadline;

  @ConfigProperty(name = "qits.system.leases.granted-deadline")
  Duration grantedDeadline;

  @ConfigProperty(name = "qits.system.leases.granted-grace")
  Duration grantedGrace;

  /** Lease → the serving connection its nudge went to (qits-2944); kept for ENDING leases only. */
  private final Map<UUID, Long> nudgedOn = new ConcurrentHashMap<>();

  /**
   * A GRANTED lease's nudge (qits-3565): the serving connection it went to, when, and the grant it
   * was about. Held in memory only: a restart forgets it, and the lease is nudged again.
   */
  private record GrantNudge(long connection, Instant at, Instant grantedAt) {}

  /** Lease → its GRANTED nudge (qits-3565); kept for GRANTED, unreported leases only. */
  private final Map<UUID, GrantNudge> grantNudges = new ConcurrentHashMap<>();

  /**
   * The quarantine reason of a target whose runner was nudged about {@code leaseId} and still did not
   * act on its estate (qits-1829).
   */
  public static String ignoredItsEstate(UUID leaseId) {
    return "its runner did not act on its estate: lease " + leaseId + " stayed ENDING past the deadline";
  }

  /**
   * The quarantine reason of a target whose runner was nudged about the GRANTED lease {@code
   * leaseId} and still did not start it (qits-3565).
   */
  public String ignoredItsGrant(UUID leaseId) {
    return "its runner did not start lease " + leaseId + " within " + grantedDeadline + " of its grant";
  }

  /**
   * The detail of a lease settled because its target has been without a connection since {@code
   * since} (qits-2227), to the second.
   */
  public static String offlineSince(String targetName, Instant since) {
    return "target " + targetName + " offline since " + since.truncatedTo(ChronoUnit.SECONDS);
  }

  /**
   * What one sweep did, the numbers the tests read: the leases nudged (ENDING and GRANTED alike),
   * ENDED and queued again, the targets quarantined, the leases settled because their target was
   * gone (qits-2227), and the GRANTED leases with a work key FAILED because their runner did not
   * start them (qits-3565).
   */
  public record Swept(
      List<UUID> nudged,
      List<UUID> ended,
      List<UUID> requeued,
      List<UUID> quarantined,
      List<UUID> abandoned,
      List<UUID> failed) {}

  @Scheduled(
      every = "{qits.system.leases.ending-check-interval}",
      delayed = "{qits.system.leases.ending-check-interval}",
      concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
  void tick() {
    sweep(Instant.now());
  }

  /**
   * One sweep as of {@code now}: the ENDING deadline, then the requeue, then the absent deadline,
   * then the GRANTED deadline; never throws.
   */
  public Swept sweep(Instant now) {
    Swept swept =
        new Swept(
            new ArrayList<>(),
            new ArrayList<>(),
            new ArrayList<>(),
            new ArrayList<>(),
            new ArrayList<>(),
            new ArrayList<>());
    endingDeadline(now, swept);
    requeueAbsent(now, swept);
    settleAbandoned(now, swept);
    grantedDeadline(now, swept);
    return swept;
  }

  private void endingDeadline(Instant now, Swept swept) {
    List<UUID> nudged = swept.nudged();
    List<UUID> ended = swept.ended();
    List<Leases.Ending> ending;
    try {
      ending = leases.ending(now);
    } catch (RuntimeException e) {
      if (LaunchMode.current() != LaunchMode.TEST) {
        LOG.warnf("Could not read the ENDING leases: %s", e.toString());
      }
      return;
    }
    nudgedOn.keySet().retainAll(ending.stream().map(Leases.Ending::id).toList());
    for (Leases.Ending lease : ending) {
      try {
        OptionalLong serving =
            lease.targetId() == null
                ? OptionalLong.empty()
                : presence.servingConnection(lease.targetId());
        if (lease.endingNudgedAt() == null) {
          if (now.isBefore(lease.endingSince().plus(deadline))) {
            continue;
          }
          if (serving.isPresent()) {
            nudge(lease, serving.getAsLong(), now, nudged);
            continue;
          }
        } else if (now.isBefore(lease.endingNudgedAt().plus(grace))) {
          continue;
        } else if (serving.isPresent() && !nudgedOnServing(lease, serving)) {
          nudge(lease, serving.getAsLong(), now, nudged);
          continue;
        }
        if (endPastDeadline(lease, now, swept)) {
          ended.add(lease.id());
        }
      } catch (RuntimeException e) {
        LOG.warnf("The ENDING deadline of lease %s did not complete: %s", lease.id(), e.toString());
      }
    }
  }

  /**
   * Sends the lease's target its estate once more and records the nudge, remembering the connection
   * it went to; a lease nudged before on another connection is nudged again (qits-2944).
   */
  private void nudge(Leases.Ending lease, long connection, Instant now, List<UUID> nudged) {
    if (!leases.nudged(lease.id(), lease.endingNudgedAt(), now)) {
      return;
    }
    nudgedOn.put(lease.id(), connection);
    if (lease.endingNudgedAt() == null) {
      LOG.infof(
          "Lease %s has been ENDING since %s; its target's estate is sent again",
          lease.id(), lease.endingSince());
    } else {
      LOG.infof(
          "Lease %s was nudged at %s on a connection its target has dropped since; its target's"
              + " estate is sent again on the one it dialled",
          lease.id(), lease.endingNudgedAt());
    }
    presence.estateChanged(lease.targetId());
    nudged.add(lease.id());
  }

  /** Whether the lease's nudge went to the connection {@code serving} — the runner still there. */
  private boolean nudgedOnServing(Leases.Ending lease, OptionalLong serving) {
    Long on = nudgedOn.get(lease.id());
    return on != null && serving.isPresent() && on == serving.getAsLong();
  }

  private boolean endPastDeadline(Leases.Ending lease, Instant now, Swept swept) {
    if (lease.endingNudgedAt() != null
        && lease.targetId() != null
        && nudgedOnServing(lease, presence.servingConnection(lease.targetId()))) {
      Lease current = leases.find(lease.id());
      if (current == null || current.state != LeaseState.ENDING) {
        return false;
      }
      // Before the end below, whose pass would otherwise grant the freed slot straight back.
      quarantineSilent(lease, now, swept);
    }
    String detail =
        "ENDING deadline passed: the runner on "
            + targetName(lease.targetId())
            + " never reported the container gone (since "
            + lease.endingSince()
            + ")";
    Lease ended = leases.endPastDeadline(lease.id(), now, detail);
    if (ended == null) {
      return false;
    }
    audit.record(
        new TargetAuditLog.Entry(
            TargetAuditLog.SYSTEM_ACTOR,
            "",
            ended.targetId,
            ended.id,
            TargetAuditLog.LEASE_ENDING_DEADLINE,
            null,
            null,
            ended.state.name(),
            detail),
        now);
    return true;
  }

  /**
   * The runner of {@code lease}'s target was nudged and still did not act: the target is quarantined,
   * its runner told, and its GRANTED leases without a work key queued again — they were handed to
   * the same runner, which will not start them either.
   */
  private void quarantineSilent(Leases.Ending lease, Instant now, Swept swept) {
    UUID targetId = lease.targetId();
    String reason = ignoredItsEstate(lease.id());
    Targets.Quarantine out = targets.quarantineFor(targetId, reason);
    if (out.target() == null) {
      return;
    }
    LOG.warnf(
        "Target %s is quarantined%s: %s",
        out.target().name, out.began() ? "" : " (already, reason renewed)", reason);
    if (out.began() || out.reasonChanged()) {
      presence.quarantined(targetId, out.target().quarantineReason, out.target().quarantinedAt);
    }
    if (out.began() && !swept.quarantined().contains(targetId)) {
      swept.quarantined().add(targetId);
    }
    String name = out.target().name;
    Function<Instant, String> detail =
        grantedAt ->
            "target "
                + name
                + " stopped acting on its estate before it started the lease (granted "
                + grantedAt
                + "); queued again";
    for (Leases.Granted granted : leases.grantedWithoutWorkKey()) {
      if (targetId.equals(granted.targetId())) {
        requeue(granted, detail, now, swept);
      }
    }
  }

  /** Every GRANTED lease without a work key whose target is not present goes back to QUEUED. */
  private void requeueAbsent(Instant now, Swept swept) {
    List<Leases.Granted> granted;
    try {
      granted = leases.grantedWithoutWorkKey();
    } catch (RuntimeException e) {
      if (LaunchMode.current() != LaunchMode.TEST) {
        LOG.warnf("Could not read the GRANTED leases: %s", e.toString());
      }
      return;
    }
    for (Leases.Granted lease : granted) {
      try {
        if (presence.present(lease.targetId(), now)) {
          continue;
        }
        String name = targetName(lease.targetId());
        Function<Instant, String> detail =
            grantedAt ->
                "target "
                    + name
                    + " went away before it started the lease (granted "
                    + grantedAt
                    + "); queued again";
        requeue(lease, detail, now, swept);
      } catch (RuntimeException e) {
        LOG.warnf("The requeue of lease %s did not complete: %s", lease.id(), e.toString());
      }
    }
  }

  /**
   * Every RUNNING CI or RELEASE lease, every GRANTED lease with a work key (qits-3565) and every
   * ENDING lease on a target without a connection since before {@code now - absent-deadline} is
   * settled: RUNNING and GRANTED FAILED, ENDING ENDED (qits-2227).
   */
  private void settleAbandoned(Instant now, Swept swept) {
    List<Leases.OnTarget> onTargets;
    try {
      onTargets = leases.onTargets();
    } catch (RuntimeException e) {
      if (LaunchMode.current() != LaunchMode.TEST) {
        LOG.warnf("Could not read the leases on targets: %s", e.toString());
      }
      return;
    }
    for (Leases.OnTarget lease : onTargets) {
      try {
        Instant since = presence.absentSince(lease.targetId()).orElse(null);
        if (since == null || now.isBefore(since.plus(absentDeadline))) {
          continue;
        }
        String detail = offlineSince(targetName(lease.targetId()), since);
        Leases.Abandoned settled = leases.abandon(lease, now, detail);
        if (settled == null) {
          continue;
        }
        ObjectNode args = JsonNodeFactory.instance.objectNode();
        args.put("from", settled.before().name());
        args.put("to", settled.lease().state.name());
        audit.record(
            new TargetAuditLog.Entry(
                TargetAuditLog.SYSTEM_ACTOR,
                "",
                lease.targetId(),
                lease.id(),
                TargetAuditLog.LEASE_ABANDONED,
                null,
                args,
                settled.lease().state.name(),
                detail),
            now);
        swept.abandoned().add(lease.id());
      } catch (RuntimeException e) {
        LOG.warnf("The absent deadline of lease %s did not complete: %s", lease.id(), e.toString());
      }
    }
  }

  // --- the GRANTED deadline (qits-3565) ----------------------------------------------------------

  private void grantedDeadline(Instant now, Swept swept) {
    List<Leases.Granted> granted;
    try {
      granted = leases.grantedUnreported();
    } catch (RuntimeException e) {
      if (LaunchMode.current() != LaunchMode.TEST) {
        LOG.warnf("Could not read the unreported GRANTED leases: %s", e.toString());
      }
      return;
    }
    grantNudges.keySet().retainAll(granted.stream().map(Leases.Granted::id).toList());
    for (Leases.Granted lease : granted) {
      try {
        GrantNudge nudge = grantNudges.get(lease.id());
        if (nudge != null && !Objects.equals(nudge.grantedAt(), lease.grantedAt())) {
          // Granted again since: the nudge was about another grant.
          grantNudges.remove(lease.id());
          nudge = null;
        }
        OptionalLong serving = presence.servingConnection(lease.targetId());
        if (nudge == null) {
          if (lease.grantedAt() == null || now.isBefore(lease.grantedAt().plus(grantedDeadline))) {
            continue;
          }
          if (serving.isPresent()) {
            nudgeGranted(lease, null, serving.getAsLong(), now, swept);
            continue;
          }
        } else if (now.isBefore(nudge.at().plus(grantedGrace))) {
          continue;
        } else if (serving.isPresent() && serving.getAsLong() != nudge.connection()) {
          nudgeGranted(lease, nudge, serving.getAsLong(), now, swept);
          continue;
        }
        settleUnstarted(lease, nudge != null && serving.isPresent(), now, swept);
      } catch (RuntimeException e) {
        LOG.warnf("The GRANTED deadline of lease %s did not complete: %s", lease.id(), e.toString());
      }
    }
  }

  /**
   * Sends the lease's target its estate once more and asks it for a health check, remembering the
   * connection the nudge went to; {@code before} is the nudge that went to a connection the target
   * has dropped since (qits-2944), null for the first.
   */
  private void nudgeGranted(
      Leases.Granted lease, GrantNudge before, long connection, Instant now, Swept swept) {
    grantNudges.put(lease.id(), new GrantNudge(connection, now, lease.grantedAt()));
    if (before == null) {
      LOG.infof(
          "Lease %s has been GRANTED since %s and its runner has not started it; its target's"
              + " estate is sent again and a health check asked for",
          lease.id(), lease.grantedAt());
    } else {
      LOG.infof(
          "Lease %s was nudged at %s on a connection its target has dropped since; its target's"
              + " estate is sent again on the one it dialled",
          lease.id(), before.at());
    }
    presence.estateChanged(lease.targetId());
    presence.requestHealthCheck(lease.targetId());
    swept.nudged().add(lease.id());
  }

  /**
   * Settles a GRANTED lease its runner did not start: the target quarantined first when its runner
   * ignored the nudge ({@code ignored}), then the lease queued again (no work key) or FAILED.
   */
  private void settleUnstarted(Leases.Granted lease, boolean ignored, Instant now, Swept swept) {
    if (ignored) {
      Lease current = leases.find(lease.id());
      if (current == null
          || current.state != LeaseState.GRANTED
          || current.detail != null
          || !Objects.equals(current.targetId, lease.targetId())
          || !Objects.equals(current.grantedAt, lease.grantedAt())) {
        grantNudges.remove(lease.id());
        return;
      }
      // Before the settlement below, whose pass would otherwise grant the freed slot straight back.
      quarantineUnstarted(lease, now, swept);
    }
    String name = targetName(lease.targetId());
    if (lease.workKey() == null) {
      requeue(
          lease,
          grantedAt ->
              "target " + name + " did not start the lease (granted " + grantedAt + "); queued again",
          true,
          now,
          swept);
    } else {
      failUnstarted(lease, name, now, swept);
    }
    grantNudges.remove(lease.id());
  }

  /** The runner of {@code lease}'s target was nudged and still did not start it: quarantined. */
  private void quarantineUnstarted(Leases.Granted lease, Instant now, Swept swept) {
    UUID targetId = lease.targetId();
    String reason = ignoredItsGrant(lease.id());
    Targets.Quarantine out =
        targets.quarantineFor(
            targetId, reason, new Targets.Unstarted(lease.id(), lease.grantedAt(), now));
    if (out.target() == null) {
      return;
    }
    LOG.warnf(
        "Target %s is quarantined%s: %s",
        out.target().name, out.began() ? "" : " (already, reason renewed)", reason);
    if (out.began() || out.reasonChanged()) {
      presence.quarantined(targetId, out.target().quarantineReason, out.target().quarantinedAt);
    }
    if (out.began() && !swept.quarantined().contains(targetId)) {
      swept.quarantined().add(targetId);
    }
  }

  private void failUnstarted(Leases.Granted lease, String name, Instant now, Swept swept) {
    String detail =
        "target "
            + name
            + " did not start the lease within "
            + grantedDeadline
            + " (granted "
            + lease.grantedAt()
            + ")";
    Lease failed = leases.failUnstarted(lease, now, detail);
    if (failed == null) {
      return;
    }
    ObjectNode args = JsonNodeFactory.instance.objectNode();
    args.put("from", LeaseState.GRANTED.name());
    args.put("to", LeaseState.FAILED.name());
    audit.record(
        new TargetAuditLog.Entry(
            TargetAuditLog.SYSTEM_ACTOR,
            "",
            lease.targetId(),
            failed.id,
            TargetAuditLog.LEASE_GRANTED_DEADLINE,
            null,
            args,
            failed.state.name(),
            detail),
        now);
    swept.failed().add(failed.id);
  }

  /** {@code detail} is the lease's new detail, given the instant it was granted at. */
  private void requeue(
      Leases.Granted granted, Function<Instant, String> detail, Instant now, Swept swept) {
    requeue(granted, detail, false, now, swept);
  }

  /**
   * {@code detail} is the lease's new detail, given the instant it was granted at; {@code unstarted}
   * is the GRANTED deadline's requeue, which avoids the target (qits-3565).
   */
  private void requeue(
      Leases.Granted granted,
      Function<Instant, String> detail,
      boolean unstarted,
      Instant now,
      Swept swept) {
    String said = detail.apply(granted.grantedAt());
    Lease queued = leases.requeue(granted, said, unstarted);
    if (queued == null) {
      return;
    }
    ObjectNode args = JsonNodeFactory.instance.objectNode();
    args.put("from", LeaseState.GRANTED.name());
    args.put("to", LeaseState.QUEUED.name());
    audit.record(
        new TargetAuditLog.Entry(
            TargetAuditLog.SYSTEM_ACTOR,
            "",
            granted.targetId(),
            queued.id,
            TargetAuditLog.LEASE_REQUEUED,
            null,
            args,
            queued.state.name(),
            said),
        now);
    swept.requeued().add(queued.id);
  }

  private String targetName(UUID targetId) {
    if (targetId == null) {
      return "(no target)";
    }
    Target target = targets.find(targetId);
    return target == null ? targetId.toString() : target.name;
  }
}
