package eu.wohlben.qits.system.targets.runner;

import eu.wohlben.qits.system.targets.control.TargetRefusal;
import eu.wohlben.qits.system.targets.control.TargetsConfig;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerProtocol;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Every address a target's runner is handed, composed from the platform's public domain — the
 * pattern of qits-projects-service's {@code DeskRunnerAddresses}. A runner lives outside the swarm
 * and reaches this platform only through its edge: {@code https://system.qits.<d>} for the install
 * script and the register door, {@code qits.system.targets.public-url} ({@code
 * wss://system.qits.<d>}) plus {@link SystemRunnerProtocol#SOCKET_PATH} for its socket, {@code
 * https://idp.qits.<d>/idp/token} for its bearer, {@code registry.qits.<d>} for its image, and the
 * githost, events and projects bases its node mirror reads from (qits-3003), and the registry and
 * mirror bases its artifacts cache (qits-3004) and its image cache (qits-3005) read through.
 *
 * <p><b>A domain without a dot is no domain</b>: every method then refuses 503 {@link
 * TargetRefusal#RUNNER_PLANE_UNCONFIGURED}, which the create door, the register door and {@code
 * install.sh} answer before anything is minted.
 */
@ApplicationScoped
public class TargetAddresses {

  /** The audience every token this platform mints carries, and the one a runner asks for. */
  public static final String AUDIENCE = "qits-platform";

  static final String PLATFORM_PROJECT = "qits";

  /** The first label of every platform Go module path, {@code qits.<d>/…} (owner ruling, qits-3101). */
  static final String GO_MODULE_ROOT = "qits";

  @Inject TargetsConfig config;

  public String serviceBase() {
    return "https://" + host("system");
  }

  public String socketUrl() {
    requireConfigured();
    return config.publicUrl().replaceAll("/+$", "") + SystemRunnerProtocol.SOCKET_PATH;
  }

  public String tokenUrl() {
    return "https://" + host("idp") + "/idp/token";
  }

  /** {@code https://githost.qits.<d>/git}, no trailing slash: the node mirror's upstream (qits-3003). */
  public String githostUrl() {
    return "https://" + host("githost") + "/git";
  }

  /** {@code https://events.qits.<d>}: where the node mirror subscribes to pushes (qits-3003). */
  public String eventsUrl() {
    return "https://" + host("events");
  }

  /** {@code https://projects.qits.<d>}: where the node mirror lists the repositories (qits-3003). */
  public String projectsUrl() {
    return "https://" + host("projects");
  }

  /**
   * {@code https://registry.qits.<d>}, no trailing slash: qits-artifacts' registry, which the node
   * mirror's artifacts cache (qits-3004) and image cache (qits-3005) read through.
   */
  public String registryUrl() {
    return "https://" + registryHost();
  }

  /**
   * {@code https://mirror.qits.<d>}, no trailing slash: qits-mirror, which the node mirror's
   * artifacts cache reads through (qits-3004) and, as the ack's {@code imageMirrorUrl}, its image
   * cache too (qits-3005).
   */
  public String mirrorUrl() {
    return "https://" + mirrorHost();
  }

  /**
   * {@code qits.<d>}: the platform's Go module prefix (qits-3357), the value qits-artifacts holds as
   * {@code qits.artifacts.go.internal-module-prefix} ({@code qits.${QITS_DOMAIN}}). The node mirror's
   * artifacts part answers hosted Go lookups for any other module itself. qits-system has no
   * setting of its own for it, so it is composed from the same domain as every address here.
   */
  public String goModulePrefix() {
    return GO_MODULE_ROOT + "." + publicDomain().orElseThrow(() -> new TargetRefusal(
        503,
        TargetRefusal.RUNNER_PLANE_UNCONFIGURED,
        "qits-system knows no public domain, so it has no Go module prefix to give a node mirror"));
  }

  public String audience() {
    return AUDIENCE;
  }

  public String registryHost() {
    return host("registry");
  }

  public String mirrorHost() {
    return host("mirror");
  }

  /**
   * The node install script's {@code {{NETWORK_ACCESS_URL}}} fill (qits-1977): blank whenever
   * there is no public domain, even though {@code qits.system.targets.network-access-url} always
   * resolves (it defaults the embedded {@code QITS_DOMAIN} to empty, the same way {@link
   * #publicDomain()} does) — a domain-less value would still match the toolkit's URL shape and
   * send a node joining a host that does not exist. {@code TargetInstallScript} passes this
   * straight through; the toolkit treats blank as "this kind of node does not join".
   */
  public String networkAccessUrl() {
    return configured() ? config.networkAccessUrl().orElse("") : "";
  }

  /** {@code registry.qits.<d>/qits/qits-system-runner:<version>}: an upgrade's image. */
  public String runnerImage(String version) {
    return registryHost() + "/" + SystemRunnerProtocol.IMAGE_REPOSITORY + ":" + version;
  }

  public boolean configured() {
    return publicDomain().isPresent();
  }

  /** 503 {@link TargetRefusal#RUNNER_PLANE_UNCONFIGURED} unless a public domain is configured. */
  public void requireConfigured() {
    host("system");
  }

  /**
   * {@code registryMirrors} for the runner's {@code ack}: every spelling of this platform's registry
   * and mirror a step may name, mapped to the edge's, and each upstream registry to its path under
   * the mirror. Empty when the deployment has no public domain.
   */
  public Map<String, String> registryMirrors() {
    Map<String, String> mirrors = new LinkedHashMap<>();
    if (!configured()) {
      return mirrors;
    }
    String registry = registryHost();
    String mirror = mirrorHost();
    for (String host : config.registryMirrors().registryHosts().orElse(List.of())) {
      put(mirrors, host, registry);
    }
    for (String host : config.registryMirrors().mirrorHosts().orElse(List.of())) {
      put(mirrors, host, mirror);
    }
    for (String pair : config.registryMirrors().upstreams().orElse(List.of())) {
      int split = pair.indexOf('=');
      if (split <= 0) {
        continue;
      }
      String path = pair.substring(split + 1).trim();
      put(mirrors, pair.substring(0, split), mirror + (path.startsWith("/") ? path : "/" + path));
    }
    return mirrors;
  }

  private static void put(Map<String, String> mirrors, String host, String target) {
    if (host == null || host.isBlank()) {
      return;
    }
    String folded = host.trim().toLowerCase(Locale.ROOT);
    if (!folded.equals(target)) {
      mirrors.putIfAbsent(folded, target);
    }
  }

  private String host(String app) {
    return app
        + "."
        + PLATFORM_PROJECT
        + "."
        + publicDomain()
            .orElseThrow(
                () ->
                    new TargetRefusal(
                        503,
                        TargetRefusal.RUNNER_PLANE_UNCONFIGURED,
                        "qits-system knows no public domain (QITS_DOMAIN is '"
                            + config.domain().orElse("")
                            + "'), so it has no address to give a target's runner; set"
                            + " QITS_DOMAIN to the platform's dotted public domain"));
  }

  Optional<String> publicDomain() {
    return config
        .domain()
        .map(value -> value.trim().toLowerCase(Locale.ROOT).replaceAll("^\\.+|\\.+$", ""))
        .filter(value -> value.indexOf('.') > 0);
  }
}
