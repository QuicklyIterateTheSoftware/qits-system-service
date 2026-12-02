package eu.wohlben.qits.system.targets.issues;

import eu.wohlben.qits.id.Ids;
import eu.wohlben.qits.system.targets.control.SlotAllocator;
import eu.wohlben.qits.system.targets.control.TargetPresence;
import eu.wohlben.qits.system.targets.control.TargetsConfig;
import eu.wohlben.qits.system.targets.entity.LoginIssue;
import eu.wohlben.qits.system.targets.entity.LoginValue;
import eu.wohlben.qits.system.targets.entity.SlotType;
import eu.wohlben.qits.system.targets.entity.Target;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.LaunchMode;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.jboss.logging.Logger;

/**
 * <b>A missing or dead harness sign-in is on the board</b> (qits-2904). A target whose login probe
 * read ABSENT, or a qits-egress whose claude login died, used to wait until somebody happened to
 * look; this files the issue itself, at qits-projects, as this service's own {@code qits:system}
 * client ({@link LoginIssueDesk}), the way qits-deployments files a held deploy's (qits-2803), and
 * resolves it once the login is back.
 *
 * <ul>
 *   <li><b>A target</b> that is registered, connected (its probe is fresh, not a row left from
 *       before) and can ever run WORKSPACE, DESK or AGENT leases ({@link
 *       SlotAllocator#canEverRun}, its maximum not 0), whose login for a harness in {@code
 *       login-issues.harnesses} reads ABSENT. UNKNOWN files nothing: the probe could not tell.
 *   <li><b>qits-egress</b>, whose claude login is held and dead ({@link
 *       EgressClaudeLogin.State#dead}). Since qits-2665 every handed-over target's claude probe
 *       reads that login, so a dead one reads ABSENT on all of them at once: it is ONE case, the
 *       issue names one connected target to sign in on (any sign-in replaces the login qits-egress
 *       holds), and no target's own claude issue is opened while it lasts — nor while qits-egress
 *       cannot be asked and its issue is open.
 * </ul>
 *
 * <p><b>A case is confirmed before it is filed</b> (qits-2975). One transient reading asked the
 * owner for a sign-in that resolved itself five minutes later: a target read ABSENT on one probe
 * between PRESENT ones, a qits-egress refresh failed once and its next check cleared it. So the
 * first pass that wants a case only records a sighting, and the case is filed once it still holds
 * {@code login-issues.confirm} later: for a target, on a probe whose {@code loginCheckedAt} is at
 * least that much newer than the one first sighted (a newer reading, not time passing on the same
 * one; pass time when the row has no probe stamp); for qits-egress, which has no probe stamp, on a
 * pass at least that long after the first. A pass that no longer wants the case drops its
 * sighting, so the next one starts over. The sightings live in memory: a restart delays a real
 * filing by {@code confirm}, no more. Resolving is not confirmed: an open issue resolves on the
 * first reading that clears it.
 *
 * <p><b>One issue per case</b>, {@code (subject, harness)}: {@code login_issue} (V17) holds the
 * open row and its partial unique index refuses a second. <b>It resolves itself</b> once the login
 * reads PRESENT (or qits-egress's is usable again), naming the target and the time seen, and when
 * the target is deleted or no longer runs those leases.
 *
 * <p><b>One reconcile, from the rows.</b> The registry nudges it when a login changes, a tick every
 * {@code login-issues.sweep} retries while qits-projects or qits-egress cannot be reached, and the
 * first pass at boot files what was missed. A filing whose answer was lost before its row was
 * written is filed again on the next pass — a duplicate a person can close, never a dead login
 * nobody hears of. One plain daemon thread; the nudges only wake it. Nothing runs on its own in
 * test mode: the suite drives {@link #sweep(Instant)}, stepping the pass time itself.
 */
@ApplicationScoped
public class LoginIssues {

  private static final Logger LOG = Logger.getLogger(LoginIssues.class);

  /** qits-projects' limit on an issue's description ({@code Archetypes.ISSUE_DESCRIPTION_LIMIT}). */
  static final int DESCRIPTION_LIMIT = 280;

  static final String CLAUDE = "claude";

  @Inject TargetsConfig config;

  @Inject TargetPresence presence;

  @Inject LoginIssueDesk desk;

  @Inject EgressClaudeLogin egress;

  private final Semaphore wake = new Semaphore(0);

  /** The first sighting of each case not filed yet, by {@link Case#key()}; see the class javadoc. */
  private final Map<String, Sighting> sightings = new HashMap<>();

  private volatile Thread ticker;

  void onStart(@Observes StartupEvent event) {
    if (LaunchMode.current() == LaunchMode.TEST || !config.loginIssues().enabled()) {
      return;
    }
    long seconds = Math.max(1, config.loginIssues().sweep().toSeconds());
    Thread thread =
        new Thread(
            () -> {
              while (!Thread.currentThread().isInterrupted()) {
                try {
                  // Wait first: at boot no runner has dialled yet, so nothing reads connected.
                  wake.tryAcquire(seconds, TimeUnit.SECONDS);
                  wake.drainPermits();
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                  return;
                }
                try {
                  sweep();
                } catch (RuntimeException e) {
                  LOG.warnf(e, "Could not reconcile the issues of missing sign-ins");
                }
              }
            },
            "system-login-issues");
    thread.setDaemon(true);
    ticker = thread;
    thread.start();
  }

  @PreDestroy
  void shutdown() {
    Thread thread = ticker;
    if (thread != null) {
      thread.interrupt();
    }
  }

  /** A login may have changed: run a pass soon, off the caller's thread. */
  public void nudge() {
    wake.release();
  }

  /** What one pass did. */
  public record Pass(int opened, int resolved) {}

  /**
   * A case that wants an issue: its key, the target it names, the text to file, and the probe that
   * read it ({@code probedAt}, null for qits-egress or a row without a probe stamp).
   */
  record Case(
      String subject,
      String harness,
      UUID targetId,
      String targetName,
      String title,
      String description,
      Instant probedAt) {
    String key() {
      return key(subject, harness);
    }

    /** The time a confirmation is measured in: the probe's, else the pass's. */
    Instant reading(Instant pass) {
      return probedAt == null ? pass : probedAt;
    }

    static String key(String subject, String harness) {
      return subject + "|" + harness;
    }
  }

  /** The reading a case was first wanted on, and the pass that saw it. */
  private record Sighting(Instant reading, Instant pass) {}

  /** One pass, now. */
  public Pass sweep() {
    return sweep(Instant.now());
  }

  /**
   * One pass at {@code now}: files the issue of every confirmed case that has none, then resolves
   * every open one whose login is back. Each case is its own attempt, so one qits-projects refuses
   * leaves the others to go ahead. Public so the suite drives it on a time of its choosing.
   */
  public synchronized Pass sweep(Instant now) {
    if (!config.loginIssues().enabled()) {
      sightings.clear();
      return new Pass(0, 0);
    }
    List<String> harnesses = harnesses();
    List<Target> targets = QuarkusTransaction.requiringNew().call(() -> Target.<Target>listAll());
    targets.sort(Comparator.comparing(target -> target.name));
    Optional<EgressClaudeLogin.State> egressState =
        harnesses.contains(CLAUDE) ? egress.state() : Optional.empty();
    boolean egressDead = egressState.map(EgressClaudeLogin.State::dead).orElse(false);
    Map<String, LoginIssue> open = new HashMap<>();
    for (LoginIssue row : QuarkusTransaction.requiringNew().call(LoginIssue::open)) {
      open.put(Case.key(row.subject, row.harness), row);
    }
    // While qits-egress cannot be asked, its open issue still speaks for the targets' claude.
    boolean egressSpeaksForClaude =
        egressDead
            || (egressState.isEmpty() && open.containsKey(Case.key(LoginIssue.EGRESS, CLAUDE)));

    List<Case> wanted = new ArrayList<>();
    for (Target target : targets) {
      if (!target.registered() || !runsAgents(target) || !presence.connected(target.id)) {
        continue;
      }
      for (String harness : harnesses) {
        boolean heldBack = egressSpeaksForClaude && CLAUDE.equals(harness);
        if (login(target, harness) == LoginValue.ABSENT && !heldBack) {
          wanted.add(targetCase(target, harness));
        }
      }
    }
    if (egressDead) {
      Target signIn = signInTarget(targets);
      if (signIn == null) {
        LOG.warn(
            "qits-egress's claude login is dead, and no connected target runs agent slots to sign"
                + " in on: no issue is filed until one does");
      } else {
        wanted.add(egressCase(signIn, egressState.get()));
      }
    }

    Duration confirm = config.loginIssues().confirm();
    Map<String, Sighting> seen = new HashMap<>();
    int opened = 0;
    for (Case wants : wanted) {
      if (open.containsKey(wants.key())) {
        continue;
      }
      Instant reading = wants.reading(now);
      Sighting first = sightings.get(wants.key());
      if (first == null) {
        first = new Sighting(reading, now);
      }
      if (Duration.between(first.reading(), reading).compareTo(confirm) < 0) {
        if (!sightings.containsKey(wants.key())) {
          LOG.infof("%s; filing once %s", unconfirmed(wants), confirmation(wants, confirm));
        }
        seen.put(wants.key(), first);
      } else if (open(wants)) {
        opened++;
      } else {
        seen.put(wants.key(), first); // confirmed, not filed: the next pass tries again
      }
    }
    Set<String> wantedKeys = new HashSet<>();
    for (Case wants : wanted) {
      wantedKeys.add(wants.key());
    }
    for (Map.Entry<String, Sighting> dropped : sightings.entrySet()) {
      if (!wantedKeys.contains(dropped.getKey())) {
        LOG.debugf(
            "%s no longer wants an issue, sighted %s: nothing filed",
            dropped.getKey(), stamp(dropped.getValue().pass()));
      }
    }
    sightings.clear();
    sightings.putAll(seen);
    Map<UUID, Target> byId = new HashMap<>();
    for (Target target : targets) {
      byId.put(target.id, target);
    }
    int resolved = 0;
    for (LoginIssue row : open.values()) {
      String reason = resolution(row, byId, harnesses, egressState);
      if (reason != null && resolve(row, reason)) {
        resolved++;
      }
    }
    return new Pass(opened, resolved);
  }

  private static String unconfirmed(Case wants) {
    return LoginIssue.EGRESS.equals(wants.subject())
        ? "qits-egress's claude login reads dead"
        : "Target " + wants.targetName() + " reads " + wants.harness() + " ABSENT";
  }

  private static String confirmation(Case wants, Duration confirm) {
    return wants.probedAt() == null
        ? "it still holds after " + confirm
        : "a probe confirms it after " + confirm;
  }

  private List<String> harnesses() {
    List<String> harnesses = new ArrayList<>();
    for (String harness : config.loginIssues().harnesses()) {
      String name = harness.strip().toLowerCase(Locale.ROOT);
      if (!name.isEmpty() && !harnesses.contains(name)) {
        harnesses.add(name);
      }
    }
    return harnesses;
  }

  private boolean open(Case wants) {
    String issue;
    try {
      issue = desk.open(config.loginIssues().project(), wants.title(), wants.description());
    } catch (RuntimeException e) {
      LOG.warnf(
          "Could not file the issue of %s's %s sign-in, trying again on the next pass: %s",
          wants.subject(), wants.harness(), e.getMessage());
      return false;
    }
    try {
      QuarkusTransaction.requiringNew()
          .run(
              () -> {
                LoginIssue row = new LoginIssue();
                row.id = Ids.newId();
                row.subject = wants.subject();
                row.harness = wants.harness();
                row.targetId = wants.targetId();
                row.targetName = wants.targetName();
                row.issue = issue;
                row.openedAt = Instant.now();
                row.persist();
              });
    } catch (RuntimeException e) {
      LOG.warnf(
          "Filed issue %s for %s's %s sign-in but could not record it: %s",
          issue, wants.subject(), wants.harness(), e.getMessage());
      return false;
    }
    LOG.infof("Filed issue %s for %s's %s sign-in", issue, wants.subject(), wants.harness());
    return true;
  }

  private boolean resolve(LoginIssue row, String reason) {
    try {
      desk.resolve(row.issue, reason);
    } catch (RuntimeException e) {
      LOG.warnf(
          "Could not resolve issue %s of %s's %s sign-in, trying again on the next pass: %s",
          row.issue, row.subject, row.harness, e.getMessage());
      return false;
    }
    Instant now = Instant.now();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              LoginIssue fresh = LoginIssue.findById(row.id);
              if (fresh != null && fresh.resolvedAt == null) {
                fresh.resolvedAt = now;
                fresh.resolution = reason;
              }
            });
    LOG.infof("Resolved issue %s: %s", row.issue, reason);
    return true;
  }

  /** The one-line reason an open issue resolves with, or null while its login is still missing. */
  static String resolution(
      LoginIssue row,
      Map<UUID, Target> targets,
      List<String> harnesses,
      Optional<EgressClaudeLogin.State> egressState) {
    if (LoginIssue.EGRESS.equals(row.subject)) {
      if (egressState.isEmpty() || !egressState.get().held() || egressState.get().dead()) {
        return null;
      }
      return "qits-egress holds a usable claude login again, seen "
          + stamp(Instant.now())
          + " (the issue named target "
          + row.targetName
          + ").";
    }
    Target target = row.targetId == null ? null : targets.get(row.targetId);
    if (target == null) {
      return "Target " + row.targetName + " was deleted, seen " + stamp(Instant.now()) + ".";
    }
    if (login(target, row.harness) == LoginValue.PRESENT) {
      return "Target "
          + target.name
          + " reads "
          + row.harness
          + " PRESENT, probed "
          + stamp(target.loginCheckedAt == null ? Instant.now() : target.loginCheckedAt)
          + ".";
    }
    if (!harnesses.contains(row.harness)) {
      return "The platform no longer depends on " + row.harness + " sign-ins.";
    }
    if (!target.registered() || !runsAgents(target)) {
      return "Target "
          + target.name
          + " runs no workspace, desk or agent lease any more, seen "
          + stamp(Instant.now())
          + ".";
    }
    return null;
  }

  /** The command an issue cites, whole: {@code qits targets sign-in --target <name> --harness <harness>}. */
  static String command(String targetName, String harness) {
    return "qits targets sign-in --target " + targetName + " --harness " + harness;
  }

  static Case targetCase(Target target, String harness) {
    String command = "`" + command(target.name, harness) + "`";
    String probed =
        target.loginCheckedAt == null ? "" : " (probed " + stamp(target.loginCheckedAt) + ")";
    String text =
        "Target "
            + target.name
            + " has no "
            + harness
            + " login: it reads ABSENT"
            + probed
            + ", so its workspace, desk and agent leases cannot use "
            + harness
            + ". Sign it in: "
            + command;
    if (text.length() > DESCRIPTION_LIMIT) {
      text = "Target " + target.name + " has no " + harness + " login. Sign it in: " + command;
    }
    if (text.length() > DESCRIPTION_LIMIT) {
      text = "No " + harness + " login. Sign it in: " + command;
    }
    return new Case(
        LoginIssue.targetSubject(target.id),
        harness,
        target.id,
        target.name,
        "Sign " + harness + " in on target " + target.name,
        fit(text),
        target.loginCheckedAt);
  }

  static Case egressCase(Target signIn, EgressClaudeLogin.State state) {
    String command = "`" + command(signIn.name, CLAUDE) + "`";
    String why =
        state.lastRefreshError() == null
            ? "it expired and was not refreshed"
            : "its refresh failed: " + oneLine(state.lastRefreshError());
    String head = "The claude login qits-egress holds for every agent is dead (";
    String tail =
        "), so no agent reaches Claude. A sign-in on any target replaces it, for example: "
            + command;
    String text = head + why + tail;
    if (text.length() > DESCRIPTION_LIMIT) {
      int room = DESCRIPTION_LIMIT - head.length() - tail.length() - 1;
      text =
          room > 20
              ? head + why.substring(0, room) + "…" + tail
              : "qits-egress's claude login is dead. A sign-in on any target replaces it: "
                  + command;
    }
    return new Case(
        LoginIssue.EGRESS,
        CLAUDE,
        signIn.id,
        signIn.name,
        "Sign claude in again: qits-egress's login is dead",
        fit(text),
        null);
  }

  /**
   * The target to sign in on for qits-egress: a connected one that runs agent slots, not
   * quarantined first, then by name; null when none is connected.
   */
  private Target signInTarget(List<Target> sortedByName) {
    Target fallback = null;
    for (Target target : sortedByName) {
      if (!target.registered() || !runsAgents(target) || !presence.connected(target.id)) {
        continue;
      }
      if (!target.quarantined()) {
        return target;
      }
      if (fallback == null) {
        fallback = target;
      }
    }
    return fallback;
  }

  /** Whether the target can ever run a WORKSPACE, DESK or AGENT lease: the leases a login gates. */
  static boolean runsAgents(Target target) {
    return runs(target, SlotType.WORKSPACE, target.maxWorkspace)
        || runs(target, SlotType.DESK, target.maxDesk)
        || runs(target, SlotType.AGENT, target.maxAgent);
  }

  private static boolean runs(Target target, SlotType type, Integer maximum) {
    return (maximum == null || maximum > 0)
        && SlotAllocator.canEverRun(target.slotsTotal, target.reservations(), type);
  }

  static LoginValue login(Target target, String harness) {
    return switch (harness) {
      case CLAUDE -> target.loginClaude;
      case "kimi" -> target.loginKimi;
      default -> null;
    };
  }

  private static String stamp(Instant instant) {
    return instant.truncatedTo(ChronoUnit.SECONDS).toString();
  }

  private static String oneLine(String text) {
    return text.replaceAll("\\s+", " ").strip();
  }

  /**
   * The description never passes qits-projects' limit. The shorter texts above keep the command
   * whole; this cuts it only for a target name too long for any text to fit.
   */
  private static String fit(String text) {
    return text.length() > DESCRIPTION_LIMIT ? text.substring(0, DESCRIPTION_LIMIT) : text;
  }
}
