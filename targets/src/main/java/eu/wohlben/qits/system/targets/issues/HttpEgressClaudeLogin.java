package eu.wohlben.qits.system.targets.issues;

import com.fasterxml.jackson.databind.JsonNode;
import eu.wohlben.qits.eventstream.EventStreamBearer;
import eu.wohlben.qits.http.QitsHttpClients;
import eu.wohlben.qits.system.targets.control.TargetsConfig;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Optional;
import java.util.function.Supplier;
import org.jboss.logging.Logger;

/**
 * qits-egress's claude login status (qits-2904), {@code GET <url>/claude-credential → {held, usable,
 * lastRefreshError, …}}, with this service's own {@code qits:system} bearer. The door never answers
 * a token, and nothing of its answer but those three fields is read. Dialled at {@code
 * qits.system.targets.login-issues.egress-url}.
 */
@ApplicationScoped
public class HttpEgressClaudeLogin implements EgressClaudeLogin {

  private static final Logger LOG = Logger.getLogger(HttpEgressClaudeLogin.class);

  private final JsonDoor door;

  @Inject
  public HttpEgressClaudeLogin(
      QitsHttpClients clients,
      EventStreamBearer bearer,
      TargetsConfig config) {
    this(
        clients,
        () -> bearer.authorization().await().atMost(JsonDoor.TIMEOUT),
        config.loginIssues().egressUrl());
  }

  /** Outside CDI: the suite drives the real HTTP against a stub. */
  public HttpEgressClaudeLogin(QitsHttpClients clients, Supplier<String> authorization, String url) {
    this.door = new JsonDoor("qits-egress", clients, authorization, url);
  }

  @PreDestroy
  void close() {
    door.close();
  }

  @Override
  public Optional<State> state() {
    JsonNode status;
    try {
      status = door.send("GET", "/claude-credential", null).expect(200);
    } catch (RuntimeException e) {
      LOG.warnf("Could not ask qits-egress for its claude login: %s", e.getMessage());
      return Optional.empty();
    }
    JsonNode error = status.path("lastRefreshError");
    JsonNode usable = status.path("usable");
    return Optional.of(
        new State(
            status.path("held").asBoolean(false),
            // An answer without `usable` (an older qits-egress) is judged by lastRefreshError alone.
            !usable.isBoolean() || usable.booleanValue(),
            error.isTextual() && !error.asText().isBlank() ? error.asText() : null));
  }
}
