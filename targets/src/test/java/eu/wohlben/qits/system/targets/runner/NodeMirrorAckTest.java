package eu.wohlben.qits.system.targets.runner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import eu.wohlben.qits.mirrornode.image.MirrorNodeImage;
import eu.wohlben.qits.system.targets.control.TargetsConfig;
import eu.wohlben.qits.system.targets.entity.Target;
import eu.wohlben.qits.systemrunner.protocol.NodeMirror;
import eu.wohlben.qits.systemrunner.protocol.NodeMirrorResets;
import java.lang.reflect.Proxy;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * {@link TargetRegistry#nodeMirror(Target, Optional, TargetAddresses)} (qits-3003): on only with
 * the option, its client and a public domain; off otherwise. The image is the override when set,
 * else the pinned {@link MirrorNodeImage#VERSION} (qits-3010).
 */
class NodeMirrorAckTest {

  private static final Optional<String> IMAGE =
      Optional.of("registry.qits.wohlben.eu/qits/qits-mirror-node:2026.1202.1");

  private static TargetAddresses addresses(String domain) {
    TargetsConfig config =
        (TargetsConfig)
            Proxy.newProxyInstance(
                TargetsConfig.class.getClassLoader(),
                new Class<?>[] {TargetsConfig.class},
                (proxy, method, args) -> {
                  if (method.getName().equals("domain")) {
                    return Optional.ofNullable(domain);
                  }
                  throw new UnsupportedOperationException(method.getName());
                });
    TargetAddresses addresses = new TargetAddresses();
    addresses.config = config;
    return addresses;
  }

  private static Target row(boolean gitMirror) {
    Target row = new Target();
    row.gitMirror = gitMirror;
    row.nodeMirrorClientId = gitMirror ? "mirror-client" : null;
    row.nodeMirrorClientSecret = gitMirror ? "mirror-s3cr3t" : null;
    return row;
  }

  @Test
  void theOptionOnIsTheImageTheClientAndThePublicAddresses() {
    assertEquals(
        NodeMirror.on(
            IMAGE.get(),
            "mirror-client",
            "mirror-s3cr3t",
            "https://idp.qits.wohlben.eu/idp/token",
            "https://githost.qits.wohlben.eu/git",
            "https://events.qits.wohlben.eu",
            "https://projects.qits.wohlben.eu"),
        TargetRegistry.nodeMirror(row(true), IMAGE, addresses("wohlben.eu")));
  }

  @Test
  void theOptionOffIsOff() {
    assertEquals(
        NodeMirror.OFF, TargetRegistry.nodeMirror(row(false), IMAGE, addresses("wohlben.eu")));
    assertEquals(NodeMirror.OFF, TargetRegistry.nodeMirror(null, IMAGE, addresses("wohlben.eu")));
  }

  @Test
  void noOverrideIsThePinnedImage() {
    String pinned = "registry.qits.wohlben.eu/qits/qits-mirror-node:" + MirrorNodeImage.VERSION;
    assertEquals(
        pinned,
        TargetRegistry.nodeMirror(row(true), Optional.empty(), addresses("wohlben.eu")).image());
    assertEquals(
        pinned,
        TargetRegistry.nodeMirror(row(true), Optional.of("  "), addresses("wohlben.eu")).image());
    assertEquals(
        pinned, TargetRegistry.nodeMirror(row(true), null, addresses("wohlben.eu")).image());
  }

  @Test
  void thePinnedImageIsOnThisPlatformsRegistry() {
    assertEquals(
        "registry.qits.example.org/qits/qits-mirror-node:" + MirrorNodeImage.VERSION,
        TargetRegistry.nodeMirror(row(true), Optional.empty(), addresses("example.org")).image());
  }

  @Test
  void noPublicDomainIsOff() {
    assertEquals(NodeMirror.OFF, TargetRegistry.nodeMirror(row(true), IMAGE, addresses("")));
  }

  @Test
  void anOptionWithoutItsClientIsOff() {
    Target row = row(true);
    row.nodeMirrorClientSecret = null;
    assertEquals(NodeMirror.OFF, TargetRegistry.nodeMirror(row, IMAGE, addresses("wohlben.eu")));
  }

  @Test
  void theAckCarriesTheResetGenerationOnlyOnceOneWasAsked() {
    Target row = row(false);
    assertNull(TargetRegistry.nodeMirrorResets(row), "never asked: the key is left out");
    row.nodeMirrorGitResetGeneration = 3;
    assertEquals(new NodeMirrorResets(3), TargetRegistry.nodeMirrorResets(row));
  }

  @Test
  void theAcksMirrorNeverPrintsItsSecret() {
    NodeMirror on = TargetRegistry.nodeMirror(row(true), IMAGE, addresses("wohlben.eu"));
    assertFalse(on.toString().contains("mirror-s3cr3t"), on.toString());
  }
}
