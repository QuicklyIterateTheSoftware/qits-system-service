package eu.wohlben.qits.system.targets;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.system.targets.control.Targets;
import eu.wohlben.qits.system.targets.entity.LeaseState;
import eu.wohlben.qits.system.targets.entity.SlotType;
import eu.wohlben.qits.system.targets.entity.Target;
import eu.wohlben.qits.system.targets.idp.TargetRunnerCommissioner;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerBinary;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The {@code /system/api/targets} doors against a real store and the idp stub. */
@QuarkusTest
class TargetDoorsTest {

  private static final String API = "/system/api/targets";

  @Inject Targets targets;

  @Inject ContractBearers bearers;

  @Inject RecordingEventBus bus;

  @Inject TargetRunnerCommissioner commissioner;

  @TestHTTPResource("/")
  java.net.URI base;

  @BeforeEach
  void clean() {
    TargetRows.clear();
    IdpStub.reset();
    bearers.reset();
  }

  @AfterEach
  void disarm() {
    bearers.reset();
  }

  private static RequestSpecification as(String user, String roles) {
    return given().header("Authorization", ContractBearers.bearer(user, roles));
  }

  private static RequestSpecification admin() {
    return as("an-operator", "qits:admin");
  }

  private static Response create(String name, String reservations) {
    return admin()
        .contentType("application/json")
        .body(
            "{\"name\":\""
                + name
                + "\",\"description\":\"the lab box\",\"reservations\":"
                + reservations
                + "}")
        .post(API);
  }

  @Test
  void aCreateAnswersTheTargetItsTokenAndItsInstallLineOnce() {
    Response created = create("lab", "{\"ci\":2,\"workspace\":1}");
    created.then().statusCode(201);
    String id = created.path("target.id");
    created
        .then()
        .body("target.name", equalTo("lab"))
        .body("target.reservations.ci", equalTo(2))
        .body("target.reservations.workspace", equalTo(1))
        .body("target.reservations.desk", equalTo(0))
        .body("target.reservations.agent", equalTo(0))
        .body("target.quarantined", is(true))
        .body("target.connected", is(false))
        .body("target.loginCommand", nullValue())
        .body("registrationToken", equalTo("qits_tok_suite-1"))
        .body("installLine", startsWith("curl -fsSL -H 'Authorization: Bearer qits_tok_suite-1' "))
        .body("installLine", containsString("https://system.qits.wohlben.eu/system/api/targets/install.sh"))
        .body("installLine", containsString("QITS_SYSTEM_RUNNER_ID='" + id + "'"))
        .body("installLine", containsString("QITS_SYSTEM_RUNNER_SLOTS='3'"));
    assertEquals(java.util.List.of("POST /idp/api/tokens"), IdpStub.requests());
    Target row = targets.get(UUID.fromString(id));
    assertEquals("tok-1", row.registrationTokenId);
    assertEquals("tok-subject-1", row.registrationTokenSubject);
  }

  @Test
  void aTakenOrMalformedNameIsRefusedBeforeAnythingIsMinted() {
    create("lab", "null").then().statusCode(201);
    IdpStub.reset();
    create("lab", "null").then().statusCode(409).body("code", equalTo("TARGET_NAME_TAKEN"));
    create("Not A Name", "null").then().statusCode(400);
    create("neg", "{\"ci\":-1}").then().statusCode(400);
    assertEquals(java.util.List.of(), IdpStub.requests());
  }

  @Test
  void anAgentReadsTargetsAndDeclaresNone() {
    create("lab", "null").then().statusCode(201);
    as("dyn-agent", "qits:agent").get(API).then().statusCode(200).body("name", hasItem("lab"));
    as("dyn-agent", "qits:agent")
        .contentType("application/json")
        .body("{\"name\":\"other\"}")
        .post(API)
        .then()
        .statusCode(403);
  }

  @Test
  void theReservationsMayNotExceedAReportedTotal() {
    UUID id = UUID.randomUUID();
    TargetRows.target(id, "lab", 4, "client-lab", false);
    admin()
        .contentType("application/json")
        .body("{\"reservations\":{\"ci\":2,\"workspace\":2,\"desk\":1}}")
        .patch(API + "/" + id)
        .then()
        .statusCode(409)
        .body("code", equalTo("RESERVATIONS_EXCEED_TOTAL"));
    // The agent's reservation counts toward the sum as the desk's does.
    admin()
        .contentType("application/json")
        .body("{\"reservations\":{\"ci\":2,\"workspace\":2,\"agent\":1}}")
        .patch(API + "/" + id)
        .then()
        .statusCode(409)
        .body("code", equalTo("RESERVATIONS_EXCEED_TOTAL"));
    admin()
        .contentType("application/json")
        .body("{\"reservations\":{\"ci\":2,\"workspace\":1,\"agent\":1}}")
        .patch(API + "/" + id)
        .then()
        .statusCode(200)
        .body("reservations.agent", equalTo(1));
    assertEquals(1, targets.get(id).reservedAgent);
    admin()
        .contentType("application/json")
        .body("{\"reservations\":{\"ci\":2,\"workspace\":2,\"agent\":0}, \"description\":\"four slots\"}")
        .patch(API + "/" + id)
        .then()
        .statusCode(200)
        .body("reservations.ci", equalTo(2))
        .body("reservations.workspace", equalTo(2))
        .body("description", equalTo("four slots"));
  }

  private static Response patch(UUID id, String body) {
    return admin().contentType("application/json").body(body).patch(API + "/" + id);
  }

  @Test
  void maximumsAreSetReadBackMergedAndClearedByAnExplicitNull() {
    UUID id = UUID.randomUUID();
    TargetRows.target(id, "lab", 8, "client-lab", false);
    admin()
        .get(API + "/" + id)
        .then()
        .statusCode(200)
        .body("maximums.ci", nullValue())
        .body("maximums.workspace", nullValue())
        .body("maximums.desk", nullValue())
        .body("maximums.agent", nullValue());
    patch(
            id,
            "{\"reservations\":{\"ci\":2,\"workspace\":1},\"maximums\":{\"ci\":2,\"desk\":3,\"agent\":2}}")
        .then()
        .statusCode(200)
        .body("maximums.ci", equalTo(2))
        .body("maximums.workspace", nullValue())
        .body("maximums.desk", equalTo(3))
        .body("maximums.agent", equalTo(2));
    // A member left out keeps its value; a maximum above the total is allowed.
    patch(id, "{\"maximums\":{\"workspace\":12}}")
        .then()
        .statusCode(200)
        .body("maximums.ci", equalTo(2))
        .body("maximums.workspace", equalTo(12))
        .body("maximums.desk", equalTo(3))
        .body("maximums.agent", equalTo(2));
    Target row = targets.get(id);
    assertEquals(Integer.valueOf(2), row.maxCi);
    assertEquals(Integer.valueOf(12), row.maxWorkspace);
    assertEquals(Integer.valueOf(3), row.maxDesk);
    assertEquals(Integer.valueOf(2), row.maxAgent);
    admin()
        .get(API)
        .then()
        .statusCode(200)
        .body("find { it.name == 'lab' }.maximums.ci", equalTo(2));
    // An explicit null clears one; a patch naming no maximums keeps them all.
    patch(id, "{\"maximums\":{\"desk\":null,\"agent\":null}}")
        .then()
        .statusCode(200)
        .body("maximums.ci", equalTo(2))
        .body("maximums.workspace", equalTo(12))
        .body("maximums.desk", nullValue())
        .body("maximums.agent", nullValue());
    patch(id, "{\"description\":\"eight slots\"}")
        .then()
        .statusCode(200)
        .body("maximums.ci", equalTo(2))
        .body("maximums.desk", nullValue());
    assertNull(targets.get(id).maxDesk);
    assertNull(targets.get(id).maxAgent);
  }

  @Test
  void aMaximumBelowItsReservationOrMalformedIsRefused() {
    UUID id = UUID.randomUUID();
    TargetRows.target(id, "lab", 8, "client-lab", false);
    patch(id, "{\"reservations\":{\"ci\":2}}").then().statusCode(200);
    patch(id, "{\"maximums\":{\"ci\":1}}")
        .then()
        .statusCode(409)
        .body("code", equalTo("MAXIMUM_BELOW_RESERVATION"));
    // The resulting values decide: a reservation raised over a standing maximum is refused too,
    // and nothing of a refused patch is kept.
    patch(id, "{\"maximums\":{\"ci\":3}}").then().statusCode(200);
    patch(id, "{\"reservations\":{\"ci\":4},\"description\":\"not kept\"}")
        .then()
        .statusCode(409)
        .body("code", equalTo("MAXIMUM_BELOW_RESERVATION"));
    Target row = targets.get(id);
    assertEquals(2, row.reservedCi);
    assertEquals(Integer.valueOf(3), row.maxCi);
    assertNull(row.description);
    // Both in one patch: the resulting pair is what is judged.
    patch(id, "{\"reservations\":{\"ci\":4},\"maximums\":{\"ci\":4}}").then().statusCode(200);
    patch(id, "{\"maximums\":{\"ci\":-1}}").then().statusCode(400);
    patch(id, "{\"maximums\":{\"ci\":\"two\"}}").then().statusCode(400);
    patch(id, "{\"maximums\":[2]}").then().statusCode(400);
    // 0 is a ceiling, not a clear: a type reserved nothing may be held to none.
    patch(id, "{\"maximums\":{\"desk\":0}}").then().statusCode(200).body("maximums.desk", equalTo(0));
    // The agent's maximum is judged against the agent's reservation, as the desk's is.
    patch(id, "{\"reservations\":{\"agent\":2}}").then().statusCode(200);
    patch(id, "{\"maximums\":{\"agent\":1}}")
        .then()
        .statusCode(409)
        .body("code", equalTo("MAXIMUM_BELOW_RESERVATION"));
    patch(id, "{\"maximums\":{\"agent\":2}}").then().statusCode(200).body("maximums.agent", equalTo(2));
    assertEquals(Integer.valueOf(4), targets.get(id).maxCi);
  }

  /**
   * The workstation of 2026-11-23 (qits-2581): 31.2 GiB of MemTotal (29.2 GiB of capacity), an
   * 8 GiB builder and one CI lease granted there at 6g — room for three CI leases, not six.
   */
  private UUID workstation() {
    UUID id = UUID.randomUUID();
    TargetRows.target(id, "workstation", 6, "client-workstation", false);
    TargetRows.memory(id, (long) (31.2 * 1024 * 1024 * 1024), 8L * 1024 * 1024 * 1024);
    UUID lease = UUID.randomUUID();
    TargetRows.lease(lease, SlotType.CI, "qits-ci", "run-1", LeaseState.ENDED, id);
    TargetRows.memoryLimit(lease, "6g");
    return id;
  }

  @Test
  void aMaximumTheMemoryCanNeverReachIsRefusedNamingTheLimit() {
    UUID id = workstation();
    patch(id, "{\"maximums\":{\"ci\":6}}")
        .then()
        .statusCode(400)
        .body("code", equalTo("SLOTS_EXCEED_MEMORY"))
        .body(
            "message",
            equalTo(
                "target workstation holds at most 3 CI lease(s) of 6 GiB"
                    + " (29.2 GiB less the 8 GiB builder), not 6"));
    patch(id, "{\"maximums\":{\"ci\":3}}").then().statusCode(200).body("maximums.ci", equalTo(3));
  }

  @Test
  void reservationsTheMemoryCannotAllHonourAreRefusedAndNothingIsKept() {
    UUID id = workstation();
    // qits-2940: the memory holds three 6g CI leases, so the patch's total is 3 and six reserved
    // exceed it before the memory is asked.
    patch(id, "{\"reservations\":{\"ci\":6},\"description\":\"not kept\"}")
        .then()
        .statusCode(409)
        .body("code", equalTo("RESERVATIONS_EXCEED_TOTAL"))
        .body(
            "message",
            equalTo("The reservations sum to 6, above the 3 slot(s) of target workstation's total"));
    Target row = targets.get(id);
    assertEquals(0, row.reservedCi);
    assertNull(row.description);
    assertEquals(6, row.slotsTotal, "a refused patch keeps nothing, its recalculation included");
    patch(id, "{\"reservations\":{\"ci\":3}}").then().statusCode(200).body("reservations.ci", equalTo(3));
  }

  @Test
  void aMaximumWithinTheTotalTheMemoryCannotReachIsStillRefused() {
    UUID id = workstation();
    // A 4g workspace ran there too: with CI reserved the builder is off for it as well, so 21.2 GiB
    // holds five workspaces, and the total the patch results in is 5 (qits-2940).
    UUID workspace = UUID.randomUUID();
    TargetRows.lease(workspace, SlotType.WORKSPACE, "qits-workspaces", "w-1", LeaseState.ENDED, id);
    TargetRows.memoryLimit(workspace, "4g");
    patch(id, "{\"reservations\":{\"ci\":1,\"workspace\":2}}")
        .then()
        .statusCode(200)
        .body("slotsTotal", equalTo(5));
    patch(id, "{\"maximums\":{\"workspace\":6}}")
        .then()
        .statusCode(400)
        .body("code", equalTo("SLOTS_EXCEED_MEMORY"))
        .body(
            "message",
            equalTo(
                "target workstation holds at most 5 WORKSPACE lease(s) of 4 GiB"
                    + " (29.2 GiB less the 8 GiB builder), not 6"));
  }

  @Test
  void aTargetWithoutReportedMemoryAcceptsAnySlotNumbers() {
    UUID id = workstation();
    TargetRows.memory(id, null, null);
    patch(id, "{\"reservations\":{\"ci\":6},\"maximums\":{\"ci\":6}}")
        .then()
        .statusCode(200)
        .body("reservations.ci", equalTo(6))
        .body("maximums.ci", equalTo(6));
  }

  @Test
  void aDescriptionOnlyPatchOnAnOverSetTargetIsAccepted() {
    UUID id = workstation();
    // Set before the memory was reported, as the live workstation's ci 6 was.
    TargetRows.memory(id, null, null);
    patch(id, "{\"reservations\":{\"ci\":6}}").then().statusCode(200);
    TargetRows.memory(id, (long) (31.2 * 1024 * 1024 * 1024), 8L * 1024 * 1024 * 1024);
    patch(id, "{\"description\":\"the workstation\"}")
        .then()
        .statusCode(200)
        .body("description", equalTo("the workstation"))
        .body("reservations.ci", equalTo(6));
    // Any patch that carries slots is judged on the resulting state, not only the members changed:
    // its recalculation sizes the workstation at 3, below the six reserved (qits-2940).
    patch(id, "{\"maximums\":{\"workspace\":1}}")
        .then()
        .statusCode(409)
        .body("code", equalTo("RESERVATIONS_EXCEED_TOTAL"));
  }

  // --- the node mirror reset (qits-3021) --------------------------------------------------------

  private static Response reset(UUID id, String body) {
    return admin().contentType("application/json").body(body).post(API + "/" + id + "/node-mirror/reset");
  }

  @Test
  void theResetDoorRaisesTheGitGenerationWhetherTheOptionIsOnOrOff() {
    UUID id = workstation();
    admin()
        .get(API + "/" + id)
        .then()
        .statusCode(200)
        .body("mirrorResets.git.generation", equalTo(0))
        .body("mirrorResets.git.requestedAt", nullValue());
    reset(id, "{\"mirror\":\"git\"}")
        .then()
        .statusCode(202)
        .body("gitMirror", equalTo(false))
        .body("mirrorResets.git.generation", equalTo(1))
        .body("mirrorResets.git.requestedAt", notNullValue());
    reset(id, "{\"mirror\":\"git\"}").then().statusCode(202).body("mirrorResets.git.generation", equalTo(2));
    Target row = targets.get(id);
    assertEquals(2L, row.nodeMirrorGitResetGeneration);
    assertNotNull(row.nodeMirrorGitResetAt);
    assertFalse(row.gitMirror, "a reset never moves the option");

    reset(id, "{\"mirror\":\"image\"}").then().statusCode(400).body("code", equalTo("UNKNOWN_MIRROR"));
    reset(id, "{}").then().statusCode(400).body("code", equalTo("UNKNOWN_MIRROR"));
    assertEquals(2L, targets.get(id).nodeMirrorGitResetGeneration, "a refused reset raises nothing");
    reset(UUID.randomUUID(), "{\"mirror\":\"git\"}").then().statusCode(404);
    as("dyn-agent", "qits:agent")
        .contentType("application/json")
        .body("{\"mirror\":\"git\"}")
        .post(API + "/" + id + "/node-mirror/reset")
        .then()
        .statusCode(403);
    for (String role : new String[] {"qits:admin-agent", "qits:desk-admin", "qits:desk", "qits:system"}) {
      as("a-writer", role)
          .contentType("application/json")
          .body("{\"mirror\":\"git\"}")
          .post(API + "/" + id + "/node-mirror/reset")
          .then()
          .statusCode(202);
    }
  }

  @Test
  void theResetDoorRaisesTheArtifactsGenerationApartFromGits() {
    UUID id = workstation();
    admin()
        .get(API + "/" + id)
        .then()
        .statusCode(200)
        .body("mirrorResets.artifacts.generation", equalTo(0))
        .body("mirrorResets.artifacts.requestedAt", nullValue());
    reset(id, "{\"mirror\":\"artifacts\"}")
        .then()
        .statusCode(202)
        .body("artifactsMirror", equalTo(false))
        .body("mirrorResets.artifacts.generation", equalTo(1))
        .body("mirrorResets.artifacts.requestedAt", notNullValue())
        .body("mirrorResets.git.generation", equalTo(0));
    Target row = targets.get(id);
    assertEquals(1L, row.nodeMirrorArtifactsResetGeneration);
    assertNotNull(row.nodeMirrorArtifactsResetAt);
    assertEquals(0L, row.nodeMirrorGitResetGeneration, "the git mirror's is its own");
    assertFalse(row.artifactsMirror, "a reset never moves the option");
  }

  @Test
  void theResetDoorRaisesTheImagesGenerationApartFromTheOthers() {
    UUID id = workstation();
    admin()
        .get(API + "/" + id)
        .then()
        .statusCode(200)
        .body("imageMirror", equalTo(false))
        .body("mirrorResets.images.generation", equalTo(0))
        .body("mirrorResets.images.requestedAt", nullValue());
    reset(id, "{\"mirror\":\"images\"}")
        .then()
        .statusCode(202)
        .body("imageMirror", equalTo(false))
        .body("mirrorResets.images.generation", equalTo(1))
        .body("mirrorResets.images.requestedAt", notNullValue())
        .body("mirrorResets.git.generation", equalTo(0))
        .body("mirrorResets.artifacts.generation", equalTo(0));
    Target row = targets.get(id);
    assertEquals(1L, row.nodeMirrorImagesResetGeneration);
    assertNotNull(row.nodeMirrorImagesResetAt);
    assertFalse(row.imageMirror, "a reset never moves the option");
    // A git reset leaves the images generation alone.
    reset(id, "{\"mirror\":\"git\"}").then().statusCode(202).body("mirrorResets.git.generation", equalTo(1));
    row = targets.get(id);
    assertEquals(1L, row.nodeMirrorImagesResetGeneration, "the image cache's is its own");
    assertEquals(0L, row.nodeMirrorArtifactsResetGeneration);
  }

  @Test
  void anUnknownMirrorIsRefusedNamingEveryOneThereIs() {
    UUID id = workstation();
    reset(id, "{\"mirror\":\"image\"}")
        .then()
        .statusCode(400)
        .body("code", equalTo("UNKNOWN_MIRROR"))
        .body("message", containsString("git, artifacts, images"));
    Target row = targets.get(id);
    assertEquals(0L, row.nodeMirrorGitResetGeneration);
    assertEquals(0L, row.nodeMirrorArtifactsResetGeneration);
    assertEquals(0L, row.nodeMirrorImagesResetGeneration);
  }

  // --- the slots total: setting, memory, hello (qits-2940) -------------------------------------

  private static Response recalculate(UUID id) {
    return admin().post(API + "/" + id + "/slots/recalculate");
  }

  @Test
  void theRecalculateDoorSizesTheTotalByTheMemoryNotTheHello() {
    UUID id = workstation();
    // The row stands as the hello wrote it: 6, never recalculated.
    assertEquals(6, targets.get(id).slotsTotal);
    recalculate(id)
        .then()
        .statusCode(200)
        .body("slotsTotal", equalTo(3))
        .body("slots.setting", nullValue())
        .body("slots.byMemory", equalTo(3))
        .body("slots.reported", equalTo(6))
        .body("slots.source", equalTo("MEMORY"));
    Target row = targets.get(id);
    assertEquals(3, row.slotsTotal);
    assertEquals(Integer.valueOf(3), row.slotsByMemory);
    assertEquals(Integer.valueOf(6), row.slotsReported);
    admin()
        .get(API)
        .then()
        .statusCode(200)
        .body("find { it.name == 'workstation' }.slots.source", equalTo("MEMORY"));
    recalculate(UUID.randomUUID()).then().statusCode(404);
    admin().post(API + "/not-a-uuid/slots/recalculate").then().statusCode(404);
    as("dyn-agent", "qits:agent").post(API + "/" + id + "/slots/recalculate").then().statusCode(403);
    for (String role : new String[] {"qits:admin-agent", "qits:desk-admin", "qits:desk", "qits:system"}) {
      as("a-writer", role).post(API + "/" + id + "/slots/recalculate").then().statusCode(200);
    }
  }

  @Test
  void aTargetWithoutMemoryOrPriceKeepsWhatItsRunnerReported() {
    // No lease was ever granted anywhere: no type has a price, whatever the memory.
    UUID unpriced = UUID.randomUUID();
    TargetRows.target(unpriced, "lab", 4, "client-lab", false);
    TargetRows.memory(unpriced, 16 * GIB, null);
    recalculate(unpriced)
        .then()
        .statusCode(200)
        .body("slotsTotal", equalTo(4))
        .body("slots.byMemory", nullValue())
        .body("slots.reported", equalTo(4))
        .body("slots.source", equalTo("REPORTED"));
    // Priced, but no memory reported.
    UUID id = workstation();
    TargetRows.memory(id, null, null);
    recalculate(id)
        .then()
        .statusCode(200)
        .body("slotsTotal", equalTo(6))
        .body("slots.byMemory", nullValue())
        .body("slots.source", equalTo("REPORTED"));
    // The other one is priced now too, by the estate's newest CI charge: (16 − 2) / 6 = 2.
    recalculate(unpriced)
        .then()
        .statusCode(200)
        .body("slotsTotal", equalTo(2))
        .body("slots.source", equalTo("MEMORY"));
  }

  @Test
  void aSlotsSettingCapsTheTotalAndAnExplicitNullClearsIt() {
    UUID id = workstation();
    patch(id, "{\"slots\":2}")
        .then()
        .statusCode(200)
        .body("slotsTotal", equalTo(2))
        .body("slots.setting", equalTo(2))
        .body("slots.byMemory", equalTo(3))
        .body("slots.source", equalTo("SETTING"));
    assertEquals(Integer.valueOf(2), targets.get(id).slotsSetting);
    // A patch that does not name it keeps it.
    patch(id, "{\"description\":\"the workstation\"}")
        .then()
        .statusCode(200)
        .body("slots.setting", equalTo(2))
        .body("slotsTotal", equalTo(2));
    // A setting above the memory's figure is kept, and the memory is the total.
    patch(id, "{\"slots\":5}")
        .then()
        .statusCode(200)
        .body("slotsTotal", equalTo(3))
        .body("slots.setting", equalTo(5))
        .body("slots.source", equalTo("MEMORY"));
    patch(id, "{\"slots\":null}")
        .then()
        .statusCode(200)
        .body("slotsTotal", equalTo(3))
        .body("slots.setting", nullValue())
        .body("slots.source", equalTo("MEMORY"));
    assertNull(targets.get(id).slotsSetting);
  }

  @Test
  void aSettingBelowTheReservationsOrMalformedIsRefusedAndNothingIsKept() {
    UUID id = workstation();
    patch(id, "{\"reservations\":{\"ci\":2}}").then().statusCode(200).body("slotsTotal", equalTo(3));
    patch(id, "{\"slots\":1,\"description\":\"not kept\"}")
        .then()
        .statusCode(409)
        .body("code", equalTo("RESERVATIONS_EXCEED_TOTAL"));
    for (String bad : new String[] {"-1", "1025", "\"two\"", "2.5", "true", "{}"}) {
      patch(id, "{\"slots\":" + bad + ",\"description\":\"not kept\"}")
          .then()
          .statusCode(400)
          .body("message", startsWith("A slots setting is"));
    }
    Target row = targets.get(id);
    assertNull(row.slotsSetting);
    assertNull(row.description);
    patch(id, "{\"slots\":0,\"reservations\":{\"ci\":0}}")
        .then()
        .statusCode(200)
        .body("slotsTotal", equalTo(0))
        .body("slots.source", equalTo("SETTING"));
  }

  @Test
  void aNodeMemoryReservePatchRecalculatesTheTotal() {
    UUID id = localhost();
    // 16 − 2 = 14 GiB holds three 4g desks or agents.
    recalculate(id).then().statusCode(200).body("slotsTotal", equalTo(3));
    // 16 − 10 = 6 GiB holds one; a reserve is never refused for the slots it leaves.
    patch(id, "{\"nodeMemoryReserve\":\"10g\"}")
        .then()
        .statusCode(200)
        .body("slotsTotal", equalTo(1))
        .body("slots.byMemory", equalTo(1))
        .body("slots.source", equalTo("MEMORY"));
    patch(id, "{\"nodeMemoryReserve\":null}").then().statusCode(200).body("slotsTotal", equalTo(3));
  }

  @Test
  void aMemoryReportMovesTheTotalAndAHelloNoLongerDoes() {
    UUID id = workstation();
    TargetRows.memory(id, null, null);
    long builder = 8 * GIB;
    targets.recordMemory(id, null, null, null, (long) (31.2 * GIB), builder);
    assertEquals(3, targets.get(id).slotsTotal);
    // The node shrank: 25 − 2 − 8 = 15 GiB, two 6g CI leases. Never refused, even below the
    // reservations; the slots health check reports that.
    io.quarkus.narayana.jta.QuarkusTransaction.requiringNew()
        .run(() -> Target.<Target>findById(id).reservedCi = 3);
    targets.recordMemory(id, null, null, null, 25 * GIB, builder);
    Target shrunk = targets.get(id);
    assertEquals(2, shrunk.slotsTotal);
    assertEquals(Target.SlotsSource.MEMORY, shrunk.slotsSource());
    // It grew: 64 − 2 − 8 = 54 GiB, nine.
    targets.recordMemory(id, null, null, null, 64 * GIB, builder);
    assertEquals(9, targets.get(id).slotsTotal);
    // A hello says 8: it is the reported figure, and the memory's still decides.
    targets.recordHello(id, 8, "2026.1130.1", null, null);
    Target greeted = targets.get(id);
    assertEquals(9, greeted.slotsTotal);
    assertEquals(Integer.valueOf(8), greeted.slotsReported);
    // A report without memory figures leaves the hello's.
    targets.recordMemory(id, null, null, null, null, null);
    assertEquals(8, targets.get(id).slotsTotal);
    assertEquals(Target.SlotsSource.REPORTED, targets.get(id).slotsSource());
  }

  // --- a target's own node memory reserve (qits-2844) ------------------------------------------

  private static final long GIB = 1024L * 1024 * 1024;

  /** The platform host: 16 GiB of MemTotal, a desk and an agent granted there at 4g. */
  private UUID localhost() {
    UUID id = UUID.randomUUID();
    TargetRows.target(id, "localhost", 4, "client-localhost", false);
    TargetRows.memory(id, 16 * GIB, null);
    UUID desk = UUID.randomUUID();
    TargetRows.lease(desk, SlotType.DESK, "qits-projects", "desk-1", LeaseState.ENDED, id);
    TargetRows.memoryLimit(desk, "4g");
    UUID agent = UUID.randomUUID();
    TargetRows.lease(agent, SlotType.AGENT, "qits-projects", "agent-1", LeaseState.ENDED, id);
    TargetRows.memoryLimit(agent, "4g");
    return id;
  }

  @Test
  void aNodeMemoryReserveIsSetReadBackAsTheEffectiveBytesAndClearedByAnExplicitNull() {
    UUID id = localhost();
    // Unset: the view carries the global 2g.
    admin()
        .get(API + "/" + id)
        .then()
        .statusCode(200)
        .body("memory.nodeMemoryReserveBytes", equalTo(2L * GIB));
    patch(id, "{\"nodeMemoryReserve\":\"10G\"}")
        .then()
        .statusCode(200)
        .body("memory.nodeMemoryReserveBytes", equalTo(10L * GIB));
    assertEquals(Long.valueOf(10 * GIB), targets.get(id).nodeMemoryReserveBytes);
    admin()
        .get(API)
        .then()
        .statusCode(200)
        .body("find { it.name == 'localhost' }.memory.nodeMemoryReserveBytes", equalTo(10L * GIB));
    // A patch that does not name it keeps it; plain bytes and a whole number are sizes too.
    patch(id, "{\"description\":\"the platform host\"}")
        .then()
        .statusCode(200)
        .body("memory.nodeMemoryReserveBytes", equalTo(10L * GIB));
    patch(id, "{\"nodeMemoryReserve\":\"1073741824\"}")
        .then()
        .statusCode(200)
        .body("memory.nodeMemoryReserveBytes", equalTo((int) GIB));
    patch(id, "{\"nodeMemoryReserve\":3221225472}")
        .then()
        .statusCode(200)
        .body("memory.nodeMemoryReserveBytes", equalTo(3L * GIB));
    // An explicit null is the global again.
    patch(id, "{\"nodeMemoryReserve\":null}")
        .then()
        .statusCode(200)
        .body("memory.nodeMemoryReserveBytes", equalTo(2L * GIB));
    assertNull(targets.get(id).nodeMemoryReserveBytes);
  }

  @Test
  void theViewSaysWhereTheNodeMemoryReserveComesFrom() {
    // qits-2939: TARGET while the target holds its own reserve, GLOBAL otherwise.
    UUID id = localhost();
    admin()
        .get(API + "/" + id)
        .then()
        .statusCode(200)
        .body("memory.nodeMemoryReserveSource", equalTo("GLOBAL"));
    patch(id, "{\"nodeMemoryReserve\":\"9g\"}")
        .then()
        .statusCode(200)
        .body("memory.nodeMemoryReserveBytes", equalTo(9L * GIB))
        .body("memory.nodeMemoryReserveSource", equalTo("TARGET"));
    admin()
        .get(API)
        .then()
        .statusCode(200)
        .body("find { it.name == 'localhost' }.memory.nodeMemoryReserveSource", equalTo("TARGET"));
    patch(id, "{\"nodeMemoryReserve\":null}")
        .then()
        .statusCode(200)
        .body("memory.nodeMemoryReserveBytes", equalTo(2L * GIB))
        .body("memory.nodeMemoryReserveSource", equalTo("GLOBAL"));
  }

  @Test
  void aMalformedNodeMemoryReserveIsRefusedAndNothingIsKept() {
    UUID id = localhost();
    for (String bad : new String[] {"\"ten gigs\"", "\"-1g\"", "\"\"", "-5", "1.5", "true", "{}"}) {
      patch(id, "{\"nodeMemoryReserve\":" + bad + ",\"description\":\"not kept\"}")
          .then()
          .statusCode(400)
          .body("message", startsWith("A node memory reserve is a docker size"));
    }
    Target row = targets.get(id);
    assertNull(row.nodeMemoryReserveBytes);
    assertNull(row.description);
  }

  @Test
  void theSlotSettingsAreJudgedAgainstTheTargetsOwnReserve() {
    UUID id = localhost();
    // 16 − 2 = 14 GiB holds three 4g agents.
    patch(id, "{\"maximums\":{\"agent\":2}}").then().statusCode(200);
    // 16 − 10 = 6 GiB holds one; the reserve itself is never refused for the slots it leaves.
    patch(id, "{\"nodeMemoryReserve\":\"10g\"}").then().statusCode(200);
    patch(id, "{\"maximums\":{\"agent\":2}}")
        .then()
        .statusCode(400)
        .body("code", equalTo("SLOTS_EXCEED_MEMORY"))
        .body(
            "message",
            equalTo("target localhost holds at most 1 AGENT lease(s) of 4 GiB (6 GiB), not 2"));
    patch(id, "{\"maximums\":{\"agent\":1}}").then().statusCode(200);
    // In one patch the resulting reserve is what the slots are judged against.
    patch(id, "{\"nodeMemoryReserve\":null,\"maximums\":{\"agent\":2}}")
        .then()
        .statusCode(200)
        .body("maximums.agent", equalTo(2))
        .body("memory.nodeMemoryReserveBytes", equalTo(2L * GIB));
  }

  @Test
  void onlyTheDoorsWritersSetAReserve() {
    UUID id = localhost();
    as("dyn-agent", "qits:agent")
        .contentType("application/json")
        .body("{\"nodeMemoryReserve\":\"10g\"}")
        .patch(API + "/" + id)
        .then()
        .statusCode(403);
    for (String role : new String[] {"qits:admin-agent", "qits:desk-admin", "qits:system"}) {
      as("a-writer", role)
          .contentType("application/json")
          .body("{\"nodeMemoryReserve\":\"8g\"}")
          .patch(API + "/" + id)
          .then()
          .statusCode(200)
          .body("memory.nodeMemoryReserveBytes", equalTo(8L * GIB));
    }
    assertEquals(Long.valueOf(8 * GIB), targets.get(id).nodeMemoryReserveBytes);
  }

  @Test
  void theCapacityDoorAnswersHeldQueuedAndGrantablePerTargetByTheAllocatorsRule() {
    UUID lab = UUID.randomUUID();
    TargetRows.target(lab, "lab", 4, "client-lab", false);
    TargetRows.lease(
        UUID.randomUUID(), SlotType.WORKSPACE, "qits-workspaces", "41", LeaseState.RUNNING, lab);
    TargetRows.lease(
        UUID.randomUUID(), SlotType.WORKSPACE, "qits-workspaces", "42", LeaseState.QUEUED, null);
    TargetRows.lease(UUID.randomUUID(), SlotType.CI, "qits-ci", "run-1", LeaseState.QUEUED, null);
    // No runner is connected in the suite, so the allocator grants the lab nothing and says why.
    as("qits-projects", "qits:system")
        .queryParam("slotType", "workspace")
        .get(API + "/capacity")
        .then()
        .statusCode(200)
        .body("slotType", equalTo("WORKSPACE"))
        .body("held", equalTo(1))
        .body("queued", equalTo(1))
        .body("grantable", equalTo(0))
        .body("targets[0].id", equalTo(lab.toString()))
        .body("targets[0].name", equalTo("lab"))
        .body("targets[0].held", equalTo(1))
        .body("targets[0].grantable", equalTo(0))
        .body("targets[0].detail", equalTo("target lab is not connected"));
    as("dyn-agent", "qits:agent")
        .queryParam("slotType", "CI")
        .get(API + "/capacity")
        .then()
        .statusCode(200)
        .body("slotType", equalTo("CI"))
        .body("held", equalTo(0))
        .body("queued", equalTo(1));
  }

  @Test
  void theCapacityDoorAdmitsTheDeskAndRefusesAnUnknownSlotTypeAndACallerWithNoReadRole() {
    admin().queryParam("slotType", "gpu").get(API + "/capacity").then().statusCode(400);
    admin().get(API + "/capacity").then().statusCode(400);
    as("a-desk", "qits:desk")
        .queryParam("slotType", "workspace")
        .get(API + "/capacity")
        .then()
        .statusCode(200)
        .body("slotType", equalTo("WORKSPACE"));
    as("a-runner", "qits:target-runner-registration")
        .queryParam("slotType", "workspace")
        .get(API + "/capacity")
        .then()
        .statusCode(403);
  }

  @Test
  void beforeTheFirstHelloAnySumGoes() {
    UUID id = UUID.randomUUID();
    TargetRows.target(id, "fresh", 0, null, true);
    admin()
        .contentType("application/json")
        .body("{\"reservations\":{\"ci\":9}}")
        .patch(API + "/" + id)
        .then()
        .statusCode(200)
        .body("reservations.ci", equalTo(9));
  }

  @Test
  void aGitMirrorIsCommissionedOnGivenBackOffAndItsSecretIsNeverAnswered() {
    UUID id = UUID.randomUUID();
    TargetRows.target(id, "lab", 4, "client-lab", false);
    admin().get(API + "/" + id).then().statusCode(200).body("gitMirror", equalTo(false));
    String on = patch(id, "{\"gitMirror\":true}").then().statusCode(200).extract().asString();
    Target row = TargetRows.reloadTarget(id);
    assertTrue(row.gitMirror);
    assertTrue(row.nodeMirrorClientId.startsWith("target-runner-client-"), row.nodeMirrorClientId);
    assertTrue(row.nodeMirrorClientSecret.startsWith("target-runner-s3cr3t-"));
    assertTrue(on.contains("\"gitMirror\":true"), on);
    for (String answer :
        java.util.List.of(
            on,
            admin().get(API + "/" + id).then().statusCode(200).extract().asString(),
            admin().get(API).then().statusCode(200).extract().asString())) {
      assertFalse(answer.contains(row.nodeMirrorClientSecret), answer);
      assertFalse(answer.contains(row.nodeMirrorClientId), answer);
    }
    assertEquals(
        1,
        IdpStub.requests().stream().filter("POST /idp/api/clients"::equals).count(),
        IdpStub.requests().toString());
    assertEquals(
        java.util.List.of(
            new TargetRunnerCommissioner.LiveClient(
                row.nodeMirrorClientId, TargetRunnerCommissioner.NODE_MIRROR_KIND, id.toString())),
        commissioner.liveClients(TargetRunnerCommissioner.NODE_MIRROR_KIND).orElseThrow());
    // On again, and a patch that does not name it, keep the one client.
    patch(id, "{\"gitMirror\":true}").then().statusCode(200).body("gitMirror", equalTo(true));
    patch(id, "{\"description\":\"the lab\"}").then().statusCode(200).body("gitMirror", equalTo(true));
    assertEquals(
        1, IdpStub.requests().stream().filter("POST /idp/api/clients"::equals).count());
    assertEquals(row.nodeMirrorClientId, TargetRows.reloadTarget(id).nodeMirrorClientId);
    patch(id, "{\"gitMirror\":false}").then().statusCode(200).body("gitMirror", equalTo(false));
    Target off = TargetRows.reloadTarget(id);
    assertFalse(off.gitMirror);
    assertNull(off.nodeMirrorClientId);
    assertNull(off.nodeMirrorClientSecret);
    assertTrue(
        IdpStub.requests().contains("DELETE /idp/api/clients/" + row.nodeMirrorClientId),
        IdpStub.requests().toString());
  }

  @Test
  void theArtifactsMirrorSharesOneClientWithGitAndGivesItBackOnlyWhenBothAreOff() {
    UUID id = UUID.randomUUID();
    TargetRows.target(id, "lab", 4, "client-lab", false);
    admin().get(API + "/" + id).then().statusCode(200).body("artifactsMirror", equalTo(false));
    String on =
        patch(id, "{\"artifactsMirror\":true}")
            .then()
            .statusCode(200)
            .body("artifactsMirror", equalTo(true))
            .body("gitMirror", equalTo(false))
            .extract()
            .asString();
    Target row = TargetRows.reloadTarget(id);
    assertTrue(row.artifactsMirror);
    assertFalse(row.gitMirror);
    assertTrue(row.nodeMirrorClientId.startsWith("target-runner-client-"), row.nodeMirrorClientId);
    assertFalse(on.contains(row.nodeMirrorClientSecret), on);
    String client = row.nodeMirrorClientId;
    // The second option on keeps the one client.
    patch(id, "{\"gitMirror\":true}")
        .then()
        .statusCode(200)
        .body("gitMirror", equalTo(true))
        .body("artifactsMirror", equalTo(true));
    patch(id, "{\"description\":\"the lab\"}").then().statusCode(200).body("artifactsMirror", equalTo(true));
    assertEquals(
        1, IdpStub.requests().stream().filter("POST /idp/api/clients"::equals).count());
    assertEquals(client, TargetRows.reloadTarget(id).nodeMirrorClientId);
    // Artifacts off while git is on keeps it.
    patch(id, "{\"artifactsMirror\":false}")
        .then()
        .statusCode(200)
        .body("artifactsMirror", equalTo(false))
        .body("gitMirror", equalTo(true));
    assertEquals(client, TargetRows.reloadTarget(id).nodeMirrorClientId);
    assertFalse(IdpStub.requests().contains("DELETE /idp/api/clients/" + client));
    // Artifacts on again, git off: still the one client.
    patch(id, "{\"artifactsMirror\":true,\"gitMirror\":false}")
        .then()
        .statusCode(200)
        .body("artifactsMirror", equalTo(true))
        .body("gitMirror", equalTo(false));
    assertEquals(client, TargetRows.reloadTarget(id).nodeMirrorClientId);
    assertFalse(IdpStub.requests().contains("DELETE /idp/api/clients/" + client));
    assertEquals(
        1, IdpStub.requests().stream().filter("POST /idp/api/clients"::equals).count());
    // The last one off gives it back.
    patch(id, "{\"artifactsMirror\":false}").then().statusCode(200).body("artifactsMirror", equalTo(false));
    Target off = TargetRows.reloadTarget(id);
    assertFalse(off.artifactsMirror || off.gitMirror);
    assertNull(off.nodeMirrorClientId);
    assertNull(off.nodeMirrorClientSecret);
    assertTrue(
        IdpStub.requests().contains("DELETE /idp/api/clients/" + client),
        IdpStub.requests().toString());
  }

  @Test
  void theImageMirrorAloneCommissionsTheClientAndGivesItBackWithTheOthersOff() {
    UUID id = UUID.randomUUID();
    TargetRows.target(id, "lab", 4, "client-lab", false);
    admin().get(API + "/" + id).then().statusCode(200).body("imageMirror", equalTo(false));
    String on =
        patch(id, "{\"imageMirror\":true}")
            .then()
            .statusCode(200)
            .body("imageMirror", equalTo(true))
            .body("gitMirror", equalTo(false))
            .body("artifactsMirror", equalTo(false))
            .extract()
            .asString();
    Target row = TargetRows.reloadTarget(id);
    assertTrue(row.imageMirror);
    assertTrue(row.nodeMirrorClientId.startsWith("target-runner-client-"), row.nodeMirrorClientId);
    assertFalse(on.contains(row.nodeMirrorClientSecret), on);
    String client = row.nodeMirrorClientId;
    // Artifacts on beside it keeps the one client; images off while artifacts is on keeps it too.
    patch(id, "{\"artifactsMirror\":true}")
        .then()
        .statusCode(200)
        .body("artifactsMirror", equalTo(true))
        .body("imageMirror", equalTo(true));
    patch(id, "{\"imageMirror\":false}")
        .then()
        .statusCode(200)
        .body("imageMirror", equalTo(false))
        .body("artifactsMirror", equalTo(true));
    assertEquals(client, TargetRows.reloadTarget(id).nodeMirrorClientId);
    assertFalse(IdpStub.requests().contains("DELETE /idp/api/clients/" + client));
    assertEquals(
        1, IdpStub.requests().stream().filter("POST /idp/api/clients"::equals).count());
    // Images on again, then images and artifacts off together: the client goes back.
    patch(id, "{\"imageMirror\":true}").then().statusCode(200).body("imageMirror", equalTo(true));
    patch(id, "{\"imageMirror\":false,\"artifactsMirror\":false}")
        .then()
        .statusCode(200)
        .body("imageMirror", equalTo(false))
        .body("artifactsMirror", equalTo(false));
    Target off = TargetRows.reloadTarget(id);
    assertFalse(off.imageMirror || off.artifactsMirror || off.gitMirror);
    assertNull(off.nodeMirrorClientId);
    assertNull(off.nodeMirrorClientSecret);
    assertTrue(
        IdpStub.requests().contains("DELETE /idp/api/clients/" + client),
        IdpStub.requests().toString());
  }

  @Test
  void aDeletedTargetGivesTheArtifactsMirrorsClientBack() {
    UUID id = UUID.randomUUID();
    TargetRows.target(id, "lab", 4, "client-lab", false);
    patch(id, "{\"artifactsMirror\":true}").then().statusCode(200);
    String mirror = TargetRows.reloadTarget(id).nodeMirrorClientId;
    admin().delete(API + "/" + id).then().statusCode(204);
    assertTrue(
        IdpStub.requests().contains("DELETE /idp/api/clients/" + mirror),
        IdpStub.requests().toString());
  }

  @Test
  void aRefusedGitMirrorPatchGivesItsFreshClientBackAndKeepsNothing() {
    UUID id = UUID.randomUUID();
    TargetRows.target(id, "lab", 4, "client-lab", false);
    patch(id, "{\"gitMirror\":true,\"description\":\"" + "x".repeat(1025) + "\"}")
        .then()
        .statusCode(400);
    assertFalse(TargetRows.reloadTarget(id).gitMirror);
    assertNull(TargetRows.reloadTarget(id).nodeMirrorClientId);
    assertTrue(
        IdpStub.requests().contains("DELETE /idp/api/clients/target-runner-client-1"),
        IdpStub.requests().toString());
    patch(UUID.randomUUID(), "{\"gitMirror\":true}").then().statusCode(404);
    assertEquals(
        1,
        IdpStub.requests().stream().filter("POST /idp/api/clients"::equals).count(),
        "an unknown target commissions nothing");
  }

  @Test
  void aDeletedTargetGivesItsNodeMirrorClientBack() {
    UUID id = UUID.randomUUID();
    TargetRows.target(id, "lab", 4, "client-lab", false);
    patch(id, "{\"gitMirror\":true}").then().statusCode(200);
    String mirror = TargetRows.reloadTarget(id).nodeMirrorClientId;
    admin().delete(API + "/" + id).then().statusCode(204);
    assertTrue(
        IdpStub.requests().contains("DELETE /idp/api/clients/" + mirror),
        IdpStub.requests().toString());
    assertTrue(IdpStub.requests().contains("DELETE /idp/api/clients/client-lab"));
  }

  @Test
  void aTargetHoldingALiveLeaseCannotBeDeleted() {
    UUID id = UUID.randomUUID();
    TargetRows.target(id, "busy", 4, "client-busy", false);
    UUID lease = UUID.randomUUID();
    TargetRows.lease(lease, SlotType.CI, "qits-ci", "run-1", LeaseState.RUNNING, id);
    admin().delete(API + "/" + id).then().statusCode(409).body("code", equalTo("TARGET_BUSY"));
    TargetRows.clear();
    TargetRows.target(id, "busy", 4, "client-busy", false);
    TargetRows.lease(lease, SlotType.CI, "qits-ci", "run-1", LeaseState.ENDED, id);
    admin().delete(API + "/" + id).then().statusCode(204);
    assertNull(TargetRows.reloadTarget(id));
    assertNull(TargetRows.reload(lease).targetId, "an ended lease outlives its target, unplaced");
    assertTrue(IdpStub.requests().contains("DELETE /idp/api/clients/client-busy"));
  }

  @Test
  void aSuccessfulDeletePublishesExactlyOneTargetDeleted() throws Exception {
    UUID id = UUID.randomUUID();
    TargetRows.target(id, "gone-soon", 4, "client-gone-soon", false);
    admin().delete(API + "/" + id).then().statusCode(204);
    java.util.List<eu.wohlben.qits.system.targets.events.TargetDeleted> events =
        bus.await(
            eu.wohlben.qits.system.targets.events.TargetDeleted.class,
            e -> e.targetId().equals(id.toString()),
            1,
            java.time.Duration.ofMillis(500));
    assertEquals(1, events.size(), events.toString());
    assertEquals("gone-soon", events.get(0).targetName());
    assertEquals("TargetDeleted", events.get(0).name());
  }

  @Test
  void aDeleteOfAnUnknownTargetPublishesNoTargetDeleted() throws Exception {
    UUID id = UUID.randomUUID();
    admin().delete(API + "/" + id).then().statusCode(404);
    java.util.List<eu.wohlben.qits.system.targets.events.TargetDeleted> events =
        bus.await(
            eu.wohlben.qits.system.targets.events.TargetDeleted.class,
            e -> e.targetId().equals(id.toString()),
            0,
            java.time.Duration.ofMillis(500));
    assertEquals(0, events.size(), events.toString());
  }

  @Test
  void aDisconnectedTargetCannotBeAskedAnything() {
    UUID id = UUID.randomUUID();
    TargetRows.target(id, "away", 4, "client-away", false);
    admin().post(API + "/" + id + "/healthcheck").then().statusCode(409).body("code", equalTo("TARGET_UNAVAILABLE"));
    admin().post(API + "/" + id + "/login-check").then().statusCode(409).body("code", equalTo("TARGET_UNAVAILABLE"));
    admin().get(API + "/" + id + "/health").then().statusCode(204);
    admin().get(API + "/" + UUID.randomUUID()).then().statusCode(404);
    admin().get(API + "/not-a-uuid").then().statusCode(404);
  }

  /**
   * The sign-in doors (qits-1593) admit {@code qits:admin}, {@code qits:admin-agent} and, since
   * epic qits-1621, {@code qits:desk-admin}: a sign-in writes the harness credentials every
   * WORKSPACE and DESK lease on the target runs with. The plain delivery desk ({@code qits:desk})
   * stays refused.
   */
  @Test
  void onlyAnAdministratorSignsATargetIn() {
    UUID id = UUID.randomUUID();
    TargetRows.target(id, "away", 4, "client-away", false);
    String signIns = API + "/" + id + "/sign-ins";
    String one = signIns + "/" + UUID.randomUUID();
    for (RequestSpecification refused :
        java.util.List.of(
            as("dyn-agent", "qits:agent"),
            as("a-service", "qits:system"),
            as("desk-of-a-project", "qits:agent,qits:desk"))) {
      refused
          .contentType("application/json")
          .body("{\"harness\":\"claude\"}")
          .post(signIns)
          .then()
          .statusCode(403);
    }
    for (RequestSpecification refused :
        java.util.List.of(as("dyn-agent", "qits:agent"), as("a-service", "qits:system"))) {
      refused.get(one).then().statusCode(403);
      refused.contentType("application/json").body("{\"code\":\"c\"}").post(one + "/code").then().statusCode(403);
      refused.delete(one).then().statusCode(403);
    }
    as("the-coordinator", "qits:admin-agent")
        .contentType("application/json")
        .body("{\"harness\":\"claude\"}")
        .post(signIns)
        .then()
        .statusCode(409)
        .body("code", equalTo("TARGET_UNAVAILABLE"));
  }

  /**
   * The delivery desk's administrator ({@code qits:desk-admin}, epic qits-1621) starts a sign-in
   * like the coordinator does above: a target carries no project to bind the desk to, and a
   * sign-in writes no git ref and touches no credential of the desk's own.
   */
  @Test
  void aDeskAdministratorSignsATargetInLikeTheCoordinator() {
    UUID id = UUID.randomUUID();
    TargetRows.target(id, "away", 4, "client-away", false);
    String signIns = API + "/" + id + "/sign-ins";
    as("delivery-desk-admin", "qits:desk-admin")
        .contentType("application/json")
        .body("{\"harness\":\"claude\"}")
        .post(signIns)
        .then()
        .statusCode(409)
        .body("code", equalTo("TARGET_UNAVAILABLE"));
  }

  @Test
  void aSignInNeedsAKnownHarnessAConnectedTargetAndAnIdItKnows() {
    UUID id = UUID.randomUUID();
    TargetRows.target(id, "away", 4, "client-away", false);
    String signIns = API + "/" + id + "/sign-ins";
    admin().contentType("application/json").body("{\"harness\":\"codex\"}").post(signIns).then().statusCode(400);
    admin().contentType("application/json").body("{}").post(signIns).then().statusCode(400);
    admin()
        .contentType("application/json")
        .body("{\"harness\":\"kimi\"}")
        .post(signIns)
        .then()
        .statusCode(409)
        .body("code", equalTo("TARGET_UNAVAILABLE"));
    String unknown = signIns + "/" + UUID.randomUUID();
    admin().get(unknown).then().statusCode(404).body("code", equalTo("SIGN_IN_NOT_FOUND"));
    admin().get(signIns + "/not-a-uuid").then().statusCode(404).body("code", equalTo("SIGN_IN_NOT_FOUND"));
    admin()
        .contentType("application/json")
        .body("{\"code\":\"c\"}")
        .post(unknown + "/code")
        .then()
        .statusCode(404)
        .body("code", equalTo("SIGN_IN_NOT_FOUND"));
    admin().delete(unknown).then().statusCode(404).body("code", equalTo("SIGN_IN_NOT_FOUND"));
    admin()
        .contentType("application/json")
        .body("{\"harness\":\"claude\"}")
        .post(API + "/" + UUID.randomUUID() + "/sign-ins")
        .then()
        .statusCode(404);
  }

  @Test
  void aGreenlightLiftsTheQuarantineForAnOperatorOrAService() {
    UUID id = UUID.randomUUID();
    TargetRows.target(id, "q", 4, "client-q", true);
    as("an-agent", "qits:agent").post(API + "/" + id + "/greenlight").then().statusCode(403);
    admin().post(API + "/" + id + "/greenlight").then().statusCode(200).body("quarantined", is(false));
  }

  /**
   * {@code qits:system} opens every service door (owner ruling, epic qits-543): the bootstrap
   * greenlights the target it commissioned with its own machine bearer, never a forwarded
   * administrator identity (qits-1333).
   */
  @Test
  void aServiceGreenlightsAQuarantinedTarget() {
    UUID id = UUID.randomUUID();
    TargetRows.target(id, "q", 4, "client-q", true);
    as("qits-bootstrap", "qits:system")
        .post(API + "/" + id + "/greenlight")
        .then()
        .statusCode(200)
        .body("quarantined", is(false));
  }

  /**
   * A project's delivery desk ({@code qits:desk}, qits-1596) is admitted beside {@code
   * qits:admin-agent} on every target door: a target carries no project to bind the desk to, and
   * none of these write a git ref or touch the desk's own credentials. The representative doors
   * that admit {@code qits:admin-agent} without already admitting {@code qits:agent} — create,
   * patch, delete, the registration-token rotation, greenlight and the login check.
   */
  @Test
  void aDeliveryDeskActsLikeTheCoordinatorOnEveryTargetDoor() {
    RequestSpecification desk = as("desk-of-a-project", "qits:agent,qits:desk");

    String id =
        desk.contentType("application/json")
            .body("{\"name\":\"lab\"}")
            .post(API)
            .then()
            .statusCode(201)
            .extract()
            .path("target.id");

    desk.contentType("application/json")
        .body("{\"description\":\"the lab box\"}")
        .patch(API + "/" + id)
        .then()
        .statusCode(200)
        .body("description", equalTo("the lab box"));

    desk.post(API + "/" + id + "/registration-token")
        .then()
        .statusCode(200)
        .body("registrationToken", equalTo("qits_tok_suite-2"));

    UUID quarantined = UUID.randomUUID();
    TargetRows.target(quarantined, "q", 4, "client-q", true);
    desk.post(API + "/" + quarantined + "/greenlight")
        .then()
        .statusCode(200)
        .body("quarantined", is(false));

    UUID away = UUID.randomUUID();
    TargetRows.target(away, "away", 4, "client-away", false);
    desk.post(API + "/" + away + "/login-check").then().statusCode(409).body("code", equalTo("TARGET_UNAVAILABLE"));

    desk.delete(API + "/" + id).then().statusCode(204);
  }

  @Test
  void aRotationWithNoBodyAndNoContentTypeIsAnswered() throws Exception {
    String id = create("lab", "{\"ci\":2}").path("target.id");
    java.net.http.HttpResponse<String> answer =
        java.net.http.HttpClient.newHttpClient()
            .send(
                java.net.http.HttpRequest.newBuilder(
                        base.resolve(API.substring(1) + "/" + id + "/registration-token"))
                    .header("Authorization", ContractBearers.bearer("an-operator", "qits:admin"))
                    .POST(java.net.http.HttpRequest.BodyPublishers.noBody())
                    .build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
    assertEquals(200, answer.statusCode(), answer.body());
    assertFalse(answer.request().headers().firstValue("Content-Type").isPresent());
    assertTrue(answer.body().contains("QITS_SYSTEM_RUNNER_SLOTS='2'"), answer.body());
  }

  @Test
  void aRotationAnswersANewLineAndGivesTheOldTokenBack() {
    String id = create("lab", "null").path("target.id");
    admin()
        .post(API + "/" + id + "/registration-token")
        .then()
        .statusCode(200)
        .body("registrationToken", equalTo("qits_tok_suite-2"))
        .body("installLine", containsString("qits_tok_suite-2"));
    assertTrue(IdpStub.requests().contains("DELETE /idp/api/tokens/tok-1"));
  }

  @Test
  void theInstallScriptNamesThePinnedRunnerAndPassesTheVolumesThrough() {
    String script =
        as("runner", "qits:target-runner-registration")
            .get(API + "/install.sh")
            .then()
            .statusCode(200)
            .extract()
            .asString();
    assertTrue(
        script.contains("registry.qits.wohlben.eu/qits/qits-system-runner:" + SystemRunnerBinary.VERSION),
        script);
    for (String variable : new String[] {"CREDENTIAL_VOLUME", "M2_VOLUME", "PNPM_VOLUME"}) {
      assertTrue(script.contains("QITS_SYSTEM_RUNNER_" + variable), variable);
    }
    assertFalse(script.contains("qits_tok_"), "the generic script carries no token");
  }

  @Test
  void aRunnerRegistersOnceWithItsOwnToken() {
    UUID id = UUID.fromString(create("lab", "null").path("target.id"));
    bearers.grant("Bearer qits_tok_suite-1", "tok-subject-1", "qits:target-runner-registration");
    given()
        .header("Authorization", "Bearer qits_tok_suite-1")
        .contentType("application/json")
        .body("{\"capabilities\":{\"docker\":true,\"arch\":\"amd64\"}}")
        .post(API + "/" + id + "/register")
        .then()
        .statusCode(200)
        .body("clientId", equalTo("target-runner-client-1"))
        .body("secret", equalTo("target-runner-s3cr3t-1"))
        .body("tokenUrl", equalTo("https://idp.qits.wohlben.eu/idp/token"))
        .body("audience", equalTo("qits-platform"))
        .body("socketUrl", equalTo("wss://system.qits.wohlben.eu/system/targets/socket"));
    Target row = targets.get(id);
    assertEquals("target-runner-client-1", row.clientId);
    assertNull(row.registrationTokenId);
    assertTrue(IdpStub.requests().contains("DELETE /idp/api/tokens/tok-1"));
    given()
        .header("Authorization", "Bearer qits_tok_suite-1")
        .contentType("application/json")
        .body("{}")
        .post(API + "/" + id + "/register")
        .then()
        .statusCode(409)
        .body("code", equalTo("ALREADY_REGISTERED"));
  }

  private static Response register(UUID id, String bearer) {
    return given()
        .header("Authorization", bearer)
        .contentType("application/json")
        .body("{\"capabilities\":{\"docker\":true,\"arch\":\"amd64\"}}")
        .post(API + "/" + id + "/register");
  }

  @Test
  void aRegisteredTargetRotatesItsTokenAndRegistersAgainUnderItsOwnId() {
    UUID id = UUID.fromString(create("lab", "{\"ci\":1}").path("target.id"));
    bearers.grant("Bearer qits_tok_suite-1", "tok-subject-1", "qits:target-runner-registration");
    register(id, "Bearer qits_tok_suite-1")
        .then()
        .statusCode(200)
        .body("clientId", equalTo("target-runner-client-1"));

    admin()
        .post(API + "/" + id + "/registration-token")
        .then()
        .statusCode(200)
        .body("target.id", equalTo(id.toString()))
        .body("target.registered", is(true))
        .body("registrationToken", equalTo("qits_tok_suite-2"))
        .body("installLine", containsString("QITS_SYSTEM_RUNNER_REGISTRATION_TOKEN='qits_tok_suite-2'"));
    Target pending = targets.get(id);
    assertEquals("target-runner-client-1", pending.clientId, "the old runner keeps its client");
    assertEquals("tok-2", pending.registrationTokenId);

    bearers.grant("Bearer qits_tok_suite-2", "tok-subject-2", "qits:target-runner-registration");
    register(id, "Bearer qits_tok_suite-2")
        .then()
        .statusCode(200)
        .body("clientId", equalTo("target-runner-client-2"));
    Target row = targets.get(id);
    assertEquals(id, row.id);
    assertEquals("lab", row.name);
    assertEquals(1, row.reservedCi);
    assertEquals("target-runner-client-2", row.clientId);
    assertNull(row.registrationTokenId);
    assertNull(row.registrationTokenSubject);
    assertTrue(row.quarantined());
    assertTrue(
        IdpStub.requests().contains("DELETE /idp/api/clients/target-runner-client-1"),
        IdpStub.requests().toString());
    assertFalse(IdpStub.requests().contains("DELETE /idp/api/clients/target-runner-client-2"));
    assertTrue(IdpStub.requests().contains("DELETE /idp/api/tokens/tok-2"));

    register(id, "Bearer qits_tok_suite-2")
        .then()
        .statusCode(409)
        .body("code", equalTo("ALREADY_REGISTERED"))
        .body("message", equalTo(
            "Target lab is registered already; rotate its registration token to reinstall it"));
    register(id, "Bearer qits_tok_suite-1").then().statusCode(409);
    assertEquals("target-runner-client-2", targets.get(id).clientId);
  }

  @Test
  void aRotatedTokenOnlyRegistersWithItsOwnSubject() {
    UUID id = UUID.fromString(create("lab", "null").path("target.id"));
    bearers.grant("Bearer qits_tok_suite-1", "tok-subject-1", "qits:target-runner-registration");
    register(id, "Bearer qits_tok_suite-1").then().statusCode(200);
    admin().post(API + "/" + id + "/registration-token").then().statusCode(200);
    register(id, "Bearer qits_tok_suite-1").then().statusCode(403);
    assertEquals("target-runner-client-1", targets.get(id).clientId);
  }

  @Test
  void theInstallLineCarriesTheSlotsAnOperatorNames() {
    Response created =
        admin()
            .contentType("application/json")
            .body("{\"name\":\"lab\",\"reservations\":{\"ci\":2},\"slots\":6}")
            .post(API);
    created
        .then()
        .statusCode(201)
        .body("installLine", containsString("QITS_SYSTEM_RUNNER_SLOTS='6'"))
        .body("target.slots.setting", equalTo(6));
    String id = created.path("target.id");
    admin()
        .contentType("application/json")
        .body("{\"slots\":8}")
        .post(API + "/" + id + "/registration-token")
        .then()
        .statusCode(200)
        .body("installLine", containsString("QITS_SYSTEM_RUNNER_SLOTS='8'"))
        .body("target.slots.setting", equalTo(8))
        .body("target.slotsTotal", equalTo(8));
    // qits-3696: the named total is the setting now, so a rotation naming none carries it.
    admin()
        .contentType("application/json")
        .body("{}")
        .post(API + "/" + id + "/registration-token")
        .then()
        .statusCode(200)
        .body("installLine", containsString("QITS_SYSTEM_RUNNER_SLOTS='8'"));
    admin()
        .post(API + "/" + id + "/registration-token")
        .then()
        .statusCode(200)
        .body("installLine", containsString("QITS_SYSTEM_RUNNER_SLOTS='8'"));
    admin()
        .contentType("application/json")
        .body("{\"slots\":null}")
        .post(API + "/" + id + "/registration-token")
        .then()
        .statusCode(200)
        .body("installLine", containsString("QITS_SYSTEM_RUNNER_SLOTS='8'"))
        .body("target.slots.setting", equalTo(8));
    admin()
        .contentType("application/json")
        .body("{\"slots\":\"many\"}")
        .post(API + "/" + id + "/registration-token")
        .then()
        .statusCode(400);
    // An operator's patch clearing the setting is what hands the total back to the runner's.
    patch(UUID.fromString(id), "{\"slots\":null}").then().statusCode(200);
    admin()
        .post(API + "/" + id + "/registration-token")
        .then()
        .statusCode(200)
        .body("installLine", containsString("QITS_SYSTEM_RUNNER_SLOTS='2'"));
  }

  /**
   * qits-3696: a create's explicit slots are the target's slots setting, the operator's ceiling,
   * which the memory may only lower.
   */
  @Test
  void aTargetCreatedWithSlotsKeepsThemAsItsSettingWhichTheMemoryMayOnlyLower() {
    Response created =
        admin().contentType("application/json").body("{\"name\":\"lab\",\"slots\":2}").post(API);
    created
        .then()
        .statusCode(201)
        .body("target.slotsTotal", equalTo(2))
        .body("target.slots.setting", equalTo(2))
        .body("target.slots.source", equalTo("SETTING"));
    UUID id = UUID.fromString(created.path("target.id"));
    assertEquals(Integer.valueOf(2), targets.get(id).slotsSetting);
    UUID ran = UUID.randomUUID();
    TargetRows.lease(ran, SlotType.CI, "qits-ci", "run-1", LeaseState.ENDED, id);
    TargetRows.memoryLimit(ran, "6g");
    // 64 − 2 = 62 GiB holds ten 6g leases: the setting is the total.
    TargetRows.memory(id, 64 * GIB, null);
    recalculate(id)
        .then()
        .statusCode(200)
        .body("slotsTotal", equalTo(2))
        .body("slots.byMemory", equalTo(10))
        .body("slots.source", equalTo("SETTING"));
    // 8 − 2 = 6 GiB holds one: the memory lowers it, and the setting is kept.
    TargetRows.memory(id, 8 * GIB, null);
    recalculate(id)
        .then()
        .statusCode(200)
        .body("slotsTotal", equalTo(1))
        .body("slots.setting", equalTo(2))
        .body("slots.source", equalTo("MEMORY"));
  }

  /** qits-3696: a create naming no slots writes no setting, and the memory decides as before. */
  @Test
  void aTargetCreatedWithoutSlotsTakesItsTotalFromItsMemory() {
    Response created = create("lab", "null");
    created
        .then()
        .statusCode(201)
        .body("target.slotsTotal", equalTo(0))
        .body("target.slots.setting", nullValue());
    UUID id = UUID.fromString(created.path("target.id"));
    assertNull(targets.get(id).slotsSetting);
    UUID ran = UUID.randomUUID();
    TargetRows.lease(ran, SlotType.CI, "qits-ci", "run-1", LeaseState.ENDED, id);
    TargetRows.memoryLimit(ran, "6g");
    // 16 − 2 = 14 GiB holds two 6g leases.
    TargetRows.memory(id, 16 * GIB, null);
    recalculate(id)
        .then()
        .statusCode(200)
        .body("slotsTotal", equalTo(2))
        .body("slots.setting", nullValue())
        .body("slots.source", equalTo("MEMORY"));
  }

  @Test
  void aSlotsTotalBelowTheReservationsOrOutOfRangeIsRefusedBeforeAnythingIsMinted() {
    String id = create("lab", "{\"ci\":2,\"desk\":1}").path("target.id");
    IdpStub.reset();
    for (String slots : new String[] {"2", "-1", "1025"}) {
      admin()
          .contentType("application/json")
          .body("{\"slots\":" + slots + "}")
          .post(API + "/" + id + "/registration-token")
          .then()
          .statusCode(400);
    }
    admin()
        .contentType("application/json")
        .body("{\"name\":\"other\",\"reservations\":{\"workspace\":3},\"slots\":2}")
        .post(API)
        .then()
        .statusCode(400);
    assertEquals(java.util.List.of(), IdpStub.requests());
  }

  @Test
  void anotherTargetsTokenDoesNotRegisterThisOne() {
    UUID id = UUID.fromString(create("lab", "null").path("target.id"));
    bearers.grant("Bearer someone-else", "tok-subject-99", "qits:target-runner-registration");
    given()
        .header("Authorization", "Bearer someone-else")
        .contentType("application/json")
        .body("{}")
        .post(API + "/" + id + "/register")
        .then()
        .statusCode(403);
    admin().contentType("application/json").body("{}").post(API + "/" + id + "/register").then().statusCode(403);
    assertEquals(null, targets.get(id).clientId);
  }

  @Test
  void theListCarriesTheUsedSlotsPerType() {
    UUID id = UUID.randomUUID();
    TargetRows.target(id, "lab", 6, "client-lab", false);
    TargetRows.lease(UUID.randomUUID(), SlotType.CI, "qits-ci", "r1", LeaseState.RUNNING, id);
    TargetRows.lease(UUID.randomUUID(), SlotType.CI, "qits-ci", "r2", LeaseState.ENDING, id);
    TargetRows.lease(UUID.randomUUID(), SlotType.WORKSPACE, "qits-workspaces", "w1", LeaseState.GRANTED, id);
    TargetRows.lease(UUID.randomUUID(), SlotType.DESK, "qits-projects", "d1", LeaseState.EXITED, id);
    TargetRows.lease(UUID.randomUUID(), SlotType.AGENT, "qits-agents", "a1", LeaseState.RUNNING, id);
    admin()
        .get(API + "/" + id)
        .then()
        .statusCode(200)
        .body("used.ci", equalTo(2))
        .body("used.workspace", equalTo(1))
        .body("used.desk", equalTo(0))
        .body("used.agent", equalTo(1))
        .body("slotsTotal", equalTo(6))
        .body("login.claude", equalTo("UNKNOWN"))
        .body("kimiLoginCommand", nullValue())
        .body("runnerVersion", nullValue());
  }

  // --- the registration check (qits-2022): qits-network-access asks without registering --------

  private static Response checkRegistration(UUID id, String subject) {
    return as("dev-qits-network-access", "qits:system")
        .contentType("application/json")
        .body("{\"subject\":\"" + subject + "\"}")
        .post(API + "/" + id + "/registration-check");
  }

  @Test
  void aLiveRegistrationTokensSubjectIsConfirmed() {
    UUID id = UUID.randomUUID();
    TargetRows.target(id, "lab", 0, null, true);
    TargetRows.registrationToken(id, "tok-1", "the-real-subject");
    checkRegistration(id, "the-real-subject")
        .then()
        .statusCode(200)
        .body("targetId", equalTo(id.toString()))
        .body("targetName", equalTo("lab"))
        .body("$", not(hasKey("subject")))
        .body("$", not(hasKey("registrationTokenSubject")));
  }

  @Test
  void aDifferentSubjectIsRefused() {
    UUID id = UUID.randomUUID();
    TargetRows.target(id, "lab", 0, null, true);
    TargetRows.registrationToken(id, "tok-1", "the-real-subject");
    checkRegistration(id, "not-the-subject").then().statusCode(403);
  }

  @Test
  void noLiveTokenIsRefused() {
    UUID id = UUID.randomUUID();
    // Registered, its token spent: registrationTokenSubject is null, so nothing can match.
    TargetRows.target(id, "lab", 4, "client-lab", false);
    checkRegistration(id, "anything").then().statusCode(403);
  }

  @Test
  void anUnknownTargetIs404() {
    checkRegistration(UUID.randomUUID(), "anything").then().statusCode(404);
  }

  @Test
  void theRegistrationCheckDoorIsQitsSystemOnly() {
    UUID id = UUID.randomUUID();
    TargetRows.target(id, "lab", 0, null, true);
    TargetRows.registrationToken(id, "tok-1", "the-real-subject");
    admin()
        .contentType("application/json")
        .body("{\"subject\":\"the-real-subject\"}")
        .post(API + "/" + id + "/registration-check")
        .then()
        .statusCode(403);
    as("dyn-agent", "qits:agent")
        .contentType("application/json")
        .body("{\"subject\":\"the-real-subject\"}")
        .post(API + "/" + id + "/registration-check")
        .then()
        .statusCode(403);
    checkRegistration(id, "the-real-subject").then().statusCode(200);
  }
}
