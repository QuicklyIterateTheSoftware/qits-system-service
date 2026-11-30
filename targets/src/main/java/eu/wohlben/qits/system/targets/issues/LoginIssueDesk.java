package eu.wohlben.qits.system.targets.issues;

/**
 * The seam to qits-projects' issue doors (qits-2904), which {@link LoginIssues} files and resolves
 * a sign-in issue through: {@code POST /projects/api/work} with an {@code ISSUE} and {@code POST
 * /projects/api/work/{qualifiedId}/status} to RESOLVED with a one-line reason, both with this
 * service's own {@code qits:system} bearer — the doors qits-2803 opened to a platform service. Its
 * implementation is {@link HttpLoginIssueDesk}; the suite installs a fake.
 *
 * <p>Every call throws a {@link RuntimeException} when qits-projects could not be reached or
 * answered what its door does not promise; {@link LoginIssues} tries again on its next pass.
 */
public interface LoginIssueDesk {

  /** Files an OPEN issue in {@code project} (its id or slug) and answers its qualified id. */
  String open(String project, String title, String description);

  /** Moves the issue to RESOLVED; one a person already closed, or that is gone, counts as done. */
  void resolve(String issueQualifiedId, String reason);
}
