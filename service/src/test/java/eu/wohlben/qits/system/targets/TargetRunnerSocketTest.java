package eu.wohlben.qits.system.targets;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.mirrornode.image.MirrorNodeImage;
import eu.wohlben.qits.runner.protocol.Ack;
import eu.wohlben.qits.runner.protocol.Quarantined;
import eu.wohlben.qits.runner.protocol.Reinstated;
import eu.wohlben.qits.runner.protocol.RunnerWire;
import eu.wohlben.qits.runner.protocol.Upgrade;
import eu.wohlben.qits.system.targets.control.SlotAllocator;
import eu.wohlben.qits.system.targets.control.TargetAllocation;
import eu.wohlben.qits.system.targets.entity.Lease;
import eu.wohlben.qits.system.targets.entity.LeaseState;
import eu.wohlben.qits.system.targets.entity.LoginValue;
import eu.wohlben.qits.system.targets.entity.Target;
import eu.wohlben.qits.system.targets.runner.TargetRegistry;
import eu.wohlben.qits.systemrunner.protocol.DesiredState;
import eu.wohlben.qits.systemrunner.protocol.Estate;
import eu.wohlben.qits.systemrunner.protocol.HealthCheck;
import eu.wohlben.qits.systemrunner.protocol.LoginPresence;
import eu.wohlben.qits.systemrunner.protocol.NodeMirror;
import eu.wohlben.qits.systemrunner.protocol.NodeMirrorResets;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerAck;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerProtocol;
import eu.wohlben.qits.workspacedaemon.protocol.WorkspaceImage;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The runner socket end to end: a real WebSocket speaking the protocol jar's frames, against the
 * real registry, allocator and store. What a runner is told, in order; what its reports move; and
 * the sign-in gate, which only a {@code loginState} opens.
 */
@QuarkusTest
class TargetRunnerSocketTest {

  private static final String BEARER = "Bearer runner-client-token";

  private static final String CLIENT = "target-runner-client-lab";

  static final String WORKSPACE_IMAGE = "registry.qits.wohlben.eu/qits/workspace:2026.1";

  static final String CI_IMAGE = "registry.qits.wohlben.eu/qits/build-images/ci-slot:2026.1";

  @TestHTTPResource("/")
  URI base;

  @Inject ContractBearers bearers;

  @Inject TargetAllocation allocation;

  private UUID target;

  @BeforeEach
  void standUp() {
    TargetRows.clear();
    bearers.reset();
    target = UUID.randomUUID();
    TargetRows.target(target, "lab", 0, CLIENT, true);
    bearers.grant(BEARER, CLIENT, "qits:target-runner");
  }

  @AfterEach
  void disarm() {
    bearers.reset();
  }

  /** Dials, says hello with 4 slots, passes the first health check and is greeted with 4. */
  private FakeTargetRunner greetedRunner() throws InterruptedException {
    FakeTargetRunner runner = FakeTargetRunner.dial(base, BEARER);
    runner.hello(4, "qits-system-runner-dot-claude-lab");
    Ack first = runner.await(Ack.class);
    assertEquals(0, first.slots(), "a quarantined target is acked with no slots");
    runner.await(Quarantined.class);
    runner.await(Estate.class);
    HealthCheck check = runner.await(HealthCheck.class);
    runner.healthChecked(check.requestId(), true);
    runner.await(Reinstated.class);
    assertEquals(4, runner.await(Ack.class).slots());
    return runner;
  }

  @Test
  void aGreetedRunnerIsAckedWithTheSlotImagesAndItsSlotsAreTheTotal() throws Exception {
    try (FakeTargetRunner runner = FakeTargetRunner.dial(base, BEARER)) {
      runner.hello(4, "qits-system-runner-dot-claude-lab");
      Ack ack = runner.await(Ack.class);
      SystemRunnerAck extension = SystemRunnerAck.of(ack);
      assertEquals(SystemRunnerProtocol.CAPABILITY_VERSION, ack.capabilityVersion());
      assertEquals("registry.qits.wohlben.eu/qits/build-images/ci-slot", extension.slotImages().ci());
      assertEquals("registry.qits.wohlben.eu/qits/workspace", extension.slotImages().workspace());
      assertEquals("registry.qits.wohlben.eu/qits/project-agent", extension.slotImages().desk());
      assertEquals("registry.qits.wohlben.eu/qits/agent", extension.slotImages().agent());
      assertEquals(
          "registry.qits.wohlben.eu/qits/workspace:" + WorkspaceImage.VERSION,
          extension.probeImage(),
          "no lease names an image and none is configured, so the pinned workspace image wins");
      assertEquals("mirror.qits.wohlben.eu/hub", extension.registryMirrors().get("docker.io"));
      assertEquals(NodeMirror.OFF, extension.nodeMirror(), "gitMirror is off: {git: false}");
      Target row = TargetRows.reloadTarget(target);
      assertEquals(4, row.slotsTotal);
      assertEquals("qits-system-runner-dot-claude-lab", row.credentialVolume);
      assertTrue(row.capabilities.contains("ENGINE-1"), row.capabilities);
    }
  }

  @Test
  void aMovedTotalIsAckedToTheServingRunner() throws Exception {
    // qits-2940: a 6g CI lease ran here, so the memory the node reports sizes the total.
    UUID ran = UUID.randomUUID();
    TargetRows.lease(
        ran,
        eu.wohlben.qits.system.targets.entity.SlotType.CI,
        "qits-ci",
        "run-0",
        LeaseState.ENDED,
        target);
    TargetRows.memoryLimit(ran, "6g");
    long gib = 1024L * 1024 * 1024;
    try (FakeTargetRunner runner = greetedRunner()) {
      // 31.2 − 2 − 8 = 21.2 GiB: three, not the four its hello said.
      runner.inventory(
          List.of(),
          List.of(),
          new eu.wohlben.qits.systemrunner.protocol.NodeMemory(
              null, null, null, (long) (31.2 * gib), 8 * gib));
      runner.await(Ack.class, a -> a.slots() == 3);
      Target row = TargetRows.reloadTarget(target);
      assertEquals(3, row.slotsTotal);
      assertEquals(Integer.valueOf(4), row.slotsReported);
      // An operator's setting below it is acked too, and clearing it acks the memory's again.
      String operator = ContractBearers.bearer("an-operator", "qits:admin");
      given()
          .header("Authorization", operator)
          .contentType("application/json")
          .body("{\"slots\":2}")
          .patch("/system/api/targets/" + target)
          .then()
          .statusCode(200)
          .body("slotsTotal", equalTo(2));
      runner.await(Ack.class, a -> a.slots() == 2);
      given()
          .header("Authorization", operator)
          .contentType("application/json")
          .body("{\"slots\":null}")
          .patch("/system/api/targets/" + target)
          .then()
          .statusCode(200)
          .body("slotsTotal", equalTo(3));
      runner.await(Ack.class, a -> a.slots() == 3);
    }
  }

  @Test
  void aNodeMirrorResetAcksTheServingRunnerWithTheRaisedGenerationAndEveryAckRepeatsIt()
      throws Exception {
    // qits-3021: the option off, a reset still reaches the runner, at once and on every later ack.
    try (FakeTargetRunner runner = greetedRunner()) {
      String operator = ContractBearers.bearer("an-operator", "qits:admin");
      for (int generation = 1; generation <= 2; generation++) {
        given()
            .header("Authorization", operator)
            .contentType("application/json")
            .body("{\"mirror\":\"git\"}")
            .post("/system/api/targets/" + target + "/node-mirror/reset")
            .then()
            .statusCode(202)
            .body("mirrorResets.git.generation", equalTo(generation));
        long wanted = generation;
        runner.await(
            Ack.class,
            a -> new NodeMirrorResets(wanted).equals(SystemRunnerAck.of(a).nodeMirrorResets()));
      }
      assertEquals(2L, TargetRows.reloadTarget(target).nodeMirrorGitResetGeneration);
    }
  }

  @Test
  void aGitMirrorPatchAcksTheServingRunnerWithItsNodeMirrorOnAndOff() throws Exception {
    // qits-3003: no reinstall; the serving connection is acked again with the option.
    IdpStub.reset();
    try (FakeTargetRunner runner = greetedRunner()) {
      String operator = ContractBearers.bearer("an-operator", "qits:admin");
      given()
          .header("Authorization", operator)
          .contentType("application/json")
          .body("{\"gitMirror\":true}")
          .patch("/system/api/targets/" + target)
          .then()
          .statusCode(200)
          .body("gitMirror", equalTo(true));
      Target row = TargetRows.reloadTarget(target);
      NodeMirror on =
          SystemRunnerAck.of(runner.await(Ack.class, a -> SystemRunnerAck.of(a).nodeMirrorOrOff().git()))
              .nodeMirror();
      assertEquals(
          NodeMirror.on(
              "registry.qits.wohlben.eu/qits/qits-mirror-node:" + MirrorNodeImage.VERSION,
              row.nodeMirrorClientId,
              row.nodeMirrorClientSecret,
              "https://idp.qits.wohlben.eu/idp/token",
              "https://githost.qits.wohlben.eu/git",
              "https://events.qits.wohlben.eu",
              "https://projects.qits.wohlben.eu"),
          on);
      assertNotNull(on.clientSecret());
      assertFalse(on.toString().contains(on.clientSecret()), "an ack's mirror never prints it");
      given()
          .header("Authorization", operator)
          .contentType("application/json")
          .body("{\"gitMirror\":false}")
          .patch("/system/api/targets/" + target)
          .then()
          .statusCode(200)
          .body("gitMirror", equalTo(false));
      runner.await(
          Ack.class, a -> NodeMirror.OFF.equals(SystemRunnerAck.of(a).nodeMirror()));
    }
  }

  @Test
  void anArtifactsMirrorPatchAcksTheServingRunnerWithTheRegistryAndTheMirror() throws Exception {
    // qits-3004: the artifacts option alone sends the full object, git off, with the registry and
    // mirror bases; off again is {"git": false}.
    IdpStub.reset();
    try (FakeTargetRunner runner = greetedRunner()) {
      String operator = ContractBearers.bearer("an-operator", "qits:admin");
      given()
          .header("Authorization", operator)
          .contentType("application/json")
          .body("{\"artifactsMirror\":true}")
          .patch("/system/api/targets/" + target)
          .then()
          .statusCode(200)
          .body("artifactsMirror", equalTo(true));
      Target row = TargetRows.reloadTarget(target);
      NodeMirror on =
          SystemRunnerAck.of(
                  runner.await(Ack.class, a -> SystemRunnerAck.of(a).nodeMirrorOrOff().artifacts()))
              .nodeMirror();
      assertEquals(
          new NodeMirror(
              false,
              true,
              false,
              "registry.qits.wohlben.eu/qits/qits-mirror-node:" + MirrorNodeImage.VERSION,
              row.nodeMirrorClientId,
              row.nodeMirrorClientSecret,
              "https://idp.qits.wohlben.eu/idp/token",
              "https://githost.qits.wohlben.eu/git",
              "https://events.qits.wohlben.eu",
              "https://projects.qits.wohlben.eu",
              "https://registry.qits.wohlben.eu",
              "https://mirror.qits.wohlben.eu",
              null,
              "qits.wohlben.eu"),
          on);
      given()
          .header("Authorization", operator)
          .contentType("application/json")
          .body("{\"artifactsMirror\":false}")
          .patch("/system/api/targets/" + target)
          .then()
          .statusCode(200)
          .body("artifactsMirror", equalTo(false));
      runner.await(Ack.class, a -> NodeMirror.OFF.equals(SystemRunnerAck.of(a).nodeMirror()));
    }
  }

  @Test
  void anArtifactsResetAcksTheServingRunnerWithItsGeneration() throws Exception {
    // qits-3004: the artifacts cache's reset rides nodeMirrorResets beside git's.
    try (FakeTargetRunner runner = greetedRunner()) {
      given()
          .header("Authorization", ContractBearers.bearer("an-operator", "qits:admin"))
          .contentType("application/json")
          .body("{\"mirror\":\"artifacts\"}")
          .post("/system/api/targets/" + target + "/node-mirror/reset")
          .then()
          .statusCode(202)
          .body("mirrorResets.artifacts.generation", equalTo(1));
      runner.await(
          Ack.class,
          a -> new NodeMirrorResets(0, 1).equals(SystemRunnerAck.of(a).nodeMirrorResets()));
    }
  }

  @Test
  void anImageMirrorPatchAcksTheServingRunnerWithTheRegistryAndTheImageMirror() throws Exception {
    // qits-3005: the images option alone sends the full object, git and artifacts off, with the
    // registry and image mirror bases; off again is {"git": false}.
    IdpStub.reset();
    try (FakeTargetRunner runner = greetedRunner()) {
      String operator = ContractBearers.bearer("an-operator", "qits:admin");
      given()
          .header("Authorization", operator)
          .contentType("application/json")
          .body("{\"imageMirror\":true}")
          .patch("/system/api/targets/" + target)
          .then()
          .statusCode(200)
          .body("imageMirror", equalTo(true));
      Target row = TargetRows.reloadTarget(target);
      NodeMirror on =
          SystemRunnerAck.of(
                  runner.await(Ack.class, a -> SystemRunnerAck.of(a).nodeMirrorOrOff().images()))
              .nodeMirror();
      assertEquals(
          new NodeMirror(
              false,
              false,
              true,
              "registry.qits.wohlben.eu/qits/qits-mirror-node:" + MirrorNodeImage.VERSION,
              row.nodeMirrorClientId,
              row.nodeMirrorClientSecret,
              "https://idp.qits.wohlben.eu/idp/token",
              "https://githost.qits.wohlben.eu/git",
              "https://events.qits.wohlben.eu",
              "https://projects.qits.wohlben.eu",
              "https://registry.qits.wohlben.eu",
              null,
              "https://mirror.qits.wohlben.eu"),
          on);
      given()
          .header("Authorization", operator)
          .contentType("application/json")
          .body("{\"imageMirror\":false}")
          .patch("/system/api/targets/" + target)
          .then()
          .statusCode(200)
          .body("imageMirror", equalTo(false));
      runner.await(Ack.class, a -> NodeMirror.OFF.equals(SystemRunnerAck.of(a).nodeMirror()));
    }
  }

  @Test
  void anImagesResetAcksTheServingRunnerWithItsGeneration() throws Exception {
    // qits-3005: the image cache's reset rides nodeMirrorResets beside git's and artifacts'.
    try (FakeTargetRunner runner = greetedRunner()) {
      given()
          .header("Authorization", ContractBearers.bearer("an-operator", "qits:admin"))
          .contentType("application/json")
          .body("{\"mirror\":\"images\"}")
          .post("/system/api/targets/" + target + "/node-mirror/reset")
          .then()
          .statusCode(202)
          .body("mirrorResets.images.generation", equalTo(1));
      runner.await(
          Ack.class,
          a -> new NodeMirrorResets(0, 0, 1).equals(SystemRunnerAck.of(a).nodeMirrorResets()));
    }
  }

  @Test
  void aRunnerThatDialsWithTheGitMirrorOnIsAckedWithIt() throws Exception {
    IdpStub.reset();
    given()
        .header("Authorization", ContractBearers.bearer("an-operator", "qits:admin"))
        .contentType("application/json")
        .body("{\"gitMirror\":true}")
        .patch("/system/api/targets/" + target)
        .then()
        .statusCode(200);
    try (FakeTargetRunner runner = FakeTargetRunner.dial(base, BEARER)) {
      runner.hello(4, "qits-system-runner-dot-claude-lab");
      NodeMirror mirror = SystemRunnerAck.of(runner.await(Ack.class)).nodeMirror();
      assertTrue(mirror.git(), "a quarantined target keeps its mirror: " + mirror);
      assertEquals(TargetRows.reloadTarget(target).nodeMirrorClientId, mirror.clientId());
    }
  }

  @Test
  void aPassingHealthCheckReinstatesTheTarget() throws Exception {
    try (FakeTargetRunner runner = greetedRunner()) {
      Target row = TargetRows.reloadTarget(target);
      assertFalse(row.quarantined());
      assertTrue(row.lastHealthCheckOk);
      assertTrue(row.health.contains("\"slots\""), row.health);
    }
  }

  @Test
  void aFailingHealthCheckQuarantinesAgain() throws Exception {
    try (FakeTargetRunner runner = greetedRunner()) {
      String requestId =
          given()
              .header("Authorization", ContractBearers.bearer("an-operator", "qits:admin"))
              .post("/system/api/targets/" + target + "/healthcheck")
              .then()
              .statusCode(202)
              .extract()
              .path("requestId");
      runner.await(HealthCheck.class, c -> c.requestId().equals(requestId));
      runner.healthChecked(requestId, false);
      Quarantined quarantined = runner.await(Quarantined.class);
      assertTrue(quarantined.reason().contains("docker is gone"), quarantined.reason());
      assertEquals(0, runner.await(Ack.class).slots());
    }
  }

  @Test
  void aSignedOutTargetReservedForAgentsIsNeverQuarantinedAndStillRunsCi() throws Exception {
    io.quarkus.narayana.jta.QuarkusTransaction.requiringNew()
        .run(() -> Target.<Target>findById(target).reservedWorkspace = 1);
    // Its first check fails `login` (reserved_workspace 1, nobody signed in) and admits it all the same.
    try (FakeTargetRunner runner = greetedRunner()) {
      Target row = TargetRows.reloadTarget(target);
      assertFalse(row.quarantined(), "login is reported, never a quarantine");
      assertFalse(row.lastHealthCheckOk, "the reported health still fails on login");
      assertTrue(row.health.contains("neither claude nor kimi is signed in"), row.health);

      String ci = LeaseDoorsTest.lease("dev-qits-ci", "CI", "run-cold", CI_IMAGE, "").path("id");
      runner.await(Estate.class, e -> e.leases().stream().anyMatch(l -> l.leaseId().equals(ci)));
      assertEquals(LeaseState.GRANTED, TargetRows.reload(UUID.fromString(ci)).state);

      // A later scheduled check that fails only login keeps it admitted.
      String requestId =
          given()
              .header("Authorization", ContractBearers.bearer("an-operator", "qits:admin"))
              .post("/system/api/targets/" + target + "/healthcheck")
              .then()
              .statusCode(202)
              .extract()
              .path("requestId");
      runner.await(HealthCheck.class, c -> c.requestId().equals(requestId));
      runner.healthChecked(
          requestId,
          List.of(new eu.wohlben.qits.runner.protocol.health.CheckResult("docker", true, null, null)));
      awaitHealthCheck(requestId);
      row = TargetRows.reloadTarget(target);
      assertFalse(row.quarantined());
      assertFalse(row.lastHealthCheckOk);
    }
  }

  @Test
  void aFailingDockerCheckStillQuarantines() throws Exception {
    try (FakeTargetRunner runner = greetedRunner()) {
      String requestId =
          given()
              .header("Authorization", ContractBearers.bearer("an-operator", "qits:admin"))
              .post("/system/api/targets/" + target + "/healthcheck")
              .then()
              .statusCode(202)
              .extract()
              .path("requestId");
      runner.await(HealthCheck.class, c -> c.requestId().equals(requestId));
      runner.healthChecked(
          requestId,
          List.of(
              new eu.wohlben.qits.runner.protocol.health.CheckResult(
                  "docker", false, "the socket is gone", null)));
      Quarantined quarantined = runner.await(Quarantined.class);
      assertTrue(quarantined.reason().contains("docker: the socket is gone"), quarantined.reason());
      assertTrue(TargetRows.reloadTarget(target).quarantined());
    }
  }

  /**
   * qits-1809: a target the dial-back streak quarantined is kept there by its {@code dialback}
   * check while it cools off, though every runner check passes; the first passing check after the
   * cool-off greenlights it and resets the count.
   */
  @Test
  void theDialbackCheckHoldsTheQuarantineUntilTheCoolOffHasPassed() throws Exception {
    try (FakeTargetRunner runner = greetedRunner()) {
      DialbackStreakTest.streak(target, 3, java.time.Instant.now());
      String requestId = requestHealthCheck(runner);
      runner.healthChecked(requestId, true);
      Quarantined quarantined = runner.await(Quarantined.class);
      assertTrue(
          quarantined.reason().contains("dialback: 3 CI lease(s) in a row never dialled back"),
          quarantined.reason());
      assertTrue(TargetRows.reloadTarget(target).quarantined());

      DialbackStreakTest.streak(target, 3, java.time.Instant.now().minus(java.time.Duration.ofMinutes(31)));
      String after = requestHealthCheck(runner);
      runner.healthChecked(after, true);
      runner.await(Reinstated.class);
      Target row = TargetRows.reloadTarget(target);
      assertFalse(row.quarantined());
      assertEquals(0, row.dialbackFailures, "the greenlight resets the count");
    }
  }

  private String requestHealthCheck(FakeTargetRunner runner) throws InterruptedException {
    String requestId =
        given()
            .header("Authorization", ContractBearers.bearer("an-operator", "qits:admin"))
            .post("/system/api/targets/" + target + "/healthcheck")
            .then()
            .statusCode(202)
            .extract()
            .path("requestId");
    runner.await(HealthCheck.class, c -> c.requestId().equals(requestId));
    return requestId;
  }

  private void awaitHealthCheck(String requestId) throws InterruptedException {
    long deadline = System.currentTimeMillis() + FakeTargetRunner.TIMEOUT.toMillis();
    while (System.currentTimeMillis() < deadline) {
      Target row = TargetRows.reloadTarget(target);
      if (row.health != null && row.health.contains(requestId)) {
        return;
      }
      Thread.sleep(25);
    }
    throw new AssertionError("health check " + requestId + " never settled");
  }

  @Test
  void theSignInGateHoldsAnAgentLeaseUntilALoginStateSaysPresent() throws Exception {
    try (FakeTargetRunner runner = greetedRunner()) {
      String workspace =
          LeaseDoorsTest.lease("dev-qits-workspaces-goservice", "WORKSPACE", "17", WORKSPACE_IMAGE, ",\"workKey\":\"ws-17\"")
              .then()
              .statusCode(201)
              .extract()
              .path("id");
      allocation.pass();
      Lease waiting = TargetRows.reload(UUID.fromString(workspace));
      assertEquals(LeaseState.QUEUED, waiting.state);
      assertEquals(SlotAllocator.notSignedIn("lab"), waiting.detail);
      given()
          .header("Authorization", ContractBearers.bearer("an-operator", "qits:admin"))
          .get("/system/api/targets/" + target)
          .then()
          .body("loginCommand", nullValue());

      runner.loginState(LoginPresence.PRESENT, LoginPresence.ABSENT, "qits-system-runner-dot-claude-lab");
      Estate estate =
          runner.await(Estate.class, e -> e.leases().stream().anyMatch(l -> l.leaseId().equals(workspace)));
      var entry = estate.leases().get(0);
      assertEquals(DesiredState.RUNNING, entry.desired());
      assertEquals("ws-17", entry.workVolume(), "the estate carries the work key");
      assertEquals(WORKSPACE_IMAGE, entry.spec().image());
      assertEquals("1001", entry.spec().user());
      assertEquals("2g", entry.spec().limits().memory());
      assertEquals(
          "t", entry.spec().env().get("QITS_TOKEN"), "the runner gets the real env, never the door's");
      Lease granted = TargetRows.reload(UUID.fromString(workspace));
      assertEquals(LeaseState.GRANTED, granted.state);
      assertEquals(target, granted.targetId);
      Target row = TargetRows.reloadTarget(target);
      assertEquals(LoginValue.PRESENT, row.loginClaude);
      given()
          .header("Authorization", ContractBearers.bearer("an-operator", "qits:admin"))
          .get("/system/api/targets/" + target)
          .then()
          .body(
              "loginCommand",
              equalTo(
                  "docker run --rm -it --user 1000 --entrypoint claude -v"
                      + " qits-system-runner-dot-claude-lab:/claude-home -e HOME=/claude-home -e"
                      + " CLAUDE_CONFIG_DIR=/claude-home/.claude"
                      + " "
                      + WORKSPACE_IMAGE))
          .body("kimiLoginCommand", startsWith("docker run --rm -it --user 1000 --entrypoint kimi"));
    }
  }

  @Test
  void theProbeImageIsTheNewestWorkspaceLeasesElseTheNewestDesksAndARunnerIsReAcked()
      throws Exception {
    try (FakeTargetRunner runner = greetedRunner()) {
      // An AGENT lease alone names the probe image ...
      String agent = "registry.qits.wohlben.eu/qits/agent:2026.6";
      LeaseDoorsTest.lease("dev-qits-agents", "AGENT", "a1", agent, "").then().statusCode(201);
      runner.await(Ack.class, a -> agent.equals(SystemRunnerAck.of(a).probeImage()));

      // ... and a DESK lease outranks it.
      String desk = "registry.qits.wohlben.eu/qits/project-agent:2026.7";
      LeaseDoorsTest.lease("dev-qits-projects", "DESK", "d1", desk, "").then().statusCode(201);
      assertEquals(desk, SystemRunnerAck.of(runner.await(Ack.class, a -> desk.equals(SystemRunnerAck.of(a).probeImage()))).probeImage());

      String older = "registry.qits.wohlben.eu/qits/workspace:2026.8";
      LeaseDoorsTest.lease("dev-qits-workspaces-goservice", "WORKSPACE", "w1", older, "").then().statusCode(201);
      runner.await(Ack.class, a -> older.equals(SystemRunnerAck.of(a).probeImage()));

      String newer = "registry.qits.wohlben.eu/qits/workspace:2026.9";
      LeaseDoorsTest.lease("dev-qits-workspaces-goservice", "WORKSPACE", "w2", newer, "").then().statusCode(201);
      runner.await(Ack.class, a -> newer.equals(SystemRunnerAck.of(a).probeImage()));

      // A newer DESK lease does not outrank a WORKSPACE one.
      LeaseDoorsTest.lease("dev-qits-projects", "DESK", "d2", desk + "1", "").then().statusCode(201);
      String w2 =
          LeaseDoorsTest.service("dev-qits-workspaces-goservice")
              .get("/system/api/leases?slotType=WORKSPACE")
              .then()
              .extract()
              .path("find { it.ownerRef == 'w2' }.id");
      // Ending the newest WORKSPACE lease falls back to the next newest one.
      LeaseDoorsTest.service("dev-qits-workspaces-goservice").delete("/system/api/leases/" + w2).then().statusCode(200);
      runner.await(Ack.class, a -> older.equals(SystemRunnerAck.of(a).probeImage()));
    }
  }

  @Test
  void ciIsNeverGatedAndTheInventoryMovesTheLeaseToTheEnd() throws Exception {
    try (FakeTargetRunner runner = greetedRunner()) {
      String id =
          LeaseDoorsTest.lease("dev-qits-ci", "CI", "run-1", CI_IMAGE, "")
              .then()
              .statusCode(201)
              .extract()
              .path("id");
      runner.await(Estate.class, e -> e.leases().stream().anyMatch(l -> l.leaseId().equals(id)));
      assertEquals(LeaseState.GRANTED, TargetRows.reload(UUID.fromString(id)).state);

      runner.inventory(
          List.of(FakeTargetRunner.report(id, eu.wohlben.qits.systemrunner.protocol.LeaseState.RUNNING)),
          List.of());
      awaitState(id, LeaseState.RUNNING);

      LeaseDoorsTest.service("dev-qits-ci")
          .delete("/system/api/leases/" + id)
          .then()
          .statusCode(200)
          .body("state", equalTo("ENDING"));
      runner.await(
          Estate.class,
          e ->
              e.leases().stream()
                  .anyMatch(l -> l.leaseId().equals(id) && l.desired() == DesiredState.ENDED));
      runner.inventory(List.of(), List.of());
      Lease ended = awaitState(id, LeaseState.ENDED);
      assertNotNull(ended.endedAt);
    }
  }

  @Test
  void anExitedLeaseIsKeptRunningInTheEstateUntilItsOwnerEndsItThenDropped() throws Exception {
    try (FakeTargetRunner runner = greetedRunner()) {
      String id =
          LeaseDoorsTest.lease("dev-qits-ci", "CI", "run-2", CI_IMAGE, "").path("id");
      runner.await(Estate.class, e -> e.leases().stream().anyMatch(l -> l.leaseId().equals(id)));
      runner.inventory(
          List.of(FakeTargetRunner.report(id, eu.wohlben.qits.systemrunner.protocol.LeaseState.EXITED)),
          List.of());
      Lease exited = awaitState(id, LeaseState.EXITED);
      assertEquals(0, exited.exitCode);
      assertEquals("RUNNING", allocation.estateOf(target).leases().get(0).desired());
      LeaseDoorsTest.service("dev-qits-ci")
          .delete("/system/api/leases/" + id)
          .then()
          .statusCode(200)
          .body("state", equalTo("ENDED"));
      // ENDED at once (qits-1813: an exited lease's slot is free already), so the estate no longer
      // lists it, and the runner removes a lease container its estate does not list.
      assertTrue(allocation.estateOf(target).leases().isEmpty());
    }
  }

  @Test
  void aDialWhoseSubjectIsNoTargetIsToldItIsDeleted() throws Exception {
    bearers.grant("Bearer stranger", "no-such-client", "qits:target-runner");
    try (FakeTargetRunner runner = FakeTargetRunner.dial(base, "Bearer stranger")) {
      assertEquals(RunnerWire.CLOSE_POLICY_VIOLATION, runner.awaitClose());
      assertEquals(RunnerWire.CloseReason.RUNNER_DELETED, runner.closeReason());
    }
  }

  @Test
  void aRunnerNotAtThePinIsUpgradedAndTakesNothing() throws Exception {
    try (FakeTargetRunner runner = FakeTargetRunner.dial(base, BEARER)) {
      runner.hello("2020.101.1", 4, "v");
      Upgrade upgrade = runner.await(Upgrade.class);
      assertTrue(upgrade.image().startsWith("registry.qits.wohlben.eu/qits/qits-system-runner:"));
      assertEquals(0, runner.await(Ack.class).slots());
    }
  }

  @Test
  void aDeletedTargetsRunnerIsRetired() throws Exception {
    try (FakeTargetRunner runner = greetedRunner()) {
      given()
          .header("Authorization", ContractBearers.bearer("an-operator", "qits:admin"))
          .delete("/system/api/targets/" + target)
          .then()
          .statusCode(204);
      var retire = runner.await(eu.wohlben.qits.runner.protocol.Retire.class);
      assertEquals(eu.wohlben.qits.runner.protocol.Retire.Kind.DELETED, retire.kind());
      assertEquals(RunnerWire.CLOSE_POLICY_VIOLATION, runner.awaitClose());
      assertNull(TargetRows.reloadTarget(target));
    }
  }

  @Test
  void aReregistrationClosesTheReplacedRunnerWithoutRetiringItAndAdmitsTheNewOne()
      throws Exception {
    IdpStub.reset();
    TargetRows.registrationToken(target, "tok-pending", "tok-subject-pending");
    bearers.grant("Bearer the-new-token", "tok-subject-pending", "qits:target-runner-registration");
    try (FakeTargetRunner old = greetedRunner()) {
      given()
          .header("Authorization", "Bearer the-new-token")
          .contentType("application/json")
          .body("{}")
          .post("/system/api/targets/" + target + "/register")
          .then()
          .statusCode(200)
          .body("clientId", equalTo("target-runner-client-1"));
      assertEquals(RunnerWire.CLOSE_POLICY_VIOLATION, old.awaitClose());
      assertEquals(TargetRegistry.REREGISTERED, old.closeReason());
      assertFalse(
          old.received(eu.wohlben.qits.runner.protocol.Retire.class),
          "a re-registered target's old runner must not be told to remove its namespace");
      assertTrue(IdpStub.requests().contains("DELETE /idp/api/clients/" + CLIENT));
    }
    Target row = TargetRows.reloadTarget(target);
    assertEquals("target-runner-client-1", row.clientId);
    try (FakeTargetRunner stale = FakeTargetRunner.dial(base, BEARER)) {
      assertEquals(RunnerWire.CLOSE_POLICY_VIOLATION, stale.awaitClose());
      assertEquals(RunnerWire.CloseReason.RUNNER_DELETED, stale.closeReason());
    }
    bearers.grant("Bearer new-runner-client-token", "target-runner-client-1", "qits:target-runner");
    try (FakeTargetRunner fresh = FakeTargetRunner.dial(base, "Bearer new-runner-client-token")) {
      fresh.hello(4, "qits-system-runner-dot-claude-lab");
      assertEquals(0, fresh.await(Ack.class).slots(), "re-registered, it awaits a health check");
      fresh.await(Quarantined.class);
    }
  }

  private static Lease awaitState(String id, LeaseState state) throws InterruptedException {
    long deadline = System.currentTimeMillis() + FakeTargetRunner.TIMEOUT.toMillis();
    Lease lease = null;
    while (System.currentTimeMillis() < deadline) {
      lease = TargetRows.reload(UUID.fromString(id));
      if (lease.state == state) {
        return lease;
      }
      Thread.sleep(25);
    }
    throw new AssertionError("lease " + id + " never became " + state + "; it is " + lease.state);
  }
}
