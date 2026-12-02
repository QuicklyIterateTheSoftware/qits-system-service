package eu.wohlben.qits.system.targets.runner;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.system.targets.runner.TargetCommissionReconcile.Credentials;
import org.junit.jupiter.api.Test;

/** Which {@code target-runner} and {@code node-mirror} clients a target row keeps alive. */
class TargetCommissionReconcileTest {

  @Test
  void aGoneTargetSparesNothing() {
    assertFalse(TargetCommissionReconcile.spares(null, "client-1"));
  }

  @Test
  void aRegisteredTargetSparesOnlyItsOwnClient() {
    Credentials row = new Credentials("client-1", null, null);
    assertTrue(TargetCommissionReconcile.spares(row, "client-1"));
    assertFalse(TargetCommissionReconcile.spares(row, "client-0"));
  }

  @Test
  void anUnregisteredTargetSparesEveryClientOfIt() {
    Credentials row = new Credentials(null, "tok-1", null);
    assertTrue(TargetCommissionReconcile.spares(row, "client-1"));
    assertTrue(TargetCommissionReconcile.spares(new Credentials(null, null, null), "client-1"));
  }

  @Test
  void aPendingRegistrationTokenSparesEveryClientOfItsTarget() {
    Credentials rotated = new Credentials("client-1", "tok-2", null);
    assertTrue(TargetCommissionReconcile.spares(rotated, "client-1"), "the running runner's");
    assertTrue(
        TargetCommissionReconcile.spares(rotated, "client-2"),
        "a re-registration's, commissioned before the row names it");
  }

  @Test
  void aNodeMirrorClientIsSparedOnlyByTheRowThatNamesIt() {
    Credentials on = new Credentials("client-1", null, "mirror-1");
    assertTrue(TargetCommissionReconcile.sparesNodeMirror(on, "mirror-1", false));
    assertFalse(TargetCommissionReconcile.sparesNodeMirror(on, "mirror-0", false), "a replaced one");
    assertFalse(
        TargetCommissionReconcile.sparesNodeMirror(
            new Credentials("client-1", null, null), "mirror-1", false),
        "the option is off");
    assertFalse(TargetCommissionReconcile.sparesNodeMirror(null, "mirror-1", false), "gone");
  }

  @Test
  void aNodeMirrorBeingCommissionedSparesEveryClientOfItsTarget() {
    assertTrue(
        TargetCommissionReconcile.sparesNodeMirror(
            new Credentials("client-1", null, null), "mirror-2", true),
        "commissioned before the row names it");
  }
}
