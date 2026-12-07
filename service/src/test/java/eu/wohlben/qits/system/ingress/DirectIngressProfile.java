package eu.wohlben.qits.system.ingress;

import io.quarkus.test.junit.QuarkusTestProfile;
import java.util.List;
import java.util.Map;

/**
 * A deployment with {@code tls: wildcard} on the domain {@code example.test}, as production runs
 * it: the machine-token gate and the oidc tenant on ({@code %test} turns both off), and the tenant
 * and the ingress gate at one mock idp. The deployer's variables come from {@link
 * DirectIngressResource}, which Quarkus applies at run time only, so the build behind this profile
 * is the same build that runs behind the edge. The overrides here make the tests fast and turn the
 * tenant on; none of them turns direct ingress on.
 */
public class DirectIngressProfile implements QuarkusTestProfile {

  static final String DOMAIN = "example.test";

  static final String HOST = "system.qits." + DOMAIN;

  @Override
  public Map<String, String> getConfigOverrides() {
    return Map.of(
        "qits.auth.machine.required", "true",
        "%test.qits.auth.machine.required", "true",
        "%test.quarkus.oidc.tenant-enabled", "true",
        // The landing page the terminal test dials from: https://qits.<test domain>.
        "qits.system.terminals.origin-domain", "qits." + DOMAIN,
        "qits.ingress.tls.reload-period", "1s",
        "qits.ingress.idp.retry-window", "1s");
  }

  @Override
  public List<TestResourceEntry> testResources() {
    return List.of(new TestResourceEntry(DirectIngressResource.class));
  }
}
