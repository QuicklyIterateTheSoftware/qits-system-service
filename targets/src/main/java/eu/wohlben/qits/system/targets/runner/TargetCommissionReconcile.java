package eu.wohlben.qits.system.targets.runner;

import eu.wohlben.qits.system.targets.control.Targets;
import eu.wohlben.qits.system.targets.entity.Target;
import eu.wohlben.qits.system.targets.idp.TargetRunnerCommissioner;
import io.quarkus.runtime.LaunchMode;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.jboss.logging.Logger;

/**
 * Gives back the {@code target-runner*} and {@code node-mirror} credentials no target row holds any more — the pattern of
 * qits-projects-service's {@code DeskRunnerCommissionReconcile}.
 *
 * <p><b>Judged by the target table.</b> A {@code target-runner} client belongs to the
 * target its {@code contextId} names, and is decommissioned when that row is gone or names a
 * different client; a row with no client yet spares every client of its target (a registration
 * between the commission and the write), and so does a row holding a pending registration token (a
 * re-registration after a rotation, qits-1579, between the commission and the write; the replaced
 * client is given back by the register door, or by the first pass after the token is spent). A {@code target-runner-registration} token is deleted when
 * no row's {@code registration_token_id} names it; one younger than {@link #TOKEN_GRACE} is spared,
 * because a create and a rotation commission it before the row names it.
 *
 * <p>A {@code node-mirror} client (qits-3003) is decommissioned when no row's {@code
 * node_mirror_client_id} names it, unless its target's mirror is being commissioned right now
 * ({@link TargetRunnerCommissioner#commissioningNodeMirror}): the commission lands before the row
 * names it.
 *
 * <p>It only ever deletes what the issuer just listed, filtered to its three kinds; a listing, or a
 * target table, that could not be read reaps nothing. At boot (packaged runs only) and every {@code
 * qits.system.targets.commission-reconcile-interval}. Never throws.
 */
@ApplicationScoped
public class TargetCommissionReconcile {

  private static final Logger LOG = Logger.getLogger(TargetCommissionReconcile.class);

  static final Duration TOKEN_GRACE = Duration.ofMinutes(10);

  @Inject TargetRunnerCommissioner commissioner;

  @Inject Targets targets;

  void onStart(@Observes StartupEvent event) {
    if (LaunchMode.current() != LaunchMode.NORMAL) {
      return;
    }
    Thread.ofVirtual().name("qits-system-target-commission-reconcile").start(this::reconcile);
  }

  @Scheduled(
      every = "{qits.system.targets.commission-reconcile-interval}",
      concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
  void scheduled() {
    if (LaunchMode.current() != LaunchMode.NORMAL) {
      return;
    }
    reconcile();
  }

  /** One pass; answers how many credentials it gave back. */
  int reconcile() {
    try {
      if (!commissioner.enabled()) {
        return 0;
      }
      return reapClients() + reapNodeMirrorClients() + reapRegistrationTokens(Instant.now());
    } catch (RuntimeException e) {
      LOG.warnf("The target commission reconcile did not complete: %s", e.toString());
      return 0;
    }
  }

  int reapClients() {
    Optional<List<TargetRunnerCommissioner.LiveClient>> live =
        commissioner.liveClients(TargetRunnerCommissioner.RUNNER_KIND);
    if (live.isEmpty() || live.get().isEmpty()) {
      return 0;
    }
    Map<String, Credentials> rows = credentials();
    if (rows == null) {
      return 0;
    }
    int reaped = 0;
    for (TargetRunnerCommissioner.LiveClient client : live.get()) {
      Credentials row = rows.get(client.contextId());
      if (spares(row, client.clientId())) {
        continue;
      }
      LOG.infof(
          "Decommissioning target runner client %s of target %s, which %s",
          client.clientId(),
          client.contextId(),
          row == null ? "is gone" : "is registered as " + row.clientId());
      commissioner.decommissionClient(client.clientId());
      reaped++;
    }
    return reaped;
  }

  /**
   * A {@code node-mirror} client (qits-3003) belongs to the target its {@code contextId} names, and
   * is decommissioned when that row is gone or names another (or none: every option, git, artifacts
   * since qits-3004 and images since qits-3005, is off — the row holds it while any is on); a
   * target whose mirror client is being commissioned right now spares every one of its own.
   */
  int reapNodeMirrorClients() {
    Optional<List<TargetRunnerCommissioner.LiveClient>> live =
        commissioner.liveClients(TargetRunnerCommissioner.NODE_MIRROR_KIND);
    if (live.isEmpty() || live.get().isEmpty()) {
      return 0;
    }
    Map<String, Credentials> rows = credentials();
    if (rows == null) {
      return 0;
    }
    int reaped = 0;
    for (TargetRunnerCommissioner.LiveClient client : live.get()) {
      Credentials row = rows.get(client.contextId());
      if (sparesNodeMirror(
          row, client.clientId(), commissioner.commissioningNodeMirror(client.contextId()))) {
        continue;
      }
      LOG.infof(
          "Decommissioning node mirror client %s of target %s, which %s",
          client.clientId(),
          client.contextId(),
          row == null
              ? "is gone"
              : row.nodeMirrorClientId() == null
                  ? "keeps no node mirror"
                  : "holds " + row.nodeMirrorClientId());
      commissioner.decommissionNodeMirrorClient(client.clientId());
      reaped++;
    }
    return reaped;
  }

  int reapRegistrationTokens(Instant now) {
    Optional<List<TargetRunnerCommissioner.LiveToken>> live = commissioner.liveTokens();
    if (live.isEmpty()
        || live.get().stream()
            .noneMatch(t -> TargetRunnerCommissioner.REGISTRATION_KIND.equals(t.contextKind()))) {
      return 0;
    }
    Map<String, Credentials> rows = credentials();
    if (rows == null) {
      return 0;
    }
    Set<String> referenced = new HashSet<>();
    rows.values().stream()
        .map(Credentials::registrationTokenId)
        .filter(Objects::nonNull)
        .forEach(referenced::add);
    int reaped = 0;
    for (TargetRunnerCommissioner.LiveToken token : live.get()) {
      if (!TargetRunnerCommissioner.REGISTRATION_KIND.equals(token.contextKind())
          || referenced.contains(token.tokenId())) {
        continue;
      }
      if (token.createdAt() != null && token.createdAt().isAfter(now.minus(TOKEN_GRACE))) {
        continue;
      }
      LOG.infof(
          "Deleting target registration token %s of target %s: no target row names it",
          token.tokenId(), token.contextId());
      commissioner.deleteToken(token.tokenId());
      reaped++;
    }
    return reaped;
  }

  record Credentials(String clientId, String registrationTokenId, String nodeMirrorClientId) {}

  /**
   * Whether target row {@code row} keeps {@code clientId} alive: it is the row's client, or the row
   * has no client yet, or it holds a pending registration token — either may be registering right
   * now, between qits-idp commissioning the client and the row naming it.
   */
  static boolean spares(Credentials row, String clientId) {
    return row != null
        && (row.clientId() == null
            || row.registrationTokenId() != null
            || row.clientId().equals(clientId));
  }

  /**
   * Whether target row {@code row} keeps node mirror client {@code clientId} alive: it is the row's,
   * or the row's target is {@code commissioning} one right now (it may not name it yet).
   */
  static boolean sparesNodeMirror(Credentials row, String clientId, boolean commissioning) {
    return commissioning || row != null && clientId.equals(row.nodeMirrorClientId());
  }

  private Map<String, Credentials> credentials() {
    try {
      Map<String, Credentials> rows = new HashMap<>();
      for (Target target : targets.list()) {
        rows.put(
            target.id.toString(),
            new Credentials(
                target.clientId, target.registrationTokenId, target.nodeMirrorClientId));
      }
      return rows;
    } catch (RuntimeException e) {
      LOG.warnf("Could not read the targets, so no runner credential is reaped: %s", e.toString());
      return null;
    }
  }
}
