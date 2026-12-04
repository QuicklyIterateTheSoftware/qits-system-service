package eu.wohlben.qits.system.targets.runner;

import eu.wohlben.qits.eventstream.EventStreamBearer;
import eu.wohlben.qits.http.QitsHttpClients;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * The two githost toggles the node mirror follows (qits-3145, epic qits-3133): {@value #CI_READS}
 * (the mirror's upstream, and reads of the Go githost's base through the mirror) and {@value
 * #WRITES} (where the routing file sends pushes). Read from qits-toggles' {@code GET
 * <qits.system.toggles.url>/toggle/<slug>/boolean} with this service's own {@code qits} client
 * bearer, kept {@link #KEEP} so a flip back takes effect at once.
 *
 * <p><b>Off means today:</b> a {@code false} or no url reads as off, and an off toggle leaves the
 * ack exactly as it was before qits-3145.
 *
 * <p><b>A failed read keeps the last answer:</b> an error, a slow call ({@link #TIMEOUT}) or an
 * answer that is not {@code true} or {@code false} keeps the slug's last known answer, so a
 * qits-toggles outage never changes the ack and never replaces the mirror container. Only when no
 * answer was ever read does a failure read as off. A failure is logged at WARN at most once a
 * minute.
 *
 * <p>Temporary: remove with the toggles (qits-3168).
 */
@ApplicationScoped
public class GithostToggles {

  /** CI slot clones and fetches; the node mirror's upstream. */
  public static final String CI_READS = "githost-go-ci-reads";

  /** Git pushes and every repository-changing call. */
  public static final String WRITES = "githost-go-writes";

  static final Duration TIMEOUT = Duration.ofSeconds(2);

  static final Duration KEEP = Duration.ofSeconds(5);

  static final Duration WARN_EVERY = Duration.ofMinutes(1);

  private static final Logger LOG = Logger.getLogger(GithostToggles.class);

  /** Both toggles at one moment. */
  public record State(boolean ciReads, boolean writes) {
    public static final State OFF = new State(false, false);
  }

  /** Reads one toggle; throws on anything but a clean answer. */
  @FunctionalInterface
  interface Reader {
    boolean read(String slug) throws Exception;
  }

  private record Kept(boolean value, Instant at) {}

  private final Map<String, Kept> kept = new ConcurrentHashMap<>();

  private final Reader reader;

  private final Clock clock;

  private final HttpClient client;

  private volatile Instant warnedAt;

  @Inject
  public GithostToggles(
      QitsHttpClients clients,
      EventStreamBearer bearer,
      @ConfigProperty(name = "qits.system.toggles.url") Optional<String> url) {
    this(clients, () -> bearer.authorization().await().atMost(TIMEOUT), url.orElse(null));
  }

  /** Outside CDI: the consumer pact drives the real HTTP against qits-toggles' recorded answers. */
  public GithostToggles(QitsHttpClients clients, Supplier<String> authorization, String url) {
    this.client = clients.wrap(HttpClient.newBuilder().connectTimeout(TIMEOUT).build());
    Optional<String> base =
        Optional.ofNullable(url).map(String::strip).filter(value -> !value.isEmpty());
    this.reader = base.isEmpty() ? null : slug -> http(base.get(), authorization, slug);
    this.clock = Clock.systemUTC();
  }

  /** Outside CDI: a test's reader ({@code null} = no url) and clock. */
  GithostToggles(Reader reader, Clock clock) {
    this.reader = reader;
    this.clock = clock;
    this.client = null;
  }

  @PreDestroy
  void close() {
    if (client != null) {
      client.shutdownNow();
    }
  }

  /** Both toggles now; {@link State#OFF} without a url. */
  public State state() {
    if (reader == null) {
      return State.OFF;
    }
    return new State(on(CI_READS), on(WRITES));
  }

  /**
   * One toggle, kept {@link #KEEP}. A failed read keeps the last known answer; off when there is
   * none.
   */
  public boolean on(String slug) {
    Instant now = clock.instant();
    Kept known = kept.get(slug);
    if (known != null && now.isBefore(known.at().plus(KEEP))) {
      return known.value();
    }
    // The last known answer, or off when none was ever read. A failure stored below keeps it, so
    // the next failure finds the same value.
    boolean fallback = known != null && known.value();
    boolean value;
    try {
      value = reader.read(slug);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      value = fallback;
    } catch (Exception e) {
      Instant last = warnedAt;
      if (last == null || !now.isBefore(last.plus(WARN_EVERY))) {
        warnedAt = now;
        LOG.warnf(
            "qits-toggles did not answer toggle %s, so it keeps %s: %s",
            slug,
            known == null ? "off (no answer read yet; today's githost)" : "its last answer, " + fallback,
            e.toString());
      }
      value = fallback;
    }
    kept.put(slug, new Kept(value, now));
    return value;
  }

  private boolean http(String base, Supplier<String> authorization, String slug) throws Exception {
    String target = base.replaceAll("/+$", "") + "/toggle/" + slug + "/boolean";
    HttpResponse<String> response =
        client.send(
            HttpRequest.newBuilder(URI.create(target))
                .timeout(TIMEOUT)
                .header("Authorization", authorization.get())
                .header("Accept", "application/json")
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString());
    if (response.statusCode() != 200) {
      throw new IllegalStateException(
          "qits-toggles answered " + response.statusCode() + " to GET " + target);
    }
    String body = response.body() == null ? "" : response.body().strip();
    return switch (body) {
      case "true" -> true;
      case "false" -> false;
      default -> throw new IllegalStateException("GET " + target + " answered " + body);
    };
  }
}
