package eu.wohlben.qits.system.targets;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.runner.protocol.Ack;
import eu.wohlben.qits.runner.protocol.Retire;
import eu.wohlben.qits.runner.protocol.RunnerWire;
import eu.wohlben.qits.runner.protocol.Upgrade;
import eu.wohlben.qits.system.targets.events.TargetConnectionChanged;
import eu.wohlben.qits.system.targets.runner.TargetRegistry;
import eu.wohlben.qits.systemrunner.protocol.Estate;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerBinary;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link TargetConnectionChanged} (qits-1674), end to end: a real runner socket against the real
 * registry, and the events as they reach the bus ({@link RecordingEventBus}). One event per FLIP
 * of whether the target is served — exactly one {@code true} for a greeting, exactly one {@code
 * false} for the last close — and none for a handover, where some connection serves throughout.
 *
 * <p>A handover across runner VERSIONS cannot be driven here: the pin is fixed for the life of the
 * process ({@code TargetPins}), so the suite has one version a runner is served at. What it can
 * drive are the two handovers that pin allows — a runner re-dialling at the pin, which replaces its
 * own connection ({@link TargetRegistry#ALREADY_CONNECTED}), and a runner at another version
 * dialling beside the serving one, which is told to upgrade and drains — and both keep the target
 * served at every step, which is the property the registry compares.
 */
@QuarkusTest
class TargetConnectionEventsTest {

  private static final String BEARER = "Bearer runner-client-token";

  private static final String CLIENT = "target-runner-client-lab";

  /** How long a test waits after the events it expects, for one it must not see. */
  private static final Duration SETTLE = Duration.ofMillis(500);

  @TestHTTPResource("/")
  URI base;

  @Inject ContractBearers bearers;

  @Inject RecordingEventBus bus;

  private UUID target;

  @BeforeEach
  void standUp() {
    TargetRows.clear();
    bearers.reset();
    target = UUID.randomUUID();
    TargetRows.target(target, "lab", 0, CLIENT, false);
    bearers.grant(BEARER, CLIENT, "qits:target-runner");
  }

  @AfterEach
  void disarm() {
    bearers.reset();
  }

  /** Dials and says hello at the pin; the target is not quarantined, so it is served at once. */
  private FakeTargetRunner servingRunner() throws InterruptedException {
    FakeTargetRunner runner = FakeTargetRunner.dial(base, BEARER);
    runner.hello(4, "qits-system-runner-dot-claude-lab");
    assertEquals(4, runner.await(Ack.class).slots());
    runner.await(Estate.class);
    return runner;
  }

  /** The target's view, as {@code GET /system/api/targets/{id}} answers it. */
  private ValidatableResponse view() {
    return given()
        .header("Authorization", ContractBearers.bearer("an-operator", "qits:admin"))
        .get("/system/api/targets/" + target)
        .then()
        .statusCode(200);
  }

  /** Dials at a version that is not the pin: told to upgrade, acked with no slots, draining. */
  private FakeTargetRunner upgradingRunner() throws InterruptedException {
    FakeTargetRunner runner = FakeTargetRunner.dial(base, BEARER);
    runner.hello(OLD_VERSION, 4, "qits-system-runner-dot-claude-lab");
    assertEquals(SystemRunnerBinary.VERSION, runner.await(Upgrade.class).version());
    assertEquals(0, runner.await(Ack.class).slots());
    return runner;
  }

  private static final String OLD_VERSION = "2020.101.1";

  private List<TargetConnectionChanged> events(int count) throws InterruptedException {
    return bus.await(
        TargetConnectionChanged.class, e -> e.targetId().equals(target.toString()), count, SETTLE);
  }

  @Test
  void aHelloAtThePinIsAnnouncedAsConnectedOnce() throws Exception {
    try (FakeTargetRunner runner = servingRunner()) {
      List<TargetConnectionChanged> events = events(1);
      assertEquals(1, events.size(), events.toString());
      TargetConnectionChanged connected = events.get(0);
      assertTrue(connected.connected());
      assertEquals("lab", connected.targetName());
      assertEquals(SystemRunnerBinary.VERSION, connected.runnerVersion());
      assertEquals("TargetConnectionChanged", connected.name());
    }
  }

  @Test
  void closingTheSocketIsAnnouncedAsDisconnectedOnce() throws Exception {
    FakeTargetRunner runner = servingRunner();
    events(1);
    runner.close();
    List<TargetConnectionChanged> events = events(2);
    assertEquals(2, events.size(), events.toString());
    TargetConnectionChanged gone = events.get(1);
    assertFalse(gone.connected());
    assertEquals(
        SystemRunnerBinary.VERSION,
        gone.runnerVersion(),
        "the version is the one the connection that stopped serving said");
  }

  @Test
  void aTargetWithNoOpenConnectionReadsDisconnected() {
    view()
        .body("connected", equalTo(false))
        .body("connectionState", equalTo("DISCONNECTED"))
        .body("upgradingFrom", nullValue())
        .body("upgradingTo", nullValue())
        .body("upgradingSince", nullValue())
        .body("connectedSince", nullValue());
  }

  /**
   * qits-3630: a runner told to upgrade drains — online, taking no new leases. It reads UPGRADING,
   * not disconnected, from its version to the pin, and keeps its connectedSince; its close after
   * that is announced DISCONNECTED.
   */
  @Test
  void aDrainingRunnerReadsUpgradingFromItsVersionToThePin() throws Exception {
    FakeTargetRunner stale = upgradingRunner();
    List<TargetConnectionChanged> events = events(1);
    assertEquals(1, events.size(), events.toString());
    TargetConnectionChanged upgrading = events.get(0);
    assertFalse(upgrading.connected(), "a draining runner takes no new leases");
    assertEquals("UPGRADING", upgrading.connectionState());
    assertEquals(SystemRunnerBinary.VERSION, upgrading.upgradingTo());
    assertEquals(OLD_VERSION, upgrading.runnerVersion());

    view()
        .body("connected", equalTo(false))
        .body("connectionState", equalTo("UPGRADING"))
        .body("upgradingFrom", equalTo(OLD_VERSION))
        .body("upgradingTo", equalTo(SystemRunnerBinary.VERSION))
        .body("upgradingSince", notNullValue())
        .body("connectedSince", notNullValue());

    stale.close();
    events = events(2);
    assertEquals(2, events.size(), events.toString());
    TargetConnectionChanged gone = events.get(1);
    assertFalse(gone.connected());
    assertEquals("DISCONNECTED", gone.connectionState());
    assertNull(gone.upgradingTo());
    assertEquals(OLD_VERSION, gone.runnerVersion());
    view().body("connectionState", equalTo("DISCONNECTED")).body("upgradingTo", nullValue());
  }

  /** qits-3630: the successor's hello at the pin ends the upgrade: CONNECTED, announced true. */
  @Test
  void theSuccessorAtThePinEndsTheUpgrade() throws Exception {
    try (FakeTargetRunner stale = upgradingRunner()) {
      assertEquals("UPGRADING", events(1).get(0).connectionState());
      try (FakeTargetRunner successor = servingRunner()) {
        stale.await(Retire.class);
        List<TargetConnectionChanged> events = events(2);
        assertEquals(2, events.size(), events.toString());
        TargetConnectionChanged connected = events.get(1);
        assertTrue(connected.connected());
        assertEquals("CONNECTED", connected.connectionState());
        assertNull(connected.upgradingTo());
        assertEquals(SystemRunnerBinary.VERSION, connected.runnerVersion());
        view()
            .body("connected", equalTo(true))
            .body("connectionState", equalTo("CONNECTED"))
            .body("upgradingFrom", nullValue())
            .body("upgradingTo", nullValue())
            .body("upgradingSince", nullValue());
      }
    }
  }

  @Test
  void aHandoverAnnouncesNothing() throws Exception {
    FakeTargetRunner first = servingRunner();
    assertEquals(1, events(1).size());

    // A runner at another version, beside the serving one: upgraded, draining, never served.
    try (FakeTargetRunner stale = FakeTargetRunner.dial(base, BEARER)) {
      stale.hello("2020.101.1", 4, "qits-system-runner-dot-claude-lab");
      stale.await(Upgrade.class);
      assertEquals(0, stale.await(Ack.class).slots());
    }

    // The runner re-dials at the pin: the new connection replaces the old one.
    try (FakeTargetRunner second = servingRunner()) {
      assertEquals(RunnerWire.CLOSE_POLICY_VIOLATION, first.awaitClose());
      assertEquals(TargetRegistry.ALREADY_CONNECTED, first.closeReason());
      first.close();
      List<TargetConnectionChanged> events = events(1);
      assertEquals(1, events.size(), "a handover keeps the target served: " + events);
      assertTrue(events.get(0).connected());
    }
    List<TargetConnectionChanged> events = events(2);
    assertEquals(2, events.size(), events.toString());
    assertFalse(events.get(1).connected(), "only the last serving connection's close flips it");
  }
}
