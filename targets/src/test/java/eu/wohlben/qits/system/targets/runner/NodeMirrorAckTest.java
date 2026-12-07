package eu.wohlben.qits.system.targets.runner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
 * an option (git, artifacts since qits-3004, images since qits-3005), its client and a public
 * domain; off otherwise. The image is the override when set,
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

  /** A row with the artifacts option (qits-3004) and, as asked, the git one; the client is held. */
  private static Target artifactsRow(boolean gitMirror) {
    Target row = row(true);
    row.gitMirror = gitMirror;
    row.artifactsMirror = true;
    return row;
  }

  @Test
  void theArtifactsOptionAddsTheRegistryAndTheMirror() {
    assertEquals(
        new NodeMirror(
            true,
            true,
            false,
            IMAGE.get(),
            "mirror-client",
            "mirror-s3cr3t",
            "https://idp.qits.wohlben.eu/idp/token",
            "https://githost.qits.wohlben.eu/git",
            "https://events.qits.wohlben.eu",
            "https://projects.qits.wohlben.eu",
            "https://registry.qits.wohlben.eu",
            "https://mirror.qits.wohlben.eu",
            null,
            "qits.wohlben.eu"),
        TargetRegistry.nodeMirror(artifactsRow(true), IMAGE, addresses("wohlben.eu")));
  }

  /** A row with the images option alone (qits-3005); the client is held. */
  private static Target imagesRow() {
    Target row = row(true);
    row.gitMirror = false;
    row.imageMirror = true;
    return row;
  }

  @Test
  void theImagesOptionAloneIsOnWithTheRegistryAndTheImageMirror() {
    NodeMirror mirror = TargetRegistry.nodeMirror(imagesRow(), IMAGE, addresses("wohlben.eu"));
    assertTrue(mirror.any(), "images alone runs the mirror");
    assertEquals(
        new NodeMirror(
            false,
            false,
            true,
            IMAGE.get(),
            "mirror-client",
            "mirror-s3cr3t",
            "https://idp.qits.wohlben.eu/idp/token",
            "https://githost.qits.wohlben.eu/git",
            "https://events.qits.wohlben.eu",
            "https://projects.qits.wohlben.eu",
            "https://registry.qits.wohlben.eu",
            null,
            "https://mirror.qits.wohlben.eu"),
        mirror);
    assertEquals(
        java.util.List.of(
            "git",
            "images",
            "image",
            "clientId",
            "clientSecret",
            "tokenUrl",
            "githostUrl",
            "eventsUrl",
            "projectsUrl",
            "registryUrl",
            "imageMirrorUrl"),
        java.util.List.copyOf(mirror.toWire().keySet()));
  }

  @Test
  void artifactsAndImagesShareOneRegistryUrl() {
    Target row = imagesRow();
    row.artifactsMirror = true;
    NodeMirror mirror = TargetRegistry.nodeMirror(row, IMAGE, addresses("wohlben.eu"));
    assertTrue(mirror.artifacts() && mirror.images());
    assertEquals("https://registry.qits.wohlben.eu", mirror.registryUrl());
    assertEquals("https://mirror.qits.wohlben.eu", mirror.mirrorUrl());
    assertEquals("https://mirror.qits.wohlben.eu", mirror.imageMirrorUrl());
  }

  @Test
  void theImagesOptionWithoutItsClientIsOff() {
    Target row = imagesRow();
    row.nodeMirrorClientId = null;
    assertEquals(NodeMirror.OFF, TargetRegistry.nodeMirror(row, IMAGE, addresses("wohlben.eu")));
  }

  @Test
  void theArtifactsOptionAloneIsTheFullObjectWithGitOff() {
    NodeMirror mirror =
        TargetRegistry.nodeMirror(artifactsRow(false), IMAGE, addresses("wohlben.eu"));
    assertFalse(mirror.git());
    assertTrue(mirror.artifacts());
    assertEquals("mirror-client", mirror.clientId());
    assertEquals("https://idp.qits.wohlben.eu/idp/token", mirror.tokenUrl());
    assertEquals("https://registry.qits.wohlben.eu", mirror.registryUrl());
    assertEquals("https://mirror.qits.wohlben.eu", mirror.mirrorUrl());
    assertEquals(
        java.util.List.of(
            "git",
            "artifacts",
            "image",
            "clientId",
            "clientSecret",
            "tokenUrl",
            "githostUrl",
            "eventsUrl",
            "projectsUrl",
            "registryUrl",
            "mirrorUrl",
            "goModulePrefix"),
        java.util.List.copyOf(mirror.toWire().keySet()));
  }

  @Test
  void aGitOnlyMirrorKeepsItsSpellingWithoutTheArtifactsKeys() {
    NodeMirror mirror = TargetRegistry.nodeMirror(row(true), IMAGE, addresses("wohlben.eu"));
    assertNull(mirror.registryUrl());
    assertNull(mirror.mirrorUrl());
    assertFalse(mirror.toWire().containsKey("artifacts"));
    assertFalse(mirror.toWire().containsKey("registryUrl"));
    assertFalse(mirror.toWire().containsKey("mirrorUrl"));
    assertFalse(mirror.toWire().containsKey("images"));
    assertFalse(mirror.toWire().containsKey("imageMirrorUrl"));
  }

  @Test
  void theArtifactsOptionWithoutItsClientIsOff() {
    Target row = artifactsRow(false);
    row.nodeMirrorClientId = null;
    assertEquals(NodeMirror.OFF, TargetRegistry.nodeMirror(row, IMAGE, addresses("wohlben.eu")));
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
    row.nodeMirrorArtifactsResetGeneration = 2;
    assertEquals(new NodeMirrorResets(3, 2), TargetRegistry.nodeMirrorResets(row));
  }

  @Test
  void anArtifactsResetAloneIsCarriedWithGitAtZero() {
    Target row = row(false);
    row.nodeMirrorArtifactsResetGeneration = 1;
    assertEquals(new NodeMirrorResets(0, 1), TargetRegistry.nodeMirrorResets(row));
  }

  @Test
  void anImagesResetAloneIsCarriedWithTheOthersAtZero() {
    Target row = row(false);
    row.nodeMirrorImagesResetGeneration = 4;
    assertEquals(new NodeMirrorResets(0, 0, 4), TargetRegistry.nodeMirrorResets(row));
    row.nodeMirrorGitResetGeneration = 1;
    assertEquals(new NodeMirrorResets(1, 0, 4), TargetRegistry.nodeMirrorResets(row));
  }

  @Test
  void theAcksMirrorNeverPrintsItsSecret() {
    NodeMirror on = TargetRegistry.nodeMirror(row(true), IMAGE, addresses("wohlben.eu"));
    assertFalse(on.toString().contains("mirror-s3cr3t"), on.toString());
  }

  // --- the Go module prefix (qits-3357) -----------------------------------------------------------

  @Test
  void theArtifactsOptionCarriesTheGoModulePrefixOfThePublicDomain() {
    NodeMirror mirror = TargetRegistry.nodeMirror(artifactsRow(false), IMAGE, addresses("Wohlben.EU."));
    assertEquals("qits.wohlben.eu", mirror.goModulePrefix(), "the domain as every address uses it");
    assertEquals("qits.wohlben.eu", mirror.toWire().get("goModulePrefix"));
  }

  @Test
  void withoutTheArtifactsOptionThereIsNoGoModulePrefixOnTheWire() {
    NodeMirror git = TargetRegistry.nodeMirror(row(true), IMAGE, addresses("wohlben.eu"));
    assertNull(git.goModulePrefix());
    assertFalse(git.toWire().containsKey("goModulePrefix"), "a git-only object keeps its spelling");
    NodeMirror images = TargetRegistry.nodeMirror(imagesRow(), IMAGE, addresses("wohlben.eu"));
    assertNull(images.goModulePrefix());
    assertFalse(images.toWire().containsKey("goModulePrefix"));
    assertEquals(NodeMirror.OFF, TargetRegistry.nodeMirror(row(false), IMAGE, addresses("wohlben.eu")));
    assertEquals(
        NodeMirror.OFF, TargetRegistry.nodeMirror(artifactsRow(true), IMAGE, addresses("localhost")),
        "no public domain: no mirror, so no prefix either");
  }
}
