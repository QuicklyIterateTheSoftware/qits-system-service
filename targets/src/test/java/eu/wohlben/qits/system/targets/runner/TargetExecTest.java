package eu.wohlben.qits.system.targets.runner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.runner.protocol.RunnerMessage;
import eu.wohlben.qits.system.targets.control.TargetsConfig;
import eu.wohlben.qits.systemrunner.protocol.DockerStatus;
import eu.wohlben.qits.systemrunner.protocol.Exec;
import eu.wohlben.qits.systemrunner.protocol.ExecOp;
import eu.wohlben.qits.systemrunner.protocol.ExecResult;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Test;

/** {@link TargetExec}'s waits, without a socket (qits-3601). */
class TargetExecTest {

  private static final UUID TARGET = UUID.randomUUID();

  /** A registry whose target is connected or not, and whose send does {@code sent}. */
  private static TargetExec exec(boolean connected, BiFunction<TargetExec, Exec, Boolean> sent) {
    TargetExec exec = new TargetExec();
    exec.registry =
        new TargetRegistry() {
          @Override
          public boolean connected(UUID targetId) {
            return connected;
          }

          @Override
          public boolean send(UUID targetId, RunnerMessage message) {
            return sent.apply(exec, (Exec) message);
          }
        };
    TargetsConfig.Docker docker =
        (TargetsConfig.Docker)
            Proxy.newProxyInstance(
                TargetsConfig.Docker.class.getClassLoader(),
                new Class<?>[] {TargetsConfig.Docker.class},
                (p, m, a) -> Duration.ofMillis(200));
    exec.config =
        (TargetsConfig)
            Proxy.newProxyInstance(
                TargetsConfig.class.getClassLoader(),
                new Class<?>[] {TargetsConfig.class},
                (p, m, a) -> m.getName().equals("docker") ? docker : null);
    return exec;
  }

  private static Exec frame(ExecOp op) {
    return new Exec(UUID.randomUUID(), op, "l1", "e1", null, null, null, null);
  }

  private static ExecResult ok(Exec request) {
    return new ExecResult(request.requestId(), DockerStatus.OK, null, "", null, false, List.of());
  }

  @Test
  void anAnswerFromItsTargetSettlesTheCall() {
    TargetExec exec =
        exec(
            true,
            (e, request) -> {
              e.onResult(UUID.randomUUID(), ok(request)); // another target's: dropped
              e.onResult(TARGET, ok(request));
              return true;
            });
    TargetExec.Outcome outcome = exec.call(TARGET, frame(ExecOp.STATES));
    assertEquals(DockerStatus.OK, assertInstanceOf(TargetExec.Answered.class, outcome).result().status());
    exec.onResult(TARGET, ok(frame(ExecOp.STATES))); // nobody waits: dropped
  }

  @Test
  void noConnectionOrAFrameThatCannotLeaveIsNotConnected() {
    assertInstanceOf(TargetExec.NotConnected.class, exec(false, (e, r) -> true).call(TARGET, frame(ExecOp.CANCEL)));
    assertInstanceOf(TargetExec.NotConnected.class, exec(true, (e, r) -> false).call(TARGET, frame(ExecOp.CANCEL)));
  }

  @Test
  void noAnswerTimesOutAndACancelWaitsItsGraceMore() {
    TargetExec exec = exec(true, (e, r) -> true);
    assertEquals(
        Duration.ofMillis(200),
        assertInstanceOf(TargetExec.TimedOut.class, exec.call(TARGET, frame(ExecOp.LOG_PAGE))).waited());
    assertEquals(Duration.ofMillis(200).plus(TargetExec.CANCEL_GRACE), exec.wait(ExecOp.CANCEL));
  }

  @Test
  void anInterruptedWaitIsATimeoutAndKeepsTheInterrupt() {
    TargetExec exec = exec(true, (e, r) -> true);
    Thread.currentThread().interrupt();
    try {
      assertInstanceOf(TargetExec.TimedOut.class, exec.call(TARGET, frame(ExecOp.STATES)));
      assertTrue(Thread.interrupted());
    } finally {
      Thread.interrupted();
    }
  }
}
