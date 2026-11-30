package eu.wohlben.qits.system.targets.projects;

import java.util.List;

/**
 * The seam to qits-projects' project listing, {@code GET /projects/api/projects} (qits-2907): every
 * project's id and slug, which {@link ProjectSlugs} turns a lease's project id into the slug its
 * {@code TargetLeaseChanged} names. Its implementation is {@link HttpProjectListing}; the suite
 * installs a fake.
 */
public interface ProjectListing {

  /** One project: its id (a lease's {@code project_id}) and its slug (what an event names). */
  record Project(String id, String slug) {}

  /**
   * Every project.
   *
   * @throws RuntimeException when qits-projects could not be reached or answered what its door does
   *     not promise
   */
  List<Project> projects();
}
