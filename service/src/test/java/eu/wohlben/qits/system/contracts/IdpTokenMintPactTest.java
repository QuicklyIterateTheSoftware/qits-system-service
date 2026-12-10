package eu.wohlben.qits.system.contracts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import au.com.dius.pact.consumer.ConsumerPactRunnerKt;
import au.com.dius.pact.consumer.PactVerificationResult;
import au.com.dius.pact.consumer.model.MockProviderConfig;
import au.com.dius.pact.core.model.PactSpecVersion;
import io.quarkus.oidc.client.NamedOidcClient;
import io.quarkus.oidc.client.OidcClient;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * <b>The client-credentials token mint, as quarkus-oidc-client sends it</b> (qits-428): the {@code
 * qits} named client application.properties ships, switched on and pointed at a pact mock server
 * that answers what {@link IdpConsumerPactTest#MINT} promises. The row is proven here, rather than
 * in {@link IdpConsumerPactTest}, because the client only exists inside a running application, and
 * the client reads its idp from config at boot: this profile points it at a {@link PactMockRelay}
 * held from before the application starts, and the mock server binds a port of its own that the
 * relay forwards to (qits-3703).
 *
 * <p>No production call site reads this client yet — qits-eventstream's own {@code
 * QitsClientBearer} arrives with a later bump — so the test asks the named client directly, the
 * way qits-githost-service and qits-docs-service proved the same client before their own callers
 * existed.
 */
@QuarkusTest
@TestProfile(IdpTokenMintPactTest.MockIdp.class)
class IdpTokenMintPactTest {

  static {
    System.setProperty("pact_do_not_track", "true");
  }

  /** The {@link PactMockRelay} the application calls the mock idp through. */
  static final String RELAY = "qits.system.contract.idp-mock";

  /**
   * The {@code qits} client on, as the state's own caller, against the mock server. The id and
   * secret are the Basic pair {@link IdpConsumerPactTest#MINT}'s state hands the request, decoded,
   * so the client sends exactly what the pact row expects.
   */
  public static class MockIdp implements QuarkusTestProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
      Map<String, String> params = IdpConsumerPactTest.IDP.params(IdpConsumerPactTest.MINT.state());
      String basic = params.get("authorization").substring("Basic ".length());
      String[] pair =
          new String(Base64.getDecoder().decode(basic), StandardCharsets.UTF_8).split(":", 2);
      return Map.of(
          "quarkus.oidc-client.qits.client-enabled", "true",
          "quarkus.oidc-client.qits.auth-server-url", "http://127.0.0.1:" + port() + "/idp",
          "quarkus.oidc-client.qits.client-id", pair[0],
          "quarkus.oidc-client.qits.credentials.secret", pair[1]);
    }
  }

  @Inject
  @NamedOidcClient("qits")
  OidcClient client;

  @Test
  void theQitsClientMintsTheTokenTheIdpAnswers() {
    String minted =
        IdpConsumerPactTest.IDP
            .json(IdpConsumerPactTest.MINT.state(), IdpConsumerPactTest.MINT.operationId())
            .path("access_token")
            .asText();
    PactVerificationResult result =
        ConsumerPactRunnerKt.runConsumerTest(
            IdpConsumerPactTest.PACT.pact(List.of(IdpConsumerPactTest.MINT)),
            MockProviderConfig.Companion.httpConfig("127.0.0.1", 0, PactSpecVersion.V4),
            (mockServer, context) -> {
              PactMockRelay.target(RELAY, mockServer.getPort());
              assertEquals(
                  minted, client.getTokens().await().atMost(Duration.ofSeconds(20)).getAccessToken());
              return null;
            });
    assertInstanceOf(PactVerificationResult.Ok.class, result, String.valueOf(result));
  }

  /**
   * The port the application calls the mock idp on: a {@link PactMockRelay} held for the JVM's
   * life, forwarding to whichever port the running test's mock server bound (qits-3703).
   */
  static int port() {
    return PactMockRelay.port(RELAY);
  }
}
