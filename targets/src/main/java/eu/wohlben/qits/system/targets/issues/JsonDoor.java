package eu.wohlben.qits.system.targets.issues;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.http.QitsHttpClients;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.function.Supplier;

/**
 * One peer's JSON door over the JDK HTTP client, with a bearer asked for per call: the plumbing
 * {@link HttpLoginIssueDesk} and {@link HttpEgressClaudeLogin} share. Every failure is an {@link
 * IllegalStateException} naming the peer, the method and the path, and at most {@link
 * #DETAIL_MAX_CHARS} of what it answered.
 */
final class JsonDoor {

  static final Duration TIMEOUT = Duration.ofSeconds(10);

  static final int DETAIL_MAX_CHARS = 300;

  private static final ObjectMapper JSON = new ObjectMapper();

  private final String peer;

  private final Supplier<String> authorization;

  private final String url;

  private final HttpClient client;

  JsonDoor(String peer, QitsHttpClients clients, Supplier<String> authorization, String url) {
    this.peer = peer;
    this.authorization = authorization;
    this.url = url;
    this.client =
        clients.wrap(
            HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(TIMEOUT)
                .build());
  }

  void close() {
    client.shutdownNow();
  }

  /** What one call answered. */
  record Answer(String peer, String method, String path, int status, String body) {

    /** The answer as a JSON object when its status is {@code expected}; anything else throws. */
    JsonNode expect(int expected) {
      if (status != expected) {
        throw new IllegalStateException(
            peer + " answered " + status + " to " + method + " " + path + detail());
      }
      try {
        JsonNode node = JSON.readTree(body == null ? "" : body);
        if (node == null || !node.isObject()) {
          throw new IllegalStateException(
              peer + " answered " + method + " " + path + " with no JSON object" + detail());
        }
        return node;
      } catch (IOException e) {
        throw new IllegalStateException(
            peer + " answered " + method + " " + path + " with no JSON: " + e.getMessage(), e);
      }
    }

    String detail() {
      if (body == null || body.isBlank()) {
        return "";
      }
      String stripped = body.strip();
      return ": "
          + (stripped.length() > DETAIL_MAX_CHARS
              ? stripped.substring(0, DETAIL_MAX_CHARS) + "…"
              : stripped);
    }
  }

  Answer send(String method, String path, JsonNode body) {
    if (url == null || url.isBlank()) {
      throw new IllegalStateException("no address is configured for " + peer);
    }
    String target = url.strip().replaceAll("/+$", "") + path;
    HttpRequest.Builder request =
        HttpRequest.newBuilder(URI.create(target))
            .timeout(TIMEOUT)
            .header("Authorization", authorization.get())
            .header("Accept", "application/json");
    if (body == null) {
      request.GET();
    } else {
      request
          .header("Content-Type", "application/json")
          .method(method, HttpRequest.BodyPublishers.ofString(body.toString()));
    }
    try {
      HttpResponse<String> response =
          client.send(request.build(), HttpResponse.BodyHandlers.ofString());
      return new Answer(peer, method, path, response.statusCode(), response.body());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted while calling " + method + " " + target, e);
    } catch (IOException e) {
      throw new IllegalStateException("could not " + method + " " + target + ": " + e, e);
    }
  }

  static String text(JsonNode node, String field) {
    JsonNode value = node.path(field);
    return value.isTextual() && !value.asText().isBlank() ? value.asText() : null;
  }
}
