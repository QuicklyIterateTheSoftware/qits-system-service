package eu.wohlben.qits.system.contracts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import eu.wohlben.qits.http.QitsHttpClients;
import eu.wohlben.qits.pact.consumer.ConsumerPact;
import eu.wohlben.qits.pact.consumer.GoldenInteraction;
import eu.wohlben.qits.pact.consumer.GoldenMasters;
import eu.wohlben.qits.pact.consumer.Trigger;
import eu.wohlben.qits.system.targets.runner.GithostToggles;
import io.opentelemetry.api.OpenTelemetry;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The pact against qits-toggles-service, {@code
 * pacts/qits-system-service_qits-toggles-service.json} (qits-3142): the two githost toggles the
 * node mirror follows, read by {@link GithostToggles}. One row per slug, each naming its slug in the
 * path, so qits-toggles' retirement run sees the toggle in use.
 *
 * <p>Status only: the shared helper binds no bare JSON boolean body, so the mock answers none, and
 * a read with no answer yet reads as off, as the recorded {@code false} does.
 *
 * <p>Temporary: remove with the toggles (qits-3168).
 */
class TogglesConsumerPactTest {

  static final String CONSUMER = IdpConsumerPactTest.CONSUMER;

  static final GoldenMasters TOGGLES = GoldenMasters.of("qits-toggles-service", "qits-toggles");

  /** Read when a target's ack is built, and on the toggles check's schedule. */
  static final Trigger ACK =
      Trigger.schedule("TargetRegistry.githostTogglesCheck (the node mirror's githost toggles)");

  static final GoldenInteraction CI_READS = row(GithostToggles.CI_READS);

  static final GoldenInteraction WRITES = row(GithostToggles.WRITES);

  static final ConsumerPact PACT = ConsumerPact.of(CONSUMER, TOGGLES, CI_READS, WRITES);

  private static GoldenInteraction row(String slug) {
    return GoldenInteraction.of(ACK, "toggle " + slug + " is declared", "getToggleBoolean")
        .header("Authorization", "{authorization}");
  }

  @Test
  void ciReadsIsReadByItsSlug() {
    read(CI_READS, GithostToggles.CI_READS);
  }

  @Test
  void writesIsReadByItsSlug() {
    read(WRITES, GithostToggles.WRITES);
  }

  private static void read(GoldenInteraction row, String slug) {
    PACT.run(
        row,
        (url, recorded) -> {
          assertEquals(slug, recorded.params().get("slug"));
          GithostToggles toggles =
              new GithostToggles(
                  QitsHttpClients.of(OpenTelemetry.noop(), CONSUMER),
                  () -> recorded.params().get("authorization"),
                  url + "/toggles/api");
          assertFalse(toggles.on(slug), "the toggle is off");
        });
  }

  @Test
  void theCommittedPactIsWhatTheRowsWrite() {
    PACT.compareOrWritePactFile();
  }

  @Test
  void everyRowIsRecordedAndReferenced() {
    assertEquals(List.of(CI_READS, WRITES), PACT.recorded());
    PACT.assertEveryInteractionCarriesBothReferences();
  }
}
