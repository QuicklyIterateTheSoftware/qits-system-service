package eu.wohlben.qits.system.targets.issues;

import java.util.Optional;

/**
 * The state of the claude login qits-egress holds for every handed-over target (qits-2665,
 * qits-2904): {@code GET /egress/api/claude-credential}, which answers a status and never a token,
 * and admits {@code qits:system}. Its implementation is {@link HttpEgressClaudeLogin}; the suite
 * installs a fake.
 */
public interface EgressClaudeLogin {

  /**
   * What the door answered.
   *
   * @param held a login is held
   * @param usable it can be used: not expired, or refreshed since
   * @param lastRefreshError why its last refresh failed, or null
   */
  record State(boolean held, boolean usable, String lastRefreshError) {

    /**
     * Held and dead: not usable, or its last refresh failed. The runner reads exactly this as
     * claude ABSENT on every handed-over target ({@code ClaudeHandOver.presence}), so it is one
     * case, not one per target. Nothing held is not dead: no login was handed over yet, and the
     * targets' own probes say whether they have one.
     */
    public boolean dead() {
      return held && (!usable || (lastRefreshError != null && !lastRefreshError.isBlank()));
    }
  }

  /** The state, or empty when qits-egress could not be asked: a pass then decides nothing about it. */
  Optional<State> state();
}
