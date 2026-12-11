package eu.wohlben.qits.system.targets.events;

import eu.wohlben.qits.eventstream.QitsEvent;
import eu.wohlben.qits.id.Ids;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A target's node lost processes to an OOM killer (qits-1818): the counter its runner reports rose —
 * {@code nodeOomKills}, the node's cgroup tree's own, or {@code kernelOomKills}, the physical host's,
 * when the node has none. {@code delta} is by how much that counter rose since the last inventory,
 * {@code projectIds} the distinct projects of the leases occupying the target (GRANTED, RUNNING,
 * ENDING) at that moment — the ones whose work may have been hit. A runner's first report sets the
 * baseline and publishes nothing; a counter that went down (the host rebooted) is stored as the new
 * baseline, also without an event.
 *
 * <p>Each of {@code projectIds} is the project's SLUG (qits-2956, epic qits-2909), the logical id
 * every event names a project by; a project whose slug cannot be had keeps its id, so a kill is
 * never announced without the projects it may have hit.
 *
 * <p>{@code leaseIds} (qits-3739) are the leases the same inventory credited with a kill — each one
 * whose own cgroup {@code memory.events} oom_kill count rose (its children included) or that docker
 * reports OOMKilled. Empty when no lease was credited: the kill was the node's own (dockerd, the
 * runner, buildkitd), or the lease's exit lands in a later report. A payload from before qits-3739
 * has no {@code leaseIds} and binds as empty; a consumer that does not know the field ignores it.
 *
 * <p>{@code targetName}, not {@code name}: a component named {@code name} would shadow {@link
 * QitsEvent#name()} — see {@link TargetConnectionChanged}.
 */
public record TargetOomKilled(
    UUID eventId,
    UUID targetId,
    String targetName,
    Long nodeOomKills,
    Long kernelOomKills,
    long delta,
    List<String> projectIds,
    List<String> leaseIds,
    Instant occurredAt)
    implements QitsEvent {

  public TargetOomKilled {
    if (eventId == null) {
      eventId = Ids.newId();
    }
    projectIds = projectIds == null ? List.of() : List.copyOf(projectIds);
    leaseIds = leaseIds == null ? List.of() : List.copyOf(leaseIds);
  }

  /** The constructor a publisher uses: the facts, with the identity taken care of. */
  public TargetOomKilled(
      UUID targetId,
      String targetName,
      Long nodeOomKills,
      Long kernelOomKills,
      long delta,
      List<String> projectIds,
      List<String> leaseIds,
      Instant occurredAt) {
    this(
        null,
        targetId,
        targetName,
        nodeOomKills,
        kernelOomKills,
        delta,
        projectIds,
        leaseIds,
        occurredAt);
  }

  /** The publisher's constructor before qits-3739: no lease credited. */
  public TargetOomKilled(
      UUID targetId,
      String targetName,
      Long nodeOomKills,
      Long kernelOomKills,
      long delta,
      List<String> projectIds,
      Instant occurredAt) {
    this(targetId, targetName, nodeOomKills, kernelOomKills, delta, projectIds, List.of(), occurredAt);
  }

  /** This event naming {@code projectIds} instead, its identity kept. */
  public TargetOomKilled withProjectIds(List<String> projectIds) {
    return new TargetOomKilled(
        eventId,
        targetId,
        targetName,
        nodeOomKills,
        kernelOomKills,
        delta,
        projectIds,
        leaseIds,
        occurredAt);
  }
}
