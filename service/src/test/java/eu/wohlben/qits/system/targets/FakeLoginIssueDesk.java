package eu.wohlben.qits.system.targets;

import eu.wohlben.qits.system.targets.issues.LoginIssueDesk;
import io.quarkus.test.Mock;
import jakarta.enterprise.context.ApplicationScoped;
import java.util.ArrayList;
import java.util.List;

/**
 * The suite's stand-in for qits-projects' issue doors (qits-2904), {@code @Mock} so no
 * {@code @QuarkusTest} files a real issue. It records what was filed and resolved and answers
 * {@code qits-<n>}; {@link #failing} makes every call throw, as an unreachable qits-projects does.
 * What the real doors are sent is {@code LoginIssueDoorsTest}'s. Shared: reset in {@code
 * @BeforeEach}.
 */
@Mock
@ApplicationScoped
public class FakeLoginIssueDesk implements LoginIssueDesk {

  public record Opened(String issue, String project, String title, String description) {}

  public record Resolved(String issue, String reason) {}

  private final List<Opened> opened = new ArrayList<>();

  private final List<Resolved> resolved = new ArrayList<>();

  private boolean failing;

  private int next = 9000;

  public synchronized void reset() {
    opened.clear();
    resolved.clear();
    failing = false;
  }

  public synchronized void failing(boolean failing) {
    this.failing = failing;
  }

  public synchronized List<Opened> opened() {
    return List.copyOf(opened);
  }

  public synchronized List<Resolved> resolved() {
    return List.copyOf(resolved);
  }

  @Override
  public synchronized String open(String project, String title, String description) {
    if (failing) {
      throw new IllegalStateException("qits-projects answered 503 to POST /work");
    }
    String issue = "qits-" + next++;
    opened.add(new Opened(issue, project, title, description));
    return issue;
  }

  @Override
  public synchronized void resolve(String issueQualifiedId, String reason) {
    if (failing) {
      throw new IllegalStateException("qits-projects answered 503 to POST /work/x/status");
    }
    resolved.add(new Resolved(issueQualifiedId, reason));
  }
}
