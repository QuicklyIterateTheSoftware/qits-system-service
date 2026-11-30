package eu.wohlben.qits.system.targets.issues;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import eu.wohlben.qits.http.QitsHttpClients;
import io.opentelemetry.api.OpenTelemetry;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link HttpLoginIssueDesk} and {@link HttpEgressClaudeLogin} on the wire (qits-2904), against a
 * JDK HttpServer answering in qits-projects' and qits-egress's shapes: what each door is sent, with
 * which bearer, and how each answer is read.
 */
class LoginIssueDoorsTest {

  record Call(String method, String path, String authorization, String body) {}

  private HttpServer server;

  private final List<Call> calls = new ArrayList<>();

  private int status;

  private String answer;

  private String url;

  @BeforeEach
  void serve() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
          synchronized (calls) {
            calls.add(
                new Call(
                    exchange.getRequestMethod(),
                    exchange.getRequestURI().getRawPath(),
                    exchange.getRequestHeaders().getFirst("Authorization"),
                    body));
          }
          byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
          if (bytes.length > 0) {
            exchange.getResponseBody().write(bytes);
          }
          exchange.close();
        });
    server.start();
    url = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/";
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private static QitsHttpClients clients() {
    return QitsHttpClients.of(OpenTelemetry.noop(), "qits-system-service");
  }

  @Test
  void anIssueIsFiledAsAnIssueInTheProjectAndItsQualifiedIdRead() {
    status = 201;
    answer = "{\"qualifiedId\":\"qits-4242\",\"status\":\"OPEN\"}";
    HttpLoginIssueDesk desk = new HttpLoginIssueDesk(clients(), () -> "Bearer system", url);
    assertEquals("qits-4242", desk.open("qits", "Sign claude in on target lab", "Run it."));
    Call call = calls.get(0);
    assertEquals("POST", call.method());
    assertEquals("/api/work", call.path());
    assertEquals("Bearer system", call.authorization());
    assertEquals(
        "{\"archetype\":\"ISSUE\",\"project\":\"qits\",\"title\":\"Sign claude in on target lab\","
            + "\"description\":\"Run it.\"}",
        call.body());
  }

  @Test
  void aRefusedFilingThrowsWithWhatQitsProjectsSaid() {
    status = 403;
    answer = "{\"message\":\"Only the delivery desk or a platform service (qits:system) creates an issue.\"}";
    HttpLoginIssueDesk desk = new HttpLoginIssueDesk(clients(), () -> "Bearer system", url);
    IllegalStateException refused =
        assertThrows(IllegalStateException.class, () -> desk.open("qits", "t", "d"));
    assertTrue(refused.getMessage().contains("403"), refused.getMessage());
    assertTrue(refused.getMessage().contains("platform service"), refused.getMessage());
  }

  @Test
  void anIssueIsResolvedWithItsReasonAndOneAlreadyClosedCountsAsDone() {
    status = 200;
    answer = "{\"qualifiedId\":\"qits-4242\",\"status\":\"RESOLVED\"}";
    HttpLoginIssueDesk desk = new HttpLoginIssueDesk(clients(), () -> "Bearer system", url);
    desk.resolve("qits-4242", "Target lab reads claude PRESENT.");
    Call call = calls.get(0);
    assertEquals("/api/work/qits-4242/status", call.path());
    assertEquals(
        "{\"target\":\"RESOLVED\",\"reason\":\"Target lab reads claude PRESENT.\"}", call.body());

    status = 409;
    answer = "{\"message\":\"already RESOLVED\"}";
    desk.resolve("qits-4242", "again");
    status = 500;
    answer = "";
    assertThrows(IllegalStateException.class, () -> desk.resolve("qits-4242", "again"));
  }

  @Test
  void egressAnswersItsLoginsStateAndNeverMoreIsRead() {
    status = 200;
    answer =
        "{\"held\":true,\"usable\":false,\"expiresAt\":\"2026-10-27T00:00:00Z\","
            + "\"lastRefreshError\":\"invalid_grant (400)\",\"source\":\"hand-over x\"}";
    HttpEgressClaudeLogin egress = new HttpEgressClaudeLogin(clients(), () -> "Bearer system", url);
    assertEquals(
        Optional.of(new EgressClaudeLogin.State(true, false, "invalid_grant (400)")), egress.state());
    assertEquals("GET", calls.get(0).method());
    assertEquals("/api/claude-credential", calls.get(0).path());

    answer = "{\"held\":false,\"usable\":false,\"lastRefreshError\":null}";
    assertEquals(Optional.of(new EgressClaudeLogin.State(false, false, null)), egress.state());

    answer = "{\"held\":true,\"lastRefreshError\":null}";
    assertEquals(
        Optional.of(new EgressClaudeLogin.State(true, true, null)),
        egress.state(),
        "an answer without `usable` is judged by its refresh error alone");

    status = 503;
    answer = "";
    assertEquals(Optional.empty(), egress.state(), "unreachable decides nothing");
  }
}
