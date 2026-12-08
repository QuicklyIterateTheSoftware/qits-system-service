package eu.wohlben.qits.system.targets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.eventstream.control.CanonicalJson;
import eu.wohlben.qits.system.targets.events.TargetLeaseChanged;
import eu.wohlben.qits.system.targets.projects.ProjectSlugs;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * qits-2907: a lease a project owns announces its changes naming the project's SLUG, the value the
 * events store filters a project's events by ({@code attr=projectid=<slug>}); a lease no project
 * owns names none.
 */
@QuarkusTest
class LeaseProjectEventTest {

  private static final String PROJECT = "8273c743-e0bb-4d93-90d4-391aa10d9151";

  private static final Duration SETTLE = Duration.ZERO;

  @Inject ContractBearers bearers;

  @Inject RecordingEventBus bus;

  @Inject FakeProjectListing listing;

  @Inject ProjectSlugs slugs;

  @BeforeEach
  void clean() {
    TargetRows.clear();
    bearers.reset();
    listing.reset();
    slugs.reset();
    listing.project(PROJECT, "qits");
  }

  @AfterEach
  void disarm() {
    bearers.reset();
    listing.reset();
    slugs.reset();
  }

  @Test
  void aWorkspaceLeaseOfAProjectNamesItsSlug() throws InterruptedException {
    String id = leaseOf("dev-qits-workspaces-goservice", "WORKSPACE", "385", LeaseDoorsTest.WORKSPACE_IMAGE,
        ",\"projectId\":\"" + PROJECT + "\"");

    TargetLeaseChanged event = queued(id);
    assertEquals("qits", event.projectId());
    assertNull(event.targetName(), "a queued lease has no target yet, so no name (qits-2956)");
    String payload = CanonicalJson.payload(event).toLowerCase();
    assertTrue(payload.contains("\"projectid\":\"qits\""), payload);
    assertFalse(payload.contains(PROJECT), "the project is named by its slug, never its id");
  }

  @Test
  void aDeskLeaseNamesTheProjectItsOwnerRefIs() throws InterruptedException {
    String id = leaseOf("dev-qits-projects", "DESK", PROJECT, LeaseDoorsTest.DESK_IMAGE, "");
    assertEquals("qits", queued(id).projectId());
  }

  @Test
  void anAgentLeaseOfAProjectsAgentNamesItsSlug() throws InterruptedException {
    String id = leaseOf("dev-qits-agents", "AGENT", UUID.randomUUID().toString(),
        LeaseDoorsTest.AGENT_IMAGE, ",\"projectId\":\"" + PROJECT + "\"");
    assertEquals("qits", queued(id).projectId());
  }

  @Test
  void aCiLeaseNamesNoProject() throws InterruptedException {
    String id = leaseOf("dev-qits-ci", "CI", "run-1", LeaseDoorsTest.CI_IMAGE, "");
    TargetLeaseChanged event = queued(id);
    assertNull(event.projectId());
    assertFalse(CanonicalJson.payload(event).contains("projectId"));
  }

  @Test
  void aProjectTheListingDoesNotKnowIsNoProjectRatherThanAnId() throws InterruptedException {
    String unknown = UUID.randomUUID().toString();
    String id = leaseOf("dev-qits-projects", "DESK", unknown, LeaseDoorsTest.DESK_IMAGE, "");
    assertNull(queued(id).projectId());
  }

  private static String leaseOf(
      String clientId, String type, String ownerRef, String image, String extra) {
    return LeaseDoorsTest.lease(clientId, type, ownerRef, image, extra)
        .then()
        .statusCode(201)
        .extract()
        .path("id");
  }

  private TargetLeaseChanged queued(String id) throws InterruptedException {
    return bus.await(
            TargetLeaseChanged.class,
            e -> e.leaseId().equals(id) && "QUEUED".equals(e.state()),
            1,
            SETTLE)
        .get(0);
  }
}
