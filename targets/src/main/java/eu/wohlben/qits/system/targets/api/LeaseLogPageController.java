package eu.wohlben.qits.system.targets.api;

import eu.wohlben.qits.system.targets.control.Leases;
import eu.wohlben.qits.system.targets.control.OwnerIdentity;
import eu.wohlben.qits.system.targets.control.TargetRefusal;
import eu.wohlben.qits.system.targets.control.Targets;
import eu.wohlben.qits.system.targets.entity.Lease;
import eu.wohlben.qits.system.targets.entity.SlotType;
import eu.wohlben.qits.system.targets.entity.Target;
import eu.wohlben.qits.system.targets.runner.TargetDocker;
import eu.wohlben.qits.systemrunner.protocol.DockerOp;
import eu.wohlben.qits.systemrunner.protocol.DockerResult;
import eu.wohlben.qits.systemrunner.protocol.DockerStatus;
import io.quarkus.runtime.annotations.RegisterForReflection;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.UUID;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.media.Content;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;

/**
 * {@code GET /system/api/leases/{id}/log-page} (qits-3408): one page of a RELEASE lease's step log,
 * for its owner to read the log whole while the step runs and after it exited. The step's container
 * is found as {@link LeaseLogsController} finds it (the runner's listing, by the lease label); the
 * page is the runner's {@link DockerOp#LOG_PAGE}: {@code docker logs --timestamps --since}, at most
 * 1 MiB of whole lines, secrets redacted.
 *
 * <p><b>Paging.</b> Each line starts with docker's RFC 3339 timestamp. {@code after} asks for the
 * lines after that instant: the runner is asked from it ({@code --since} includes it) and this API
 * drops the leading lines at or before it, so a reader never sees a line twice. {@code next} is the
 * {@code after} of the next page. {@code truncated} says more is there now; false says the page
 * reaches the end of the log so far, and a running step may still write more.
 *
 * <p><b>Who reads.</b> The application that holds the lease ({@code qits:system}, {@link
 * OwnerIdentity}); another application's lease reads as no lease at all, as {@code GET
 * /leases/{id}} answers it. An operator ({@code qits:admin}, {@code qits:admin-agent}, {@code
 * qits:desk-admin}) reads any. Every call is one {@code DOCKER_LOG_PAGE} audit row ({@link
 * DockerDoor}), refusals included.
 */
@Path("/leases/{id}/log-page")
@RolesAllowed({
  LeaseController.SYSTEM,
  LeaseController.ADMIN,
  LeaseController.ADMIN_AGENT,
  LeaseController.DESK_ADMIN
})
@RegisterForReflection(targets = LeaseLogPageController.LogPage.class)
public class LeaseLogPageController {

  /** The outcome of a call refused because the lease is not RELEASE. */
  static final String NOT_A_RELEASE_LEASE = TargetRefusal.NOT_A_RELEASE_LEASE;

  @Inject DockerDoor door;

  @Inject Leases leases;

  @Inject Targets targets;

  @Inject OwnerIdentity owners;

  @Inject SecurityIdentity identity;

  @Schema(name = "LeaseLogPage")
  public record LogPage(
      @Schema(description = "The lease", required = true) String leaseId,
      @Schema(
              description =
                  "The page's lines, each ending in a newline and starting with docker's RFC 3339"
                      + " timestamp (nanoseconds) and a space; stderr is joined to stdout. Secret"
                      + " values are redacted. Empty when no line is after `after`",
              required = true)
          String text,
      @Schema(
              description =
                  "More of the log is there now: ask again with after = next. False: the page"
                      + " reaches the end of the log so far",
              required = true)
          boolean truncated,
      @Schema(
              description =
                  "The `after` of the next page: the last line's timestamp, else the `after` asked"
                      + " (null when none was). A full page of lines that all share the asked"
                      + " instant moves it on by one nanosecond, so a reader is never stuck")
          String next) {}

  @GET
  @Produces(MediaType.APPLICATION_JSON)
  @Operation(
      operationId = "leaseLogPage",
      summary =
          "One page of a RELEASE lease's step log: the lines after `after`, at most 1 MiB. Its"
              + " owner reads its own lease; an operator any (qits-3408)")
  @APIResponse(
      responseCode = "200",
      description = "The page",
      content = @Content(schema = @Schema(implementation = LogPage.class)))
  @APIResponse(responseCode = "400", description = "`after` is not an RFC 3339 instant")
  @APIResponse(
      responseCode = "403",
      description = "DOCKER_REFUSED: the runner refused the page (a runner before qits-3372)")
  @APIResponse(
      responseCode = "404",
      description =
          "No such lease, not the caller's, on no target yet, or its container is not there")
  @APIResponse(
      responseCode = "409",
      description =
          "NOT_A_RELEASE_LEASE: the lease is not RELEASE; TARGET_UNAVAILABLE: its target's runner"
              + " is not connected")
  @APIResponse(responseCode = "502", description = "DOCKER_FAILED: docker on the target failed")
  @APIResponse(responseCode = "504", description = "DOCKER_TIMEOUT: the runner did not answer")
  public LogPage page(
      @PathParam("id") String id,
      @Parameter(
              description =
                  "An RFC 3339 instant, the `next` of the page before; absent reads from the start")
          @QueryParam("after")
          String after) {
    UUID leaseId = uuid(id);
    String from = after == null || after.isBlank() ? null : after.strip();
    DockerDoor.Call call =
        new DockerDoor.Call(null, leaseId, DockerOp.LOG_PAGE, null, null, from, null, null);
    Lease lease = leaseId == null ? null : leases.find(leaseId);
    if (lease == null || !readable(lease)) {
      String message = "No lease " + id;
      door.record(call.naming(leaseId == null ? id : null), DockerDoor.NOT_FOUND, message);
      throw TargetRefusal.notFound(message);
    }
    if (lease.slotType != SlotType.RELEASE) {
      String message =
          "Lease " + id + " is " + lease.slotType + "; only a RELEASE lease has a step log page";
      door.record(call, NOT_A_RELEASE_LEASE, message);
      throw TargetRefusal.conflict(TargetRefusal.NOT_A_RELEASE_LEASE, message);
    }
    Instant afterInstant = null;
    if (from != null) {
      try {
        afterInstant = Instant.parse(from);
      } catch (DateTimeParseException notAnInstant) {
        throw door.badRequest(call, "after is an RFC 3339 instant, not " + from);
      }
    }
    Target target = lease.targetId == null ? null : targets.find(lease.targetId);
    if (target == null) {
      String message = "Lease " + id + " is on no target (" + lease.state + ")";
      door.record(call, DockerDoor.NOT_FOUND, message);
      throw TargetRefusal.notFound(message);
    }
    DockerDoor.Call onTarget = call.on(target.id);
    DockerDoor.Call listing = DockerDoor.Call.of(DockerOp.LIST_CONTAINERS, null).on(target.id);
    TargetDocker.Outcome listed = door.exchange(target, listing);
    if (!(listed instanceof TargetDocker.Answered answered)
        || answered.result().status() != DockerStatus.OK) {
      door.settle(target, onTarget, listed);
      throw new IllegalStateException("a listing that is not OK always refuses");
    }
    String container = LeaseLogsController.containerOf(answered.result().body(), lease.id.toString());
    if (container == null) {
      String message = "Lease " + id + " has no container on target " + target.name;
      door.record(onTarget, DockerDoor.NOT_FOUND, message);
      throw TargetRefusal.notFound(message);
    }
    DockerDoor.Call page =
        new DockerDoor.Call(
            target.id,
            leaseId,
            DockerOp.LOG_PAGE,
            container,
            null,
            afterInstant == null ? null : afterInstant.toString(),
            null,
            null);
    DockerResult result = door.settle(target, page, door.exchange(target, page));
    return page(lease.id, result.body(), result.truncated(), afterInstant);
  }

  /**
   * The page the runner answered, its leading lines at or before {@code after} dropped. {@code
   * next} is the last kept line's timestamp; with no line kept it is {@code after}, moved on by one
   * nanosecond when the runner still said more is there — every line of a full page then shares
   * that instant, and asking from it again would answer the same page for ever.
   */
  static LogPage page(UUID leaseId, String body, boolean truncated, Instant after) {
    String text = body == null ? "" : body;
    int start = 0;
    if (after != null) {
      while (start < text.length()) {
        int end = text.indexOf('\n', start);
        int lineEnd = end < 0 ? text.length() : end + 1;
        Instant stamp = stamp(text, start);
        if (stamp == null || stamp.isAfter(after)) {
          break;
        }
        start = lineEnd;
      }
    }
    String kept = text.substring(start);
    Instant last = lastStamp(kept);
    String next;
    if (last != null) {
      next = last.toString();
    } else if (after == null) {
      next = null;
    } else {
      next = (truncated ? after.plusNanos(1) : after).toString();
    }
    return new LogPage(leaseId.toString(), kept, truncated, next);
  }

  /** The timestamp the line at {@code start} begins with, or null when it begins with none. */
  static Instant stamp(String text, int start) {
    int space = text.indexOf(' ', start);
    int newline = text.indexOf('\n', start);
    int end = space < 0 ? newline : newline < 0 ? space : Math.min(space, newline);
    if (end < 0) {
      end = text.length();
    }
    if (end <= start) {
      return null;
    }
    try {
      return Instant.parse(text.substring(start, end));
    } catch (DateTimeParseException notAStamp) {
      return null;
    }
  }

  /** The timestamp of the last line of {@code text} that begins with one, or null. */
  static Instant lastStamp(String text) {
    int end = text.length();
    while (end > 0) {
      int lineEnd = text.charAt(end - 1) == '\n' ? end - 1 : end;
      int lineStart = text.lastIndexOf('\n', lineEnd - 1) + 1;
      Instant stamp = lineEnd > lineStart ? stamp(text, lineStart) : null;
      if (stamp != null) {
        return stamp;
      }
      end = lineStart;
    }
    return null;
  }

  /**
   * Whether the caller reads {@code lease}: an operator reads every lease; any other caller only its
   * own application's (qits-3408).
   */
  private boolean readable(Lease lease) {
    if (identity.hasRole(LeaseController.ADMIN)
        || identity.hasRole(LeaseController.ADMIN_AGENT)
        || identity.hasRole(LeaseController.DESK_ADMIN)) {
      return true;
    }
    String own = owners.application(identity);
    return own != null && own.equals(lease.ownerApp);
  }

  private static UUID uuid(String id) {
    try {
      return UUID.fromString(id);
    } catch (IllegalArgumentException | NullPointerException notAUuid) {
      return null;
    }
  }
}
