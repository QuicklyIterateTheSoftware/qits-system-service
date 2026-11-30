package eu.wohlben.qits.system.targets;

import eu.wohlben.qits.system.targets.issues.EgressClaudeLogin;
import io.quarkus.test.Mock;
import jakarta.enterprise.context.ApplicationScoped;
import java.util.Optional;

/**
 * The suite's stand-in for qits-egress's claude login status (qits-2904), {@code @Mock} so no
 * {@code @QuarkusTest} dials a real qits-egress. Unscripted it holds a usable login. Shared: reset
 * in {@code @BeforeEach}.
 */
@Mock
@ApplicationScoped
public class FakeEgressClaudeLogin implements EgressClaudeLogin {

  private static final State USABLE = new State(true, true, null);

  private Optional<State> state = Optional.of(USABLE);

  public synchronized void reset() {
    state = Optional.of(USABLE);
  }

  /** What the door answers next; empty is qits-egress not answering. */
  public synchronized void answer(Optional<State> state) {
    this.state = state;
  }

  @Override
  public synchronized Optional<State> state() {
    return state;
  }
}
