package eu.wohlben.qits.system.targets.runner;

import eu.wohlben.qits.system.targets.control.TargetsConfig;
import eu.wohlben.qits.systemrunner.protocol.Exec;
import eu.wohlben.qits.systemrunner.protocol.ExecOp;
import eu.wohlben.qits.systemrunner.protocol.ExecResult;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.jboss.logging.Logger;

/**
 * <b>One command request and its answer</b> (qits-3601): sends an {@link Exec} frame on the
 * target's serving connection and waits for the {@link ExecResult} with the same {@code
 * requestId}, as {@link TargetDocker} waits for a docker frame. A result is taken only from the
 * target the request went to; one arriving after its asker gave up is dropped.
 *
 * <p>The wait is {@code qits.system.targets.docker.timeout} (30 s); a {@link ExecOp#CANCEL} waits
 * {@link #CANCEL_GRACE} more, the runner's TERM-to-KILL grace.
 */
@ApplicationScoped
public class TargetExec {

  private static final Logger LOG = Logger.getLogger(TargetExec.class);

  /** The runner's grace between TERM and KILL on a cancel. */
  static final Duration CANCEL_GRACE = Duration.ofSeconds(10);

  @Inject TargetRegistry registry;

  @Inject TargetsConfig config;

  private record Pending(UUID targetId, CompletableFuture<ExecResult> answer) {}

  private final ConcurrentHashMap<UUID, Pending> pending = new ConcurrentHashMap<>();

  /** How a call ended: the runner's answer, or why there is none. */
  public sealed interface Outcome {}

  /** The runner answered. */
  public record Answered(ExecResult result) implements Outcome {}

  /** The target holds no live socket, or the frame could not leave. */
  public record NotConnected() implements Outcome {}

  /** No answer within {@code waited}. */
  public record TimedOut(Duration waited) implements Outcome {}

  /** Sends {@code request} to {@code targetId} and waits for its answer. Blocks the caller. */
  public Outcome call(UUID targetId, Exec request) {
    if (!registry.connected(targetId)) {
      return new NotConnected();
    }
    Duration wait = wait(request.op());
    CompletableFuture<ExecResult> answer = new CompletableFuture<>();
    pending.put(request.requestId(), new Pending(targetId, answer));
    try {
      if (!registry.send(targetId, request)) {
        return new NotConnected();
      }
      return new Answered(answer.get(wait.toMillis(), TimeUnit.MILLISECONDS));
    } catch (TimeoutException late) {
      LOG.infof(
          "Target %s did not answer exec %s %s within %s",
          targetId, request.op(), request.requestId(), wait);
      return new TimedOut(wait);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return new TimedOut(wait);
    } catch (ExecutionException impossible) {
      throw new IllegalStateException(impossible.getCause());
    } finally {
      pending.remove(request.requestId());
    }
  }

  /** A runner's answer, from the socket: settles its request when that went to this target. */
  void onResult(UUID targetId, ExecResult result) {
    Pending waiting = pending.get(result.requestId());
    if (waiting == null || !waiting.targetId().equals(targetId)) {
      LOG.debugf(
          "Dropped an exec-result %s from target %s: nobody waits for it",
          result.requestId(), targetId);
      return;
    }
    waiting.answer().complete(result);
  }

  Duration wait(ExecOp op) {
    Duration base = config.docker().timeout();
    return op == ExecOp.CANCEL ? base.plus(CANCEL_GRACE) : base;
  }
}
