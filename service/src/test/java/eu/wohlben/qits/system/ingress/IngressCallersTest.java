package eu.wohlben.qits.system.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.Future;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.UpgradeRejectedException;
import io.vertx.core.http.WebSocket;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketClientOptions;
import io.vertx.core.http.WebSocketConnectOptions;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * qits-system's callers through the gate (qits-3260), on 8080 (where the edge and the wire alias
 * land) and on 443 (where they land after the cutover), each in the credential form its code sends:
 *
 * <ul>
 *   <li>Every execution target's runner ({@code /system/targets/socket}): a WebSocket with its
 *       target-runner JWT in {@code Authorization}. All CI work runs over these sockets.
 *   <li>The landing page's terminal ({@code /system/api/terminals/{id}}): a browser WebSocket.
 *       Behind the edge it arrives with {@code Authorization} (the edge moved the bearer); directly
 *       it offers the subprotocols {@code qits.bearer, <JWT>}, and the handshake must select {@code
 *       qits.bearer}.
 *   <li>qits-ci, qits-projects, qits-workspaces and qits-bootstrap (wire alias): their
 *       client-credentials JWT ({@code qits:system}) on targets and leases.
 *   <li>A node's install line ({@code GET /targets/install.sh}): the target's registration {@code
 *       qits_tok_}.
 *   <li>The landing app's pages: a person's JWT with CORS. The {@code qits} CLI and its MCP
 *       service: a person's JWT, or a {@code qits_tok_}.
 *   <li>A signed-in browser on swagger-ui ({@code api-docs}), with the {@code qits-session} cookie.
 *   <li>The deployer's probe: health, with no credential.
 * </ul>
 */
@QuarkusTest
@TestProfile(DirectIngressProfile.class)
class IngressCallersTest extends IngressCallers {

  private static final String API = "/system/api";

  private static final String TERMINAL = API + "/terminals/11111111-2222-3333-4444-555555555555";

  /** A handshake's outcome: 101 and the selected subprotocol, or the refusal's status. */
  record Upgrade(int status, String subProtocol) {}

  private Upgrade upgrade(
      boolean ssl, String path, Map<String, String> headers, List<String> subProtocols)
      throws Exception {
    WebSocketClient client =
        vertx.createWebSocketClient(
            new WebSocketClientOptions().setSsl(ssl).setTrustAll(true).setVerifyHost(false));
    try {
      java.net.URL base = ssl ? tls : plain;
      WebSocketConnectOptions options =
          new WebSocketConnectOptions()
              .setHost(base.getHost())
              .setPort(base.getPort())
              .setSsl(ssl)
              .setURI(path)
              // A machine sends no Origin; a page names its own in the headers.
              .setAllowOriginHeader(headers.containsKey("Origin"))
              .setSubProtocols(subProtocols);
      // The name the caller dials, as the Host header; the socket goes to the test server.
      options.addHeader("Host", HOST);
      headers.forEach(options::addHeader);
      Future<WebSocket> connected = client.connect(options);
      try {
        WebSocket socket =
            connected.toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
        String selected = socket.subProtocol();
        socket.close();
        return new Upgrade(101, selected);
      } catch (ExecutionException e) {
        if (e.getCause() instanceof UpgradeRejectedException rejected) {
          return new Upgrade(rejected.getStatus(), null);
        }
        throw e;
      }
    } finally {
      client.close();
    }
  }

  private static void routeAnswered(Answer answer, boolean ssl) {
    assertNotEquals(401, answer.status(), port(ssl) + ": " + answer.text());
    assertNotEquals(403, answer.status(), port(ssl) + ": " + answer.text());
  }

  @Test
  void aRunnersSocketOpensWithItsJwt() throws Exception {
    for (boolean ssl : PORTS) {
      Upgrade upgrade =
          upgrade(
              ssl,
              "/system/targets/socket",
              bearer(
                  idp.token()
                      .audience("qits-platform")
                      .subject("dev-target-0001")
                      .groups("qits:target-runner")
                      .mint()),
              List.of());
      // The handshake passes; the socket then closes, as no target has that client.
      assertEquals(101, upgrade.status(), port(ssl));
      assertEquals(401, upgrade(ssl, "/system/targets/socket", Map.of(), List.of()).status());
    }
  }

  @Test
  void theTerminalOpensBehindTheEdgeAndDirectly() throws Exception {
    for (boolean ssl : PORTS) {
      // Behind the edge: the bearer arrives in Authorization, no subprotocol.
      Upgrade edge =
          upgrade(ssl, TERMINAL, with(bearer(jwt("qits:admin")), "Origin", LANDING), List.of());
      assertEquals(101, edge.status(), port(ssl));
      // Directly: the browser's subprotocol pair, and the handshake selects the marker.
      Upgrade direct =
          upgrade(
              ssl, TERMINAL, headers("Origin", LANDING), List.of("qits.bearer", jwt("qits:admin")));
      assertEquals(101, direct.status(), port(ssl));
      assertEquals("qits.bearer", direct.subProtocol(), port(ssl));
      // A machine may not open a terminal: the role check still refuses it.
      assertEquals(
          403,
          upgrade(ssl, TERMINAL, with(bearer(jwt("qits:system")), "Origin", LANDING), List.of())
              .status(),
          port(ssl));
      assertEquals(401, upgrade(ssl, TERMINAL, headers("Origin", LANDING), List.of()).status());
    }
  }

  @Test
  void thePeerServicesJwtsReachTargetsAndLeases() throws Exception {
    Map<String, String> peer = bearer(jwt("qits:system"));
    for (boolean ssl : PORTS) {
      assertEquals(200, send(ssl, HttpMethod.GET, API + "/targets", peer).status(), port(ssl));
      routeAnswered(send(ssl, HttpMethod.GET, API + "/leases", peer), ssl);
    }
  }

  @Test
  void aNodesRegistrationTokenFetchesTheInstallScript() throws Exception {
    stubIntrospection("qits:target-runner-registration");
    for (boolean ssl : PORTS) {
      Answer answer =
          send(ssl, HttpMethod.GET, API + "/targets/install.sh", bearer("qits_tok_reg-0001"));
      assertEquals(200, answer.status(), port(ssl) + ": " + answer.text());
    }
  }

  @Test
  void theLandingPageReadsWithAPersonsJwt() throws Exception {
    for (boolean ssl : PORTS) {
      Answer preflight =
          send(
              ssl,
              HttpMethod.OPTIONS,
              API + "/targets",
              headers(
                  "Origin", LANDING,
                  "Access-Control-Request-Method", "GET",
                  "Access-Control-Request-Headers", "authorization"));
      assertEquals(204, preflight.status(), port(ssl));
      Answer read =
          send(
              ssl,
              HttpMethod.GET,
              API + "/targets",
              with(bearer(jwt("qits:admin")), "Origin", LANDING));
      assertEquals(200, read.status(), port(ssl) + ": " + read.text());
      assertEquals(LANDING, read.headers().get("Access-Control-Allow-Origin"), port(ssl));
    }
  }

  @Test
  void theCliReadsWithACommissionedToken() throws Exception {
    stubIntrospection("qits:agent");
    for (boolean ssl : PORTS) {
      Answer read = send(ssl, HttpMethod.GET, API + "/targets", bearer("qits_tok_agent-0001"));
      assertEquals(200, read.status(), port(ssl) + ": " + read.text());
    }
  }

  @Test
  void aSignedInBrowserReadsSwaggerWithItsCookie() throws Exception {
    stubSession();
    for (boolean ssl : PORTS) {
      Map<String, String> cookie = headers("Cookie", SESSION);
      assertEquals(200, send(ssl, HttpMethod.GET, "/system/q/openapi", cookie).status());
      assertEquals(200, send(ssl, HttpMethod.GET, "/system/q/swagger-ui/", cookie).status());
      assertEquals(401, send(ssl, HttpMethod.GET, API + "/targets", cookie).status(), port(ssl));
    }
  }

  @Test
  void onlyHealthIsAnonymous() throws Exception {
    for (boolean ssl : PORTS) {
      assertEquals(
          200, send(ssl, HttpMethod.GET, "/system/q/health/ready", Map.of()).status(), port(ssl));
      assertEquals(401, send(ssl, HttpMethod.GET, API + "/targets", Map.of()).status(), port(ssl));
      assertEquals(
          401,
          send(ssl, HttpMethod.GET, API + "/targets/install.sh", Map.of()).status(),
          port(ssl));
    }
  }

  @Test
  void aTlsRequestForAnotherNameIs421() throws Exception {
    assertEquals(
        421,
        send(
                true,
                HttpMethod.GET,
                "/system/q/health/ready",
                Map.of(),
                null,
                "mirror.qits.example.test")
            .status());
  }
}
