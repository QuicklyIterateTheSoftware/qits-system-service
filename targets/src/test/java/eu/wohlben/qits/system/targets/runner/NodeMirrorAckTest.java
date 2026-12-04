package eu.wohlben.qits.system.targets.runner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import eu.wohlben.qits.systemrunner.protocol.SlotImages;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerAck;
import java.util.Map;

import eu.wohlben.qits.system.targets.control.TargetsConfig;
import eu.wohlben.qits.system.targets.entity.Target;
import eu.wohlben.qits.systemrunner.protocol.NodeMirror;
import java.lang.reflect.Proxy;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * {@link TargetRegistry#nodeMirror(Target, Optional, TargetAddresses)} (qits-3003): on only with
 * the option, its client, an image and a public domain; off otherwise.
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
  void noImageIsOffWhateverTheOptionSays() {
    assertEquals(
        NodeMirror.OFF,
        TargetRegistry.nodeMirror(row(true), Optional.empty(), addresses("wohlben.eu")));
    assertEquals(
        NodeMirror.OFF,
        TargetRegistry.nodeMirror(row(true), Optional.of("  "), addresses("wohlben.eu")));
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
  void theAcksMirrorNeverPrintsItsSecret() {
    NodeMirror on = TargetRegistry.nodeMirror(row(true), IMAGE, addresses("wohlben.eu"));
    assertFalse(on.toString().contains("mirror-s3cr3t"), on.toString());
  }

  private static Map<String, Object> extensions(NodeMirror mirror, GithostToggles.State toggles) {
    Map<String, Object> extensions =
        new SystemRunnerAck(SlotImages.NONE, null, Map.of(), mirror).extensions();
    TargetRegistry.followGithostToggles(extensions, toggles, addresses("wohlben.eu"));
    return extensions;
  }

  @Test
  void bothGithostTogglesOffLeaveTheAckAsItWas() {
    NodeMirror on = TargetRegistry.nodeMirror(row(true), IMAGE, addresses("wohlben.eu"));
    assertEquals(
        new SystemRunnerAck(SlotImages.NONE, null, Map.of(), on).extensions(),
        extensions(on, GithostToggles.State.OFF));
  }

  @Test
  void ciReadsOnNamesTheGoGithostAsTheMirrorsUpstream() {
    NodeMirror on = TargetRegistry.nodeMirror(row(true), IMAGE, addresses("wohlben.eu"));
    Map<?, ?> mirror =
        (Map<?, ?>) extensions(on, new GithostToggles.State(true, false)).get("nodeMirror");
    assertEquals("https://githost-go.qits.wohlben.eu/git", mirror.get("upstreamUrl"));
    assertFalse(mirror.containsKey("pushUrl"));
    assertEquals("https://githost.qits.wohlben.eu/git", mirror.get("githostUrl"));
  }

  @Test
  void writesOnNamesTheGoGithostAsThePushBase() {
    NodeMirror on = TargetRegistry.nodeMirror(row(true), IMAGE, addresses("wohlben.eu"));
    Map<?, ?> mirror =
        (Map<?, ?>) extensions(on, new GithostToggles.State(false, true)).get("nodeMirror");
    assertEquals("https://githost-go.qits.wohlben.eu/git", mirror.get("pushUrl"));
    assertFalse(mirror.containsKey("upstreamUrl"));
  }

  @Test
  void anOffMirrorCarriesNoToggleKeys() {
    assertEquals(
        Map.of("git", false),
        extensions(NodeMirror.OFF, new GithostToggles.State(true, true)).get("nodeMirror"));
  }
}
