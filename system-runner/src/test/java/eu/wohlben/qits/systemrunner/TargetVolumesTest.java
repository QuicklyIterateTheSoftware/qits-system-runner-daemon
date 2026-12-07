package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * The CI caches added by qits-1809 (ci-daemon) and qits-3297 (ci-gomod) are mounted into every new
 * CI lease, and leave the CI mounts hash as it was: a CI container still running when the runner is upgraded must read as current, not be
 * stopped and recreated mid-run.
 */
class TargetVolumesTest {

  private final TargetVolumes volumes =
      new TargetVolumes(SystemRunnerIdentity.IDENTITY, "r1", ExternalVolumes.NONE);

  @Test
  void theCiDaemonCacheIsACiCache() {
    assertEquals("qits-system-runner-ci-daemon-r1", volumes.ciDaemon());
    assertTrue(volumes.ciCaches().contains(volumes.ciDaemon()));
    assertEquals(volumes.ciDaemon(), volumes.mounts(null).ciDaemon());
  }

  @Test
  void theGoModuleCacheIsACiCache() {
    assertEquals("qits-system-runner-ci-gomod-r1", volumes.ciGoMod());
    assertTrue(volumes.ciCaches().contains(volumes.ciGoMod()));
    assertEquals(volumes.ciGoMod(), volumes.mounts(null).ciGoMod());
    assertFalse(volumes.owned().contains(volumes.ciGoMod()), "never an agent type's node volume");
  }

  /**
   * qits-3419: the dependency caches are ci-m2, ci-pnpm and ci-gomod; where the node mirror serves
   * dependencies a CI lease is given, and makes, only ci-git and ci-daemon; with it off, all five.
   */
  @Test
  void whereTheNodeMirrorServesDependenciesNoCiDependencyCacheIsMountedOrMade() {
    assertEquals(
        java.util.List.of(
            "qits-system-runner-ci-m2-r1",
            "qits-system-runner-ci-pnpm-r1",
            "qits-system-runner-ci-gomod-r1"),
        volumes.ciDependencyCaches());
    assertEquals(
        java.util.List.of("qits-system-runner-ci-git-r1", "qits-system-runner-ci-daemon-r1"),
        volumes.ciCaches(true));
    assertEquals(volumes.ciCaches(), volumes.ciCaches(false));
    SlotPolicy.Mounts routed = volumes.mounts("w", true);
    assertEquals(null, routed.ciM2());
    assertEquals(null, routed.ciPnpm());
    assertEquals(null, routed.ciGoMod());
    assertEquals(volumes.ciGit(), routed.ciGit());
    assertEquals(volumes.ciDaemon(), routed.ciDaemon());
    assertEquals(volumes.m2(), routed.m2(), "the agent caches are not this ticket's");
    assertEquals(volumes.pnpm(), routed.pnpm());
    assertEquals(volumes.nodeGit(), routed.nodeGit());
    assertEquals(volumes.mounts("w"), volumes.mounts("w", false));
  }

  /** Pinned to the value before ci-daemon (qits-1809) and ci-gomod (qits-3297) existed. */
  @Test
  void theCiMountsHashIsPinnedToItsValueBeforeTheLaterCiCaches() {
    assertEquals("60f91fff36f9", volumes.mountsHash(SlotPolicy.CI, null));
  }

  @Test
  void theCiMountsHashIsTheOneBeforeTheCiDaemonCache() throws Exception {
    String before =
        String.join("\n", "ci", volumes.ciGit(), volumes.ciM2(), volumes.ciPnpm());
    byte[] digest =
        MessageDigest.getInstance("SHA-256").digest(before.getBytes(StandardCharsets.UTF_8));
    assertEquals(
        HexFormat.of().formatHex(digest, 0, 6), volumes.mountsHash(SlotPolicy.CI, null));
  }

  /**
   * qits-3003: the git routing volume is the runner's own, in every lease's mounts, and outside the
   * agent types' mounts hash — a lease running at the upgrade gains it at its next recreate rather
   * than being stopped for it.
   */
  @Test
  void theGitRoutingVolumeIsInTheMountsAndNotInTheMountsHash() throws Exception {
    assertEquals("qits-system-runner-node-git-r1", volumes.nodeGit());
    assertEquals(volumes.nodeGit(), volumes.mounts("w").nodeGit());
    String before =
        String.join("\n", "w", volumes.credential(), volumes.m2(), volumes.pnpm());
    byte[] digest =
        MessageDigest.getInstance("SHA-256").digest(before.getBytes(StandardCharsets.UTF_8));
    assertEquals(
        HexFormat.of().formatHex(digest, 0, 6), volumes.mountsHash(SlotPolicy.WORKSPACE, "w"));
  }

  @Test
  void dockersWordsForAMissingVolumeAreAbsent() {
    assertTrue(
        TargetVolumes.absent(
            "Error response from daemon: volume qits-system-runner-mirror-state-d2616b57 not"
                + " found"));
    assertTrue(TargetVolumes.absent("Error: No such volume: qits-system-runner-m2-d2616b57"));
    assertFalse(TargetVolumes.absent("Error response from daemon: volume is in use - [abc]"));
    assertFalse(TargetVolumes.absent("Error response from daemon: image not found"));
  }
}
