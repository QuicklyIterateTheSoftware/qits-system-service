package eu.wohlben.qits.system.api;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import eu.wohlben.qits.servicemock.idp.MockIdp;
import eu.wohlben.qits.system.testdb.EmbeddedPg;
import eu.wohlben.qits.system.testdocker.FakeDocker;
import eu.wohlben.qits.system.testdocker.TerminalClient;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusIntegrationTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import java.net.URI;
import java.util.Map;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;

/**
 * The surface of the <em>packaged artifact</em> — the fast-jar under {@code ./mvnw verify
 * -DskipITs=false}, the GraalVM binary under {@code -Dnative} — because that is where a whole class
 * of failure is visible and nowhere else.
 *
 * <p>Every other test here is a {@code @QuarkusTest}: it augments and runs in the build JVM, with
 * the full classpath present and reflection unrestricted. A native image has neither. What this
 * asserts is exactly what that difference can lose:
 *
 * <ul>
 *   <li>the build-time route prefixes — {@code /system/api} and {@code /system/q} — which the edge
 *       path-routes verbatim on every host and no unprefixed form falls back to;
 *   <li>every wire record surviving as something Jackson can write, which the build-time analysis
 *       cannot see through a {@code Response.entity(...)} — that is what {@link ApiWireReflection}
 *       is for, and a missing entry there is a 500 in the binary while the JVM suite stays green.
 *       The terminal POST is exactly such a response;
 *   <li><b>THE PSEUDO-TERMINAL ITSELF.</b> {@code ForeignPty} reaches libc through
 *       {@code java.lang.foreign}, and in a native image that needs two separate things to be
 *       right: the downcall descriptors in the domain jar's {@code reachability-metadata.json}, and
 *       {@code --initialize-at-run-time} for the class. Neither is exercised by any JVM test — the
 *       binary either fails to build or throws {@code MissingForeignRegistrationError} on the first
 *       terminal. The round trip below is the only place that is proved. It also proves {@code
 *       setsid} is really in the runtime image, which nothing else does either.
 * </ul>
 *
 * <p><b>This is also a place the identity contract is real.</b> A {@code @QuarkusTest} names its
 * caller with {@code @TestSecurity} or a suite bearer; the launched artifact runs as a deployment
 * does, so the roles have to arrive in a bearer the shipped OIDC tenant validates — here one {@link
 * MockIdp} minted ({@link PackagedWithIdp}) — on the WebSocket handshake as well as on a request.
 * Forward-auth's {@code X-Qits-User} / {@code X-Qits-Roles} leave qits-auth-core with qits-1338.
 *
 * <p>ITs are skipped by default ({@code skipITs} in the root pom) because they need a {@code
 * package} to have happened. Ask for them explicitly.
 */
@QuarkusIntegrationTest
@TestProfile(PackagedSurfaceIT.PackagedWithIdp.class)
public class PackagedSurfaceIT {

  private static final String CONTAINER = "dev-qits-ci.1.k4g0nn1ld7o272jl7fciatg6m";

  @TestHTTPResource("/")
  URI base;

  /**
   * Hands the launched artifact the same stand-in docker the suite uses.
   *
   * <p>It has to be a config OVERRIDE rather than the test config source: the launched process is
   * the packaged artifact, which does not have this module's test classpath and therefore never
   * sees {@code FakeDockerConfigSource}. The path is resolved here, in the test JVM, which does.
   */
  public static class PackagedUnderTarget implements QuarkusTestProfile {

    @Override
    public Map<String, String> getConfigOverrides() {
      Map<String, String> overrides = new java.util.LinkedHashMap<>();
      overrides.put("qits.system.docker.binary", FakeDocker.binaryPath());
      // The boot sweep would run its three calls against the fake on every launch; the sweep
      // has its own coverage and this IT is about the surface.
      overrides.put("qits.system.glances.pull-at-startup", "false");
      // The packaged artifact runs in the PROD profile, where the machine-auth gate ships on; this
      // IT is about the surface and has no idp, so the gate stays off here. StoryProfile, which
      // extends this, turns it back on against its MockIdp.
      overrides.put("qits.auth.machine.required", "false");
      // THE TARGETS MODULE'S TWO DATABASES (qits-1481), as the deployer injects them: the packaged
      // artifact opens both and runs Flyway at boot, so it gets the suite's embedded postgres.
      overrides.put("QITS_RESOURCE_DB_URL", EmbeddedPg.url("qits_system_packaged_it"));
      overrides.put("QITS_RESOURCE_DB_USERNAME", EmbeddedPg.USER);
      overrides.put("QITS_RESOURCE_DB_PASSWORD", EmbeddedPg.PASSWORD);
      overrides.put("QITS_RESOURCE_EVENTSTREAM_URL", EmbeddedPg.url("qits_system_eventstream_packaged_it"));
      overrides.put("QITS_RESOURCE_EVENTSTREAM_USERNAME", EmbeddedPg.USER);
      overrides.put("QITS_RESOURCE_EVENTSTREAM_PASSWORD", EmbeddedPg.PASSWORD);
      // No qits-events to publish to: the outbox stays dark, so no story draws a dial to it.
      overrides.put("qits.eventstream.enabled", "false");
      overrides.put("quarkus.flyway.system.clean-at-start", "true");
      overrides.put("quarkus.flyway.system.clean-disabled", "false");
      return Map.copyOf(overrides);
    }
  }

  /**
   * {@link PackagedUnderTarget} with the shipped OIDC tenant on against a {@link MockIdp}, so an
   * operator's bearer is validated the way a deployment validates it. The machine gate stays off:
   * this IT is about the surface, and {@code StoryProfile} is where the gate is under test.
   */
  public static class PackagedWithIdp extends PackagedUnderTarget {

    @Override
    public Map<String, String> getConfigOverrides() {
      MockIdp idp = MockIdp.ensureStarted();
      Map<String, String> overrides = new java.util.LinkedHashMap<>(super.getConfigOverrides());
      overrides.put("quarkus.oidc.tenant-enabled", "true");
      overrides.put("quarkus.oidc.auth-server-url", idp.baseUrl());
      return Map.copyOf(overrides);
    }
  }

  /** An authenticated operator: a bearer from this run's idp, {@code qits:admin} in its groups. */
  private static RequestSpecification asAdmin() {
    return given().header("Authorization", "Bearer " + adminToken());
  }

  /** The same identity, on a WebSocket handshake. */
  private static Map<String, String> adminHeaders() {
    return Map.of("Authorization", "Bearer " + adminToken());
  }

  private static String adminToken() {
    return MockIdp.attach()
        .token()
        .subject("packaged-it")
        .audience("qits-platform")
        .groups("qits:admin")
        .mint();
  }

  @Test
  public void thereIsNoAnonymousSurface() {
    given().when().get("/system/api/overview").then().statusCode(401);
    given().when().get("/system/api/terminals").then().statusCode(401);
  }

  @Test
  public void theMachineRoutesAreUnderTheSegmentAndAMistypedOneAnswersNoData() {
    asAdmin().when().get("/system/api/overview").then().statusCode(200);
    asAdmin().when().get("/system/api/swarm/nodes").then().statusCode(200);
    asAdmin().when().get("/system/api/nodes/local/containers").then().statusCode(200);

    // The edge path-routes verbatim, so there is no unprefixed form to fall back to.
    asAdmin().when().get("/api/overview").then().statusCode(404);

    String body =
        asAdmin().when().get("/system/api/nope").then().statusCode(404).extract().asString();
    assertFalse(body.contains("\"services\""), "a mistyped path must not answer with data: " + body);
  }

  /**
   * Every wire record, written by the binary. A record the build-time analysis never saw is a 500
   * here and green in every {@code @QuarkusTest}, which is the failure this whole IT exists for.
   */
  @Test
  public void everyReadRendersInTheBinary() {
    asAdmin()
        .when()
        .get("/system/api/overview")
        .then()
        .statusCode(200)
        .body("host.hostname", Matchers.equalTo("fake-host"))
        .body("usage.imagesBytes", Matchers.equalTo(308300000000L))
        .body("swarm.state", Matchers.equalTo("active"));

    asAdmin().when().get("/system/api/swarm/nodes/iwbwrdui2z0n62kqcjfo1erwh").then().statusCode(200);
    asAdmin()
        .when()
        .get("/system/api/swarm/services/dev-qits-artifacts")
        .then()
        .statusCode(200)
        .body("tasks", Matchers.hasSize(2));
    asAdmin().when().get("/system/api/swarm/configs/qits-edge-vhosts").then().statusCode(200);
    asAdmin().when().get("/system/api/swarm/secrets").then().statusCode(200);
    asAdmin().when().get("/system/api/nodes/local/containers/" + CONTAINER).then().statusCode(200);
    asAdmin()
        .when()
        .get("/system/api/nodes/local/containers/" + CONTAINER + "/logs")
        .then()
        .statusCode(200)
        .body("truncated", Matchers.equalTo(false));
    asAdmin().when().get("/system/api/nodes/local/images").then().statusCode(200);
    asAdmin().when().get("/system/api/nodes/local/volumes").then().statusCode(200);
    asAdmin().when().get("/system/api/nodes/local/networks").then().statusCode(200);

    // The error body is also a Response.entity(...), and the code is what the client branches on.
    asAdmin()
        .when()
        .get("/system/api/nodes/someotherwharfnode1234/containers")
        .then()
        .statusCode(409)
        .body("code", Matchers.equalTo("NODE_REMOTE"));
  }

  /**
   * THE PROOF THAT THE PSEUDO-TERMINAL SURVIVED THE IMAGE. A real PTY, a real child, keystrokes
   * down and output back, over a WebSocket whose handshake carries the gateway's headers.
   *
   * <p>Nothing else in this repository can fail this way: the FFM metadata, the run-time
   * initialisation of {@code ForeignPty} and {@code setsid} being installed in the runtime image
   * are all invisible to every JVM test and to the image build itself.
   */
  @Test
  public void aTerminalRoundTripsAgainstThePackagedArtifact() throws Exception {
    String socketPath =
        asAdmin()
            .contentType(ContentType.JSON)
            .body("{\"kind\":\"EXEC\",\"container\":\"" + CONTAINER + "\",\"shell\":\"sh\"}")
            .when()
            .post("/system/api/terminals")
            .then()
            .statusCode(201)
            .body("container.id", Matchers.hasLength(64))
            .extract()
            .path("socketPath");
    String id = socketPath.substring(socketPath.lastIndexOf('/') + 1);

    try (TerminalClient client =
        TerminalClient.connect(TerminalClient.socketUri(base, socketPath), adminHeaders())) {
      client.awaitText("fake-terminal ready");
      client.sendData("hello-from-the-binary\n");
      client.awaitText("echo:hello-from-the-binary");
      client.sendData("exit\n");
      client.awaitText("[terminal exited (code 0)]");
      assertEquals(1000, client.awaitClose());
    }

    asAdmin().when().get("/system/api/terminals/" + id).then().statusCode(404);
  }

  /** And the handshake is refused without one, in the binary too. */
  @Test
  public void theTerminalSocketStillNeedsAnIdentity() {
    try {
      TerminalClient.connect(
          TerminalClient.socketUri(base, "/system/api/terminals/11111111-2222-3333-4444-555555555555"),
          Map.of());
      throw new AssertionError("the handshake must not succeed without an identity");
    } catch (RuntimeException expected) {
      // A refused upgrade, which is what a class-level @RolesAllowed on the endpoint arranges.
    }
  }

  /** A path that matches no route answers 404, so a JSON parser never gets a page. */
  @Test
  public void aMistypedMachinePathIs404AndNeverThePage() {
    asAdmin()
        .when()
        .get("/system/api/nope")
        .then()
        .statusCode(404);

    given()
        .when()
        .get("/system/q/nope")
        .then()
        .statusCode(404);
  }

  /** THE BARE SEGMENT IS A MACHINE PATH AND ANSWERS LIKE ONE: it belongs to no route, so 404. */
  @Test
  public void theBareSegmentIsAMachinePathAndIsA404NeverThePage() {
    given()
        .when()
        .get("/system")
        .then()
        .statusCode(404);

    // The old client address, which nothing serves any more.
    given()
        .when()
        .get("/system/")
        .then()
        .statusCode(404);
  }

  @Test
  public void theReadinessEndpointIsWhereTheDeploymentLooksForIt() {
    given()
        .when()
        .get("/system/q/health/ready")
        .then()
        .statusCode(200)
        .body("status", Matchers.equalTo("UP"));
  }

  @Test
  public void theApiDocumentAndItsUiAreServedUnderTheSegment() {
    // Both live under quarkus.http.non-application-root-path, which sits OUTSIDE quarkus.rest.path
    // and carries /system on its own; at / they would be unreachable through qits-gateway.
    given().when().get("/system/q/openapi").then().statusCode(200);
    given().when().get("/system/q/swagger-ui/").then().statusCode(200);
  }
}
