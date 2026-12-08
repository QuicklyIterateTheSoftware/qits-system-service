package eu.wohlben.qits.system.targets;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.eventstream.control.CanonicalJson;
import eu.wohlben.qits.runner.protocol.Ack;
import eu.wohlben.qits.system.targets.entity.LeaseState;
import eu.wohlben.qits.system.targets.entity.SlotType;
import eu.wohlben.qits.system.targets.entity.TargetAudit;
import eu.wohlben.qits.system.targets.events.TargetLeaseChanged;
import eu.wohlben.qits.systemrunner.protocol.Docker;
import eu.wohlben.qits.systemrunner.protocol.DockerOp;
import eu.wohlben.qits.systemrunner.protocol.DockerResult;
import eu.wohlben.qits.systemrunner.protocol.DockerStatus;
import eu.wohlben.qits.systemrunner.protocol.Estate;
import eu.wohlben.qits.systemrunner.protocol.LeaseReport;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerAck;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * What a RELEASE step needs from qits-system once a runner runs it (qits-3408): the ack names the
 * release image prefix, the estate spells RELEASE and the volumes through the protocol jar, a
 * release work key starts with {@code rel-}, the owner reads the step's log page by page, and an
 * exited step's lease and events say its exit code and whether the OOM killer stopped it.
 */
@QuarkusTest
class ReleaseStepsTest {

  private static final String LEASES = "/system/api/leases";

  private static final String RELEASE_PREFIX = "registry.qits.wohlben.eu/qits/build-images";

  private static final String CONTAINER = "qits-system-runner-lease-step-abcd1234";

  private static final Duration SETTLE = Duration.ofMillis(300);

  @Inject ContractBearers bearers;

  @Inject RecordingEventBus bus;

  @TestHTTPResource("/")
  URI base;

  private UUID target;

  private FakeTargetRunner runner;

  @BeforeEach
  void clean() {
    TargetRows.clear();
    bearers.reset();
    target = UUID.randomUUID();
    TargetRows.target(target, "lab", 4, "client-lab", false);
    bearers.grant("Bearer runner-lab", "client-lab", "qits:target-runner");
  }

  @AfterEach
  void disarm() {
    if (runner != null) {
      runner.close();
      runner = null;
    }
    bearers.reset();
  }

  /** Dials target {@code lab}'s runner and answers the ack it got. */
  private Ack connect() throws InterruptedException {
    runner = FakeTargetRunner.dial(base, "Bearer runner-lab");
    runner.hello(4, "qits-system-runner-dot-claude-lab");
    Ack ack = runner.await(Ack.class);
    runner.await(Estate.class);
    return ack;
  }

  private static RequestSpecification as(String client, String roles) {
    return given().header("Authorization", ContractBearers.bearer(client, roles));
  }

  private static RequestSpecification release() {
    return as("dev-qits-release", "qits:system");
  }

  private static CompletableFuture<Response> async(Supplier<Response> call) {
    return CompletableFuture.supplyAsync(call);
  }

  /** A RELEASE lease of qits-release in {@code state} on {@code lab}. */
  private UUID step(LeaseState state) {
    UUID id = UUID.randomUUID();
    TargetRows.lease(id, SlotType.RELEASE, "qits-release", "rr-7-build-" + id, state, target);
    return id;
  }

  /** The runner's listing, naming {@link #CONTAINER} for {@code lease}. */
  private String listing(UUID lease) {
    return "[{\"Names\":\"" + CONTAINER + "\",\"Labels\":\"qits.system.runner=" + target
        + ",qits.system.runner.lease=" + lease + "\"}]";
  }

  /** Answers the listing, then hands back the LOG_PAGE request the API sent. */
  private Docker listedThenPage(UUID lease) throws InterruptedException {
    runner.dockerResult(
        runner.await(Docker.class, d -> d.op() == DockerOp.LIST_CONTAINERS), DockerStatus.OK, listing(lease));
    return runner.await(Docker.class, d -> d.op() == DockerOp.LOG_PAGE);
  }

  private void page(Docker request, String body, boolean truncated) {
    runner.send(new DockerResult(request.requestId(), DockerStatus.OK, body, truncated, null, null));
  }

  // --- the ack and the estate --------------------------------------------------------------------

  @Test
  void theAckNamesTheReleaseImagePrefix() throws Exception {
    Ack ack = connect();
    assertEquals(RELEASE_PREFIX, SystemRunnerAck.of(ack).slotImages().release());
  }

  @Test
  void theEstateSpellsReleaseAndTheHeldVolumesThroughTheProtocolJar() throws Exception {
    UUID step = step(LeaseState.RUNNING);
    TargetRows.workVolume("qits-release", "rel-rr-7", target);
    runner = FakeTargetRunner.dial(base, "Bearer runner-lab");
    runner.hello(4, "qits-system-runner-dot-claude-lab");
    runner.await(Ack.class);
    Estate estate =
        runner.await(
            Estate.class,
            e -> e.leases().stream().anyMatch(l -> l.leaseId().equals(step.toString())));
    java.util.Map<String, Object> raw =
        runner.awaitRawEstate(e -> String.valueOf(e.get("leases")).contains(step.toString()));
    assertTrue(
        String.valueOf(raw.get("leases")).contains("slotType=RELEASE"), "the wire: " + raw);
    assertEquals(
        eu.wohlben.qits.systemrunner.protocol.SlotType.RELEASE,
        estate.leases().stream()
            .filter(l -> l.leaseId().equals(step.toString()))
            .findFirst()
            .orElseThrow()
            .slotType());
    assertTrue(estate.workVolumes().contains("rel-rr-7"), estate.workVolumes().toString());
    assertTrue(estate.warmImages().isEmpty(), estate.warmImages().toString());
  }

  // --- the work key ------------------------------------------------------------------------------

  @Test
  void aReleaseWorkKeyMustStartWithRel() {
    String spec =
        "\"spec\":{\"image\":\"" + RELEASE_PREFIX + "/maven:2026.1\",\"user\":\"1001\"}";
    for (String key : List.of("rr-9", "rel-", "release-rr-9", "REL-rr-9")) {
      release()
          .contentType("application/json")
          .body(
              "{\"slotType\":\"RELEASE\",\"ownerRef\":\"rr-9-build\",\"workKey\":\""
                  + key
                  + "\",\"releaseMemory\":100,"
                  + spec
                  + "}")
          .post(LEASES)
          .then()
          .statusCode(400)
          .body("code", equalTo("NOT_A_RELEASE_WORK_KEY"))
          .body("message", containsString("rel-"));
      release()
          .put("/system/api/work-volumes/" + key)
          .then()
          .statusCode(400)
          .body("code", equalTo("NOT_A_RELEASE_WORK_KEY"));
    }
    release()
        .contentType("application/json")
        .body(
            "{\"slotType\":\"RELEASE\",\"ownerRef\":\"rr-9-build\",\"workKey\":\"rel-rr-9\","
                + "\"releaseMemory\":100,"
                + spec
                + "}")
        .post(LEASES)
        .then()
        .statusCode(201)
        .body("workKey", equalTo("rel-rr-9"));
  }

  @Test
  void anotherTypesWorkKeyNeedsNoRelPrefix() {
    as("dev-qits-workspaces-goservice", "qits:system")
        .contentType("application/json")
        .body(
            "{\"slotType\":\"WORKSPACE\",\"ownerRef\":\"9\",\"workKey\":\"ws-9\",\"spec\":{\"image\":"
                + "\"registry.qits.wohlben.eu/qits/workspace:1\",\"user\":\"1000\"}}")
        .post(LEASES)
        .then()
        .statusCode(201)
        .body("workKey", equalTo("ws-9"));
  }

  // --- the exit ----------------------------------------------------------------------------------

  private static LeaseReport exited(UUID lease, int exitCode, Boolean oomKilled) {
    return new LeaseReport(
        lease.toString(),
        eu.wohlben.qits.systemrunner.protocol.LeaseState.EXITED,
        null,
        exitCode,
        null,
        null,
        null,
        null,
        oomKilled);
  }

  @Test
  void anOomKilledStepSaysSoInItsLeaseItsEventsAndItsEnd() throws Exception {
    UUID step = step(LeaseState.RUNNING);
    connect();
    runner.inventory(List.of(exited(step, 137, Boolean.TRUE)), List.of());
    List<TargetLeaseChanged> events =
        bus.await(TargetLeaseChanged.class, e -> e.leaseId().equals(step.toString()), 1, SETTLE);
    TargetLeaseChanged exit = events.get(events.size() - 1);
    assertEquals("EXITED", exit.state());
    assertEquals(Integer.valueOf(137), exit.exitCode());
    assertEquals(Boolean.TRUE, exit.oomKilled());
    assertTrue(CanonicalJson.payload(exit).contains("\"oomKilled\":true"), CanonicalJson.payload(exit));

    release()
        .get(LEASES + "/" + step)
        .then()
        .statusCode(200)
        .body("state", equalTo("EXITED"))
        .body("exitCode", equalTo(137))
        .body("oomKilled", equalTo(true));
    release()
        .delete(LEASES + "/" + step)
        .then()
        .statusCode(200)
        .body("state", equalTo("ENDED"))
        .body("exitCode", equalTo(137))
        .body("oomKilled", equalTo(true));
    TargetLeaseChanged ended =
        bus.await(
                TargetLeaseChanged.class,
                e -> e.leaseId().equals(step.toString()) && e.state().equals("ENDED"),
                1,
                Duration.ZERO)
            .get(0);
    assertEquals(Integer.valueOf(137), ended.exitCode());
    assertEquals(Boolean.TRUE, ended.oomKilled());
  }

  @Test
  void aFailedStepIsNotOomKilled() throws Exception {
    UUID step = step(LeaseState.RUNNING);
    connect();
    runner.inventory(List.of(exited(step, 1, Boolean.FALSE)), List.of());
    TargetLeaseChanged exit =
        bus.await(
                TargetLeaseChanged.class,
                e -> e.leaseId().equals(step.toString()) && e.state().equals("EXITED"),
                1,
                Duration.ZERO)
            .get(0);
    assertEquals(Integer.valueOf(1), exit.exitCode());
    assertEquals(Boolean.FALSE, exit.oomKilled());
    release().get(LEASES + "/" + step).then().body("exitCode", equalTo(1)).body("oomKilled", equalTo(false));
  }

  @Test
  void aLeaseNoRunnerReportedOnLeavesOomKilledOutOfItsEvent() {
    TargetLeaseChanged event =
        new TargetLeaseChanged(
            "l", "qits-ci", "run-1", "CI", null, "QUEUED", null, null, null, null, java.time.Instant.EPOCH);
    assertNull(event.oomKilled());
    assertFalse(CanonicalJson.payload(event).contains("oomKilled"), CanonicalJson.payload(event));
  }

  // --- the log page ------------------------------------------------------------------------------

  @Test
  void theOwnerReadsTheStepLogPageByPage() throws Exception {
    UUID step = step(LeaseState.RUNNING);
    connect();
    CompletableFuture<Response> first = async(() -> release().get(LEASES + "/" + step + "/log-page"));
    Docker one = listedThenPage(step);
    assertEquals(CONTAINER, one.name());
    assertNull(one.since(), "the first page reads from the start");
    page(
        one,
        "2026-12-07T10:00:00.000000001Z cloning\n2026-12-07T10:00:01.500000000Z building\n",
        true);
    first
        .join()
        .then()
        .statusCode(200)
        .body("leaseId", equalTo(step.toString()))
        .body("text", equalTo("2026-12-07T10:00:00.000000001Z cloning\n2026-12-07T10:00:01.500000000Z building\n"))
        .body("truncated", equalTo(true))
        .body("next", equalTo("2026-12-07T10:00:01.500Z"))
        .body("cursor", equalTo("2026-12-07T10:00:01.500Z~1"));

    CompletableFuture<Response> second =
        async(() -> release().get(LEASES + "/" + step + "/log-page?after=2026-12-07T10:00:01.500Z"));
    Docker two = listedThenPage(step);
    assertEquals("2026-12-07T10:00:01.500Z", two.since());
    page(two, "2026-12-07T10:00:01.500000000Z building\n2026-12-07T10:00:09.000000000Z done\n", false);
    second
        .join()
        .then()
        .statusCode(200)
        .body("text", equalTo("2026-12-07T10:00:09.000000000Z done\n"))
        .body("truncated", equalTo(false))
        .body("next", equalTo("2026-12-07T10:00:09Z"))
        .body("cursor", equalTo("2026-12-07T10:00:09Z~1"));

    CompletableFuture<Response> third =
        async(() -> release().get(LEASES + "/" + step + "/log-page?after=2026-12-07T10:00:09Z"));
    page(listedThenPage(step), "2026-12-07T10:00:09.000000000Z done\n", false);
    third
        .join()
        .then()
        .statusCode(200)
        .body("text", equalTo(""))
        .body("next", equalTo("2026-12-07T10:00:09Z"));

    List<TargetAudit> rows = TargetRows.audit(step);
    assertEquals(3, rows.size(), rows.toString());
    assertTrue(rows.stream().allMatch(r -> "DOCKER_LOG_PAGE".equals(r.operation) && "OK".equals(r.outcome)));
    assertTrue(rows.stream().allMatch(r -> CONTAINER.equals(r.resource)));
  }

  @Test
  void anExitedStepsLogIsStillRead() throws Exception {
    UUID step = step(LeaseState.EXITED);
    connect();
    CompletableFuture<Response> call = async(() -> release().get(LEASES + "/" + step + "/log-page"));
    page(listedThenPage(step), "2026-12-07T10:00:00Z killed\n", false);
    call.join().then().statusCode(200).body("text", equalTo("2026-12-07T10:00:00Z killed\n"));
  }

  @Test
  void anOperatorReadsAnyStepLog() throws Exception {
    UUID step = step(LeaseState.RUNNING);
    connect();
    CompletableFuture<Response> call =
        async(() -> as("delivery-desk-admin", "qits:desk-admin").get(LEASES + "/" + step + "/log-page"));
    page(listedThenPage(step), "", false);
    call.join().then().statusCode(200).body("text", equalTo("")).body("next", nullValue());
  }

  @Test
  void anotherApplicationsLeaseReadsAsNoLeaseAndAsksNoRunner() throws Exception {
    UUID step = step(LeaseState.RUNNING);
    connect();
    as("dev-qits-ci", "qits:system")
        .get(LEASES + "/" + step + "/log-page")
        .then()
        .statusCode(404)
        .body("message", equalTo("No lease " + step))
        .body("code", equalTo("NO_SUCH_LEASE"));
    assertFalse(runner.received(Docker.class), "a refused read sends nothing");
    TargetAudit row = TargetRows.audit(step).get(0);
    assertEquals("DOCKER_LOG_PAGE", row.operation);
    assertEquals("NOT_FOUND", row.outcome);
    assertEquals("dev-qits-ci", row.actor);
  }

  @Test
  void aLeaseThatIsNotReleaseHasNoStepLogPage() throws Exception {
    UUID lease = UUID.randomUUID();
    TargetRows.lease(lease, SlotType.WORKSPACE, "qits-workspaces-goservice", "9", LeaseState.RUNNING, target);
    connect();
    as("dev-qits-workspaces-goservice", "qits:system")
        .get(LEASES + "/" + lease + "/log-page")
        .then()
        .statusCode(409)
        .body("code", equalTo("NOT_A_RELEASE_LEASE"));
    assertFalse(runner.received(Docker.class));
    assertEquals("NOT_A_RELEASE_LEASE", TargetRows.audit(lease).get(0).outcome);
  }

  @Test
  void aStepWhoseRunnerIsGoneIsA409() {
    UUID step = step(LeaseState.RUNNING);
    release()
        .get(LEASES + "/" + step + "/log-page")
        .then()
        .statusCode(409)
        .body("code", equalTo("TARGET_UNAVAILABLE"));
    assertEquals("NOT_CONNECTED", TargetRows.audit(step).get(0).outcome);
  }

  @Test
  void aRunnerThatRefusesThePageIsA403() throws Exception {
    UUID step = step(LeaseState.RUNNING);
    connect();
    CompletableFuture<Response> call = async(() -> release().get(LEASES + "/" + step + "/log-page"));
    runner.dockerResult(listedThenPage(step), DockerStatus.REFUSED, "unknown docker op LOG_PAGE");
    call.join().then().statusCode(403).body("code", equalTo("DOCKER_REFUSED"));
  }

  @Test
  void anUnknownLeaseIsA404NoSuchLease() {
    release()
        .get(LEASES + "/" + UUID.randomUUID() + "/log-page")
        .then()
        .statusCode(404)
        .body("code", equalTo("NO_SUCH_LEASE"));
    release()
        .get(LEASES + "/not-a-uuid/log-page")
        .then()
        .statusCode(404)
        .body("code", equalTo("NO_SUCH_LEASE"));
  }

  @Test
  void aQueuedStepAndAGrantedOneWithNoContainerYetHaveNotStarted() throws Exception {
    UUID queued = UUID.randomUUID();
    TargetRows.lease(queued, SlotType.RELEASE, "qits-release", "rr-8-build", LeaseState.QUEUED, null);
    release()
        .get(LEASES + "/" + queued + "/log-page")
        .then()
        .statusCode(404)
        .body("code", equalTo("STEP_NOT_STARTED"))
        .body("message", containsString("on no target"));
    UUID step = step(LeaseState.GRANTED);
    connect();
    CompletableFuture<Response> call = async(() -> release().get(LEASES + "/" + step + "/log-page"));
    runner.dockerResult(
        runner.await(Docker.class, d -> d.op() == DockerOp.LIST_CONTAINERS), DockerStatus.OK, "[]");
    call.join()
        .then()
        .statusCode(404)
        .body("code", equalTo("STEP_NOT_STARTED"))
        .body("message", containsString("has no container"));
  }

  @Test
  void anExitedStepWhoseContainerIsGoneHasNoLogAnyMore() throws Exception {
    UUID step = step(LeaseState.EXITED);
    connect();
    CompletableFuture<Response> listed = async(() -> release().get(LEASES + "/" + step + "/log-page"));
    runner.dockerResult(
        runner.await(Docker.class, d -> d.op() == DockerOp.LIST_CONTAINERS), DockerStatus.OK, "[]");
    listed.join().then().statusCode(404).body("code", equalTo("STEP_LOG_GONE"));

    // Removed between the listing and the page: the runner's NOT_FOUND reads the same.
    CompletableFuture<Response> paged = async(() -> release().get(LEASES + "/" + step + "/log-page"));
    runner.dockerResult(listedThenPage(step), DockerStatus.NOT_FOUND, "no container " + CONTAINER);
    paged.join().then().statusCode(404).body("code", equalTo("STEP_LOG_GONE"));
  }

  @Test
  void aCursorPagesThroughLinesThatShareATimestamp() throws Exception {
    UUID step = step(LeaseState.RUNNING);
    connect();
    String tie = "2026-12-07T10:00:01.500000000Z";
    CompletableFuture<Response> first = async(() -> release().get(LEASES + "/" + step + "/log-page"));
    page(listedThenPage(step), "2026-12-07T10:00:00Z cloning\n" + tie + " one\n" + tie + " two\n", true);
    String cursor = first.join().then().statusCode(200).extract().path("cursor");
    assertEquals("2026-12-07T10:00:01.500Z~2", cursor);

    CompletableFuture<Response> second =
        async(() -> release().queryParam("cursor", cursor).get(LEASES + "/" + step + "/log-page"));
    Docker two = listedThenPage(step);
    assertEquals("2026-12-07T10:00:01.500Z", two.since(), "the runner is asked from the instant");
    page(two, tie + " one\n" + tie + " two\n" + tie + " three\n2026-12-07T10:00:02Z done\n", false);
    second
        .join()
        .then()
        .statusCode(200)
        .body("text", equalTo(tie + " three\n2026-12-07T10:00:02Z done\n"))
        .body("truncated", equalTo(false))
        .body("cursor", equalTo("2026-12-07T10:00:02Z~1"));
  }

  @Test
  void aCursorThatIsNoneOrOneBesideAfterIsA400AndAsksNoRunner() throws Exception {
    UUID step = step(LeaseState.RUNNING);
    connect();
    release()
        .get(LEASES + "/" + step + "/log-page?cursor=2026-12-07T10:00:01Z")
        .then()
        .statusCode(400)
        .body("message", containsString("cursor"));
    release()
        .queryParam("cursor", "2026-12-07T10:00:01Z~1")
        .queryParam("after", "2026-12-07T10:00:01Z")
        .get(LEASES + "/" + step + "/log-page")
        .then()
        .statusCode(400)
        .body("message", containsString("not both"));
    assertFalse(runner.received(Docker.class));
    assertTrue(TargetRows.audit(step).stream().allMatch(r -> "BAD_REQUEST".equals(r.outcome)));
  }

  @Test
  void anAfterThatIsNotAnInstantIsA400AndAsksNoRunner() throws Exception {
    UUID step = step(LeaseState.RUNNING);
    connect();
    release()
        .get(LEASES + "/" + step + "/log-page?after=10m")
        .then()
        .statusCode(400)
        .body("message", containsString("RFC 3339"));
    assertFalse(runner.received(Docker.class));
    assertEquals("BAD_REQUEST", TargetRows.audit(step).get(0).outcome);
  }

  @Test
  void onlyTheLeaseRolesReachTheLogPage() {
    as("dyn-agent", "qits:agent")
        .get(LEASES + "/" + UUID.randomUUID() + "/log-page")
        .then()
        .statusCode(403);
  }
}
