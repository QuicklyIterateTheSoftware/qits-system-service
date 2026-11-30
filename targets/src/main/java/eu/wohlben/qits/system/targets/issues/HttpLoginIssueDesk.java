package eu.wohlben.qits.system.targets.issues;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import eu.wohlben.qits.eventstream.EventStreamBearer;
import eu.wohlben.qits.http.QitsHttpClients;
import eu.wohlben.qits.system.targets.control.TargetsConfig;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.function.Supplier;
import org.jboss.logging.Logger;

/**
 * qits-projects' issue doors (qits-2904), over the JDK HTTP client with this service's own {@code
 * qits} client bearer — the {@code qits:system} one {@link EventStreamBearer} already mints for its
 * calls to qits-events, so no second client is configured.
 *
 * <pre>
 * POST &lt;url&gt;/work                         {archetype: ISSUE, project, title, description} → qualifiedId
 * POST &lt;url&gt;/work/{qualifiedId}/status    {target: RESOLVED, reason}
 * </pre>
 *
 * <p>Dialled at {@code qits.system.targets.login-issues.projects-url}. Read and written as JSON
 * trees, so no wire type joins the native image's reflection list.
 */
@ApplicationScoped
public class HttpLoginIssueDesk implements LoginIssueDesk {

  private static final Logger LOG = Logger.getLogger(HttpLoginIssueDesk.class);

  private static final ObjectMapper JSON = new ObjectMapper();

  private final JsonDoor door;

  @Inject
  public HttpLoginIssueDesk(
      QitsHttpClients clients,
      EventStreamBearer bearer,
      TargetsConfig config) {
    this(
        clients,
        () -> bearer.authorization().await().atMost(JsonDoor.TIMEOUT),
        config.loginIssues().projectsUrl());
  }

  /** Outside CDI: the suite drives the real HTTP against a stub. */
  public HttpLoginIssueDesk(QitsHttpClients clients, Supplier<String> authorization, String url) {
    this.door = new JsonDoor("qits-projects", clients, authorization, url);
  }

  @PreDestroy
  void close() {
    door.close();
  }

  @Override
  public String open(String project, String title, String description) {
    ObjectNode body = JSON.createObjectNode();
    body.put("archetype", "ISSUE");
    body.put("project", project);
    body.put("title", title);
    body.put("description", description);
    JsonDoor.Answer answer = door.send("POST", "/work", body);
    String qualifiedId = JsonDoor.text(answer.expect(201), "qualifiedId");
    if (qualifiedId == null) {
      throw new IllegalStateException("qits-projects answered POST /work without `qualifiedId`");
    }
    return qualifiedId;
  }

  @Override
  public void resolve(String issueQualifiedId, String reason) {
    String path =
        "/work/"
            + URLEncoder.encode(issueQualifiedId, StandardCharsets.UTF_8).replace("+", "%20")
            + "/status";
    ObjectNode body = JSON.createObjectNode();
    body.put("target", "RESOLVED");
    body.put("reason", reason);
    JsonDoor.Answer answer = door.send("POST", path, body);
    if (answer.status() == 409 || answer.status() == 404) {
      // A person resolved it or made it obsolete first, or it is gone: nothing is left to resolve.
      LOG.infof(
          "qits-projects answered %d to resolving issue %s, so it is no longer open%s",
          answer.status(), issueQualifiedId, answer.detail());
      return;
    }
    answer.expect(200);
  }
}
