package eu.wohlben.qits.system.targets.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.system.targets.entity.Target;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@link Targets#setMirrors} (qits-3003 git, qits-3004 artifacts): one {@code node-mirror} client
 * serves both options. The first option on takes the commissioned client, the row keeps it while
 * either is on, and the last one off gives it back.
 */
class NodeMirrorOptionsTest {

  private static Target row(boolean git, boolean artifacts) {
    Target row = new Target();
    row.gitMirror = git;
    row.artifactsMirror = artifacts;
    if (git || artifacts) {
      row.nodeMirrorClientId = "held";
      row.nodeMirrorClientSecret = "held-secret";
    }
    return row;
  }

  @Test
  void theArtifactsOptionTurnedOnFirstTakesTheCommissionedClient() {
    Target row = row(false, false);
    List<String> released = new ArrayList<>();
    Targets.setMirrors(
        row, new Targets.MirrorOptions(null, true).withClient("fresh", "fresh-secret"), released);
    assertFalse(row.gitMirror);
    assertTrue(row.artifactsMirror);
    assertEquals("fresh", row.nodeMirrorClientId);
    assertEquals("fresh-secret", row.nodeMirrorClientSecret);
    assertEquals(List.of(), released);
  }

  @Test
  void theSecondOptionOnKeepsTheClientTheFirstHolds() {
    Target row = row(true, false);
    List<String> released = new ArrayList<>();
    Targets.setMirrors(row, new Targets.MirrorOptions(null, true), released);
    assertTrue(row.gitMirror);
    assertTrue(row.artifactsMirror);
    assertEquals("held", row.nodeMirrorClientId);
    assertEquals(List.of(), released);
  }

  @Test
  void aClientCommissionedWhileTheRowHeldOneIsGivenBack() {
    Target row = row(true, false);
    List<String> released = new ArrayList<>();
    Targets.setMirrors(
        row, new Targets.MirrorOptions(null, true).withClient("raced", "raced-secret"), released);
    assertEquals("held", row.nodeMirrorClientId);
    assertEquals(List.of("raced"), released);
  }

  @Test
  void oneOptionOffKeepsTheClientWhileTheOtherIsOn() {
    Target git = row(true, true);
    List<String> released = new ArrayList<>();
    Targets.setMirrors(git, new Targets.MirrorOptions(false, null), released);
    assertFalse(git.gitMirror);
    assertTrue(git.artifactsMirror);
    assertEquals("held", git.nodeMirrorClientId);
    assertEquals(List.of(), released);

    Target artifacts = row(true, true);
    Targets.setMirrors(artifacts, new Targets.MirrorOptions(null, false), released);
    assertTrue(artifacts.gitMirror);
    assertFalse(artifacts.artifactsMirror);
    assertEquals("held", artifacts.nodeMirrorClientId);
    assertEquals(List.of(), released);
  }

  @Test
  void theLastOptionOffGivesTheClientBack() {
    Target row = row(false, true);
    List<String> released = new ArrayList<>();
    Targets.setMirrors(row, new Targets.MirrorOptions(null, false), released);
    assertFalse(row.gitMirror);
    assertFalse(row.artifactsMirror);
    assertNull(row.nodeMirrorClientId);
    assertNull(row.nodeMirrorClientSecret);
    assertEquals(List.of("held"), released);
  }

  @Test
  void bothOffAtOnceGivesTheClientBack() {
    Target row = row(true, true);
    List<String> released = new ArrayList<>();
    Targets.setMirrors(row, new Targets.MirrorOptions(false, false), released);
    assertFalse(row.gitMirror || row.artifactsMirror);
    assertNull(row.nodeMirrorClientId);
    assertEquals(List.of("held"), released);
  }

  @Test
  void anOptionTurnedOnWithoutAClientIsAProgrammingError() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            Targets.setMirrors(
                row(false, false), new Targets.MirrorOptions(null, true), new ArrayList<>()));
  }

  @Test
  void theOptionsNeverPrintTheSecret() {
    String printed =
        new Targets.MirrorOptions(true, true).withClient("id", "s3cr3t-value").toString();
    assertFalse(printed.contains("s3cr3t-value"), printed);
  }
}
