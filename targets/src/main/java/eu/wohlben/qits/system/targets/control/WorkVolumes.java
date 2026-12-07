package eu.wohlben.qits.system.targets.control;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import eu.wohlben.qits.system.targets.entity.Lease;
import eu.wohlben.qits.system.targets.entity.LeaseState;
import eu.wohlben.qits.system.targets.entity.WorkVolume;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.jboss.logging.Logger;

/**
 * The work-volume rows: a purge an owner asks for, and the runner's report that it happened.
 *
 * <p>A purge is a mark ({@code purge_requested_at}), carried in the target's estate as {@code
 * purges[volumeName]}; the row goes once the runner's {@code inventory} no longer lists the volume.
 * While the mark stands, a new lease for the same work waits rather than being granted onto a
 * volume that is about to disappear.
 *
 * <p>A purge is refused while a lease of the same work is {@link #IN_USE}: GRANTED, RUNNING,
 * EXITED, FAILED or ENDING — placed on the volume's target, its container there or not yet
 * removed. A QUEUED lease does not hold the volume (qits-3212): it waits, its detail {@code its work
 * volume is being purged}, until the runner reports the volume gone and the row is reaped, and is
 * then placed afresh. The owner purges its own ({@link #purge}); an operator any ({@link
 * #purgeByOperator}), each call a {@code target_audit} row. There is no re-pin: a purge is the
 * un-pin. A volume on an offline target stays marked until its runner reports again; deleting the
 * target drops its rows.
 */
@ApplicationScoped
public class WorkVolumes {

  private static final Logger LOG = Logger.getLogger(WorkVolumes.class);

  /**
   * The lease states that hold a work volume against a purge: placed on its target, the container
   * there or not yet removed. QUEUED and ENDED do not.
   */
  public static final List<LeaseState> IN_USE =
      List.of(
          LeaseState.GRANTED,
          LeaseState.RUNNING,
          LeaseState.EXITED,
          LeaseState.FAILED,
          LeaseState.ENDING);

  @Inject TargetPresence presence;

  @Inject TargetAuditLog audit;

  @Inject TargetAllocation allocation;

  /** A mark as it was made: the volume, and whether it was already marked before this call. */
  record Marked(WorkVolume volume, boolean already) {}

  /**
   * Marks {@code ownerApp}'s volume for {@code workKey} for purging.
   *
   * @throws TargetRefusal 404 when there is none, 409 {@link TargetRefusal#WORK_VOLUME_IN_USE}
   *     while a lease of that work is GRANTED, RUNNING, EXITED, FAILED or ENDING ({@link #IN_USE})
   */
  public WorkVolume purge(String ownerApp, String workKey) {
    WorkVolume marked = mark(ownerApp, workKey).volume();
    LOG.infof(
        "%s asked for work volume %s (%s) to be purged on target %s",
        ownerApp, workKey, marked.volumeName, marked.targetId);
    afterMark(marked);
    return marked;
  }

  /**
   * An operator's purge of any owner's volume (qits-3212): the same mark and the same refusals as
   * {@link #purge}, and a {@code target_audit} row ({@link TargetAuditLog#WORK_VOLUME_PURGE}) for
   * every call, a refused one too — outcome {@code PURGE_REQUESTED}, {@code NOOP} (already marked),
   * {@code NOT_FOUND} or {@code WORK_VOLUME_IN_USE}; resource the volume's name (or {@code
   * <ownerApp>/<workKey>} when there is none), args {@code {ownerApp, workKey}}.
   */
  public WorkVolume purgeByOperator(String ownerApp, String workKey, String actor, String roles) {
    ObjectNode args = JsonNodeFactory.instance.objectNode();
    args.put("ownerApp", ownerApp);
    args.put("workKey", workKey);
    Marked marked;
    try {
      marked = mark(ownerApp, workKey);
    } catch (TargetRefusal refused) {
      WorkVolume volume =
          QuarkusTransaction.requiringNew()
              .call(() -> WorkVolume.<WorkVolume>findById(new WorkVolume.Key(ownerApp, workKey)));
      audit.record(
          new TargetAuditLog.Entry(
              actor,
              roles,
              volume == null ? null : volume.targetId,
              null,
              TargetAuditLog.WORK_VOLUME_PURGE,
              volume == null ? ownerApp + "/" + workKey : volume.volumeName,
              args,
              refused.status() == 404 ? "NOT_FOUND" : refused.code(),
              refused.getMessage()));
      throw refused;
    }
    WorkVolume volume = marked.volume();
    LOG.infof(
        "%s asked for %s's work volume %s (%s) to be purged on target %s%s",
        actor,
        ownerApp,
        workKey,
        volume.volumeName,
        volume.targetId,
        marked.already() ? " (already marked)" : "");
    audit.record(
        new TargetAuditLog.Entry(
            actor,
            roles,
            volume.targetId,
            null,
            TargetAuditLog.WORK_VOLUME_PURGE,
            volume.volumeName,
            args,
            marked.already() ? "NOOP" : "PURGE_REQUESTED",
            (marked.already() ? "already marked since " : "purge requested by " + actor + " at ")
                + volume.purgeRequestedAt));
    afterMark(volume);
    return volume;
  }

  /**
   * The work volumes, ordered by owner then work key; {@code ownerApp} and {@code targetId} filter
   * when not null.
   */
  public List<WorkVolume> list(String ownerApp, UUID targetId) {
    StringBuilder query = new StringBuilder("1 = 1");
    List<Object> params = new ArrayList<>();
    if (ownerApp != null) {
      params.add(ownerApp);
      query.append(" and ownerApp = ?").append(params.size());
    }
    if (targetId != null) {
      params.add(targetId);
      query.append(" and targetId = ?").append(params.size());
    }
    query.append(" order by ownerApp, workKey");
    return QuarkusTransaction.requiringNew()
        .call(() -> WorkVolume.<WorkVolume>find(query.toString(), params.toArray()).list());
  }

  private Marked mark(String ownerApp, String workKey) {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              WorkVolume volume = WorkVolume.findById(new WorkVolume.Key(ownerApp, workKey));
              if (volume == null) {
                throw TargetRefusal.notFound(ownerApp + " has no work volume " + workKey);
              }
              long inUse =
                  Lease.count(
                      "ownerApp = ?1 and workKey = ?2 and state in ?3", ownerApp, workKey, IN_USE);
              if (inUse > 0) {
                throw TargetRefusal.conflict(
                    TargetRefusal.WORK_VOLUME_IN_USE,
                    "Work volume "
                        + workKey
                        + " is used by a lease that is granted, running, exited, failed or ending");
              }
              boolean already = volume.purgeRequestedAt != null;
              if (!already) {
                volume.purgeRequestedAt = Instant.now();
              }
              return new Marked(volume, already);
            });
  }

  /**
   * The target's estate carries the purge; a pass sets the purging detail on a QUEUED lease of the
   * same work, which waits until the row is reaped.
   */
  private void afterMark(WorkVolume marked) {
    presence.estateChanged(marked.targetId);
    allocation.requestPass();
  }

  /** The volume names whose purge {@code targetId}'s estate carries. */
  public List<String> purgesOf(UUID targetId) {
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                WorkVolume.<WorkVolume>find(
                        "targetId = ?1 and purgeRequestedAt is not null order by volumeName",
                        targetId)
                    .list()
                    .stream()
                    .map(v -> v.volumeName)
                    .toList());
  }

  /**
   * The runner listed the work volumes it holds: every purge-marked row of this target whose volume
   * is no longer among them is gone. A report with no volume list says nothing.
   */
  public int onVolumes(UUID targetId, List<String> volumes) {
    if (volumes == null) {
      return 0;
    }
    Set<String> held = Set.copyOf(volumes);
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              int reaped = 0;
              for (WorkVolume volume :
                  WorkVolume.<WorkVolume>find(
                          "targetId = ?1 and purgeRequestedAt is not null", targetId)
                      .list()) {
                if (!held.contains(volume.volumeName)) {
                  LOG.infof("Work volume %s is purged from target %s", volume.volumeName, targetId);
                  volume.delete();
                  reaped++;
                }
              }
              return reaped;
            });
  }
}
