package eu.wohlben.qits.system.targets.projects;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.eventstream.EventStreamBearer;
import eu.wohlben.qits.http.QitsHttpClients;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * qits-projects' project listing (qits-2907), {@code GET <qits.system.projects.url>/projects →
 * entries[].project.{id, slug}}, over the JDK {@link HttpClient} with this service's own {@code qits}
 * client bearer — the {@code qits:system} one {@link EventStreamBearer} already mints for its calls
 * to qits-events, the same named client and identity, so no second client is configured. The pact
 * row is {@code ProjectsConsumerPactTest}. Read as a JSON tree, so no wire type joins the native
 * image's reflection list.
 */
@ApplicationScoped
public class HttpProjectListing implements ProjectListing {

  static final Duration TIMEOUT = Duration.ofSeconds(5);

  private static final ObjectMapper JSON = new ObjectMapper();

  @ConfigProperty(name = "qits.system.projects.url")
  String url;

  private final Supplier<String> authorization;

  private final HttpClient client;

  @Inject
  public HttpProjectListing(QitsHttpClients clients, EventStreamBearer bearer) {
    this(clients, () -> bearer.authorization().await().atMost(TIMEOUT), null);
  }

  /** Outside CDI: the consumer pact drives the real HTTP against qits-projects' recorded answers. */
  public HttpProjectListing(QitsHttpClients clients, Supplier<String> authorization, String url) {
    this.authorization = authorization;
    this.url = url;
    this.client = clients.wrap(HttpClient.newBuilder().connectTimeout(TIMEOUT).build());
  }

  @PreDestroy
  void close() {
    client.shutdownNow();
  }

  @Override
  public List<Project> projects() {
    if (url == null || url.isBlank()) {
      throw new IllegalStateException("no address is configured for qits-projects");
    }
    String target = url.strip().replaceAll("/+$", "") + "/projects";
    HttpResponse<String> response;
    try {
      response =
          client.send(
              HttpRequest.newBuilder(URI.create(target))
                  .timeout(TIMEOUT)
                  .header("Authorization", authorization.get())
                  .header("Accept", "application/json")
                  .GET()
                  .build(),
              HttpResponse.BodyHandlers.ofString());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted while calling GET " + target, e);
    } catch (java.io.IOException e) {
      throw new IllegalStateException("could not GET " + target + ": " + e, e);
    }
    if (response.statusCode() != 200) {
      throw new IllegalStateException(
          "qits-projects answered " + response.statusCode() + " to GET " + target);
    }
    JsonNode entries;
    try {
      entries = JSON.readTree(response.body() == null ? "" : response.body()).path("entries");
    } catch (java.io.IOException e) {
      throw new IllegalStateException(target + " answered with no JSON: " + e.getMessage(), e);
    }
    if (!entries.isArray()) {
      throw new IllegalStateException("qits-projects answered GET /projects without `entries`");
    }
    List<Project> projects = new ArrayList<>();
    for (JsonNode entry : entries) {
      JsonNode project = entry.path("project");
      String id = text(project, "id");
      String slug = text(project, "slug");
      if (id != null && slug != null) {
        projects.add(new Project(id, slug));
      }
    }
    return List.copyOf(projects);
  }

  private static String text(JsonNode node, String field) {
    JsonNode value = node.path(field);
    return value.isTextual() && !value.asText().isBlank() ? value.asText() : null;
  }
}
