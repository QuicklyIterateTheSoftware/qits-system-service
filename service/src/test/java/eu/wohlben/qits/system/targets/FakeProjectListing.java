package eu.wohlben.qits.system.targets;

import eu.wohlben.qits.system.targets.projects.ProjectListing;
import io.quarkus.test.Mock;
import jakarta.enterprise.context.ApplicationScoped;
import java.util.ArrayList;
import java.util.List;

/**
 * The suite's stand-in for qits-projects' project listing (qits-2907), {@code @Mock} so no
 * {@code @QuarkusTest} dials a real qits-projects. Unscripted there are no projects, so every lease
 * event of the existing tests names none. What the real door is asked and answers is the pact's
 * ({@code ProjectsConsumerPactTest}). Application-scoped and shared: reset in {@code @BeforeEach},
 * together with {@code ProjectSlugs}.
 */
@Mock
@ApplicationScoped
public class FakeProjectListing implements ProjectListing {

  private final List<Project> projects = new ArrayList<>();

  public synchronized void reset() {
    projects.clear();
  }

  public synchronized void project(String id, String slug) {
    projects.add(new Project(id, slug));
  }

  @Override
  public synchronized List<Project> projects() {
    return List.copyOf(projects);
  }
}
