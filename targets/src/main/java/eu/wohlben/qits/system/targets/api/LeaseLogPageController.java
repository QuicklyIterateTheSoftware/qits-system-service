package eu.wohlben.qits.system.targets.api;

import eu.wohlben.qits.system.targets.control.Leases;
import eu.wohlben.qits.system.targets.control.OwnerIdentity;
import eu.wohlben.qits.system.targets.control.TargetRefusal;
import eu.wohlben.qits.system.targets.control.Targets;
import eu.wohlben.qits.system.targets.entity.Lease;
import eu.wohlben.qits.system.targets.entity.LeaseState;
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
import org.jboss.logging.Logger;

/**
 * {@code GET /system/api/leases/{id}/log-page} (qits-3408): one page of a RELEASE lease's step log,
 * for its owner to read the log whole while the step runs and after it exited. The step's container
 * is found as {@link LeaseLogsController} finds it (the runner's listing, by the lease label); the
 * page is the runner's {@link DockerOp#LOG_PAGE}: {@code docker logs --timestamps --since}, at most
 * 1 MiB of whole lines, secrets redacted.
 *
 * <p><b>Paging by position</b> (qits-3497). Each line starts with docker's RFC 3339 timestamp, and
 * several lines can share one. A timestamp alone is therefore no position: a page that ends inside
 * a run of lines of one instant would lose the rest of them. {@code cursor} is the position: the
 * last line's instant and how many lines at that instant the log holds up to the page's end
 * ({@link Cursor}). Asked with {@code cursor}, the runner is asked from that instant ({@code
 * --since} includes it) and exactly that many lines at it are dropped, so every line comes once.
 * The runner needs no change for it. Docker writes a container's lines in time order; a log whose
 * clock stepped back is the one this cannot page whole.
 *
 * <p>{@code after} and {@code next} keep their qits-3408 meaning for the readers built on them: the
 * lines after that instant, and the last line's timestamp. They lose the lines that share a
 * page's last instant; {@code cursor} does not. A page read with {@code after} answers a {@code
 * cursor} too, so a reader moves over without a gap. {@code truncated} says more is there now;
 * false says the page reaches the end of the log so far, and a running step may still write more.
 *
 * <p><b>No page</b> is a 404 with a code (qits-3497): {@code NO_SUCH_LEASE}, {@code
 * STEP_NOT_STARTED} (ask again later), {@code STEP_LOG_GONE} (it will not come back). The status
 * stays 404 for the readers that branch on it.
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

  private static final Logger LOG = Logger.getLogger(LeaseLogPageController.class);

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
                      + " values are redacted. Empty when no line is past the position asked",
              required = true)
          String text,
      @Schema(
              description =
                  "More of the log is there now: ask again with cursor = cursor. False: the page"
                      + " reaches the end of the log so far",
              required = true)
          boolean truncated,
      @Schema(
              description =
                  "The `after` of the next page: the last line's timestamp, else the instant asked"
                      + " (null when none was). Lines that share it with the next page's first are"
                      + " lost by `after`; page by `cursor` instead")
          String next,
      @Schema(
              description =
                  "The position after this page, to pass back as `cursor`: every line comes once,"
                      + " also when many share a timestamp (qits-3497). An opaque token; null only"
                      + " when the log is empty and no position was asked")
          String cursor) {}

  /**
   * A position in a step log: every line before {@code at}, and the first {@code seen} lines at
   * {@code at}, were read. {@code seen} is {@link Long#MAX_VALUE} for an {@code after}: all the lines
   * at that instant. Its token is {@code <instant>~<seen>}; readers treat it as opaque.
   */
  record Cursor(Instant at, long seen) {

    static final char SEPARATOR = '~';

    static Cursor after(Instant at) {
      return new Cursor(at, Long.MAX_VALUE);
    }

    String token() {
      return at.toString() + SEPARATOR + seen;
    }

    /** The cursor {@code token} spells, or null when it spells none. */
    static Cursor parse(String token) {
      int separator = token.lastIndexOf(SEPARATOR);
      if (separator <= 0) {
        return null;
      }
      try {
        long seen = Long.parseLong(token.substring(separator + 1));
        return seen < 0 ? null : new Cursor(Instant.parse(token.substring(0, separator)), seen);
      } catch (NumberFormatException | DateTimeParseException notACursor) {
        return null;
      }
    }
  }

  @GET
  @Produces(MediaType.APPLICATION_JSON)
  @Operation(
      operationId = "leaseLogPage",
      summary =
          "One page of a RELEASE lease's step log: the lines past `cursor` (or after `after`), at"
              + " most 1 MiB. Its owner reads its own lease; an operator any (qits-3408, qits-3497)")
  @APIResponse(
      responseCode = "200",
      description = "The page",
      content = @Content(schema = @Schema(implementation = LogPage.class)))
  @APIResponse(
      responseCode = "400",
      description =
          "`after` is not an RFC 3339 instant, `cursor` is not a page's cursor, or both are given")
  @APIResponse(
      responseCode = "403",
      description = "DOCKER_REFUSED: the runner refused the page (a runner before qits-3372)")
  @APIResponse(
      responseCode = "404",
      description =
          "NO_SUCH_LEASE: no such lease, or not the caller's; STEP_NOT_STARTED: the lease is QUEUED,"
              + " on no target, or GRANTED with no container yet (ask again later); STEP_LOG_GONE:"
              + " the lease is past running and its container is not there")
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
                  "An RFC 3339 instant, the `next` of the page before: the lines after it. Absent"
                      + " (with no `cursor`) reads from the start. Prefer `cursor`")
          @QueryParam("after")
          String after,
      @Parameter(
              description =
                  "The `cursor` of the page before: the lines past it, none lost or repeated."
                      + " Absent (with no `after`) reads from the start; not with `after`")
          @QueryParam("cursor")
          String cursor) {
    UUID leaseId = uuid(id);
    String afterAsked = after == null || after.isBlank() ? null : after.strip();
    String cursorAsked = cursor == null || cursor.isBlank() ? null : cursor.strip();
    DockerDoor.Call call =
        new DockerDoor.Call(
            null,
            leaseId,
            DockerOp.LOG_PAGE,
            null,
            null,
            cursorAsked != null ? cursorAsked : afterAsked,
            null,
            null);
    Lease lease = leaseId == null ? null : leases.find(leaseId);
    if (lease == null || !readable(lease)) {
      String message = "No lease " + id;
      door.record(call.naming(leaseId == null ? id : null), DockerDoor.NOT_FOUND, message);
      throw TargetRefusal.notFound(TargetRefusal.NO_SUCH_LEASE, message);
    }
    if (!lease.slotType.usesReleaseMemory()) {
      String message =
          "Lease " + id + " is " + lease.slotType + "; only a RELEASE or IMAGE_BUILD lease has a step log page";
      door.record(call, NOT_A_RELEASE_LEASE, message);
      throw TargetRefusal.conflict(TargetRefusal.NOT_A_RELEASE_LEASE, message);
    }
    Cursor from = position(call, afterAsked, cursorAsked);
    Target target = lease.targetId == null ? null : targets.find(lease.targetId);
    if (target == null) {
      String message = "Lease " + id + " is on no target (" + lease.state + ")";
      door.record(call, DockerDoor.NOT_FOUND, message);
      throw TargetRefusal.notFound(noStep(lease), message);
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
      String message =
          "Lease " + id + " has no container on target " + target.name + " (" + lease.state + ")";
      door.record(onTarget, DockerDoor.NOT_FOUND, message);
      throw TargetRefusal.notFound(noStep(lease), message);
    }
    DockerDoor.Call page =
        new DockerDoor.Call(
            target.id,
            leaseId,
            DockerOp.LOG_PAGE,
            container,
            null,
            from == null ? null : from.at().toString(),
            null,
            null);
    DockerResult result;
    try {
      result = door.settle(target, page, door.exchange(target, page));
    } catch (TargetRefusal refusal) {
      if (refusal.status() == 404 && refusal.code() == null) {
        // Removed between the listing and the page: gone, as a container the listing lacks.
        throw TargetRefusal.notFound(TargetRefusal.STEP_LOG_GONE, refusal.getMessage());
      }
      throw refusal;
    }
    LogPage answer = page(lease.id, result.body(), result.truncated(), from);
    if (from != null && answer.text().isEmpty() && result.truncated()) {
      LOG.warnf(
          "the step log of lease %s holds more than a page of lines at %s; the page moves past"
              + " them",
          lease.id,
          from.at());
    }
    return answer;
  }

  /** The position {@code after} or {@code cursor} asks, null for the start, or a 400. */
  private Cursor position(DockerDoor.Call call, String after, String cursor) {
    if (after != null && cursor != null) {
      throw door.badRequest(call, "ask with after or with cursor, not both");
    }
    if (cursor != null) {
      Cursor parsed = Cursor.parse(cursor);
      if (parsed == null) {
        throw door.badRequest(call, "cursor is the cursor of a page before, not " + cursor);
      }
      return parsed;
    }
    if (after == null) {
      return null;
    }
    try {
      return Cursor.after(Instant.parse(after));
    } catch (DateTimeParseException notAnInstant) {
      throw door.badRequest(call, "after is an RFC 3339 instant, not " + after);
    }
  }

  /**
   * Why a lease with no container has no page: a step not started yet (QUEUED, GRANTED), else one
   * whose container is gone.
   */
  static String noStep(Lease lease) {
    return lease.state == LeaseState.QUEUED || lease.state == LeaseState.GRANTED
        ? TargetRefusal.STEP_NOT_STARTED
        : TargetRefusal.STEP_LOG_GONE;
  }

  /**
   * The page the runner answered from {@code from}'s instant (null: from the start), the lines
   * {@code from} already read dropped. A line without a timestamp of its own is counted at the
   * instant of the line before it.
   *
   * <p>{@code cursor} is the last kept line's instant and the number of lines at it in the
   * runner's answer: the answer starts at or before that instant, so it holds every one of them.
   * With no line kept it is {@code from} (its lines at the instant counted, for an {@code after});
   * when the runner still said more is there, every line of a full page was one already read at
   * that instant, so it moves on by one nanosecond rather than answer the same page for ever.
   * {@code next} is qits-3408's: the last kept line's timestamp, else the instant asked, moved on
   * by one nanosecond when the page was full.
   */
  static LogPage page(UUID leaseId, String body, boolean truncated, Cursor from) {
    String text = body == null ? "" : body;
    int start = 0;
    if (from != null) {
      Instant current = null;
      long atFrom = 0;
      while (start < text.length()) {
        Instant stamp = stamp(text, start);
        Instant line = stamp != null ? stamp : current;
        if (line == null || line.isAfter(from.at())) {
          break;
        }
        if (line.equals(from.at())) {
          if (atFrom >= from.seen()) {
            break;
          }
          atFrom++;
        }
        current = line;
        start = lineEnd(text, start);
      }
    }
    String kept = text.substring(start);
    Instant lastKept = lastInstant(text, start);
    Cursor next;
    if (lastKept != null) {
      next = new Cursor(lastKept, linesAt(text, lastKept));
    } else if (from == null) {
      next = null;
    } else if (truncated) {
      next = new Cursor(from.at().plusNanos(1), 0);
    } else {
      long seen = from.seen() == Long.MAX_VALUE ? linesAt(text, from.at()) : from.seen();
      next = new Cursor(from.at(), seen);
    }
    Instant last = lastStamp(kept);
    String nextAfter;
    if (last != null) {
      nextAfter = last.toString();
    } else if (from == null) {
      nextAfter = null;
    } else {
      nextAfter = (truncated ? from.at().plusNanos(1) : from.at()).toString();
    }
    return new LogPage(
        leaseId.toString(), kept, truncated, nextAfter, next == null ? null : next.token());
  }

  /** Where the line at {@code start} ends: past its newline, or the end of {@code text}. */
  private static int lineEnd(String text, int start) {
    int end = text.indexOf('\n', start);
    return end < 0 ? text.length() : end + 1;
  }

  /**
   * The instant of the last line from {@code from} on, a line without a timestamp counted at the
   * one before it (from the start of {@code text}); null when no line there has one.
   */
  private static Instant lastInstant(String text, int from) {
    Instant current = null;
    Instant last = null;
    for (int start = 0; start < text.length(); start = lineEnd(text, start)) {
      Instant stamp = stamp(text, start);
      if (stamp != null) {
        current = stamp;
      }
      if (start >= from && current != null) {
        last = current;
      }
    }
    return last;
  }

  /** How many lines of {@code text} are at {@code at}, a line without a timestamp at the one before. */
  static long linesAt(String text, Instant at) {
    Instant current = null;
    long count = 0;
    for (int start = 0; start < text.length(); start = lineEnd(text, start)) {
      Instant stamp = stamp(text, start);
      if (stamp != null) {
        current = stamp;
      }
      if (at.equals(current)) {
        count++;
      }
    }
    return count;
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
