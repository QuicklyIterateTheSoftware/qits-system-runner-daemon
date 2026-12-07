package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * The CI cache added by qits-1809 (ci-daemon) is mounted into every new CI lease, and the
 * dependency caches dropped by qits-3419 and qits-3463 are not; neither changes the CI mounts hash:
 * a CI container still running when the runner is upgraded must read as current, not be stopped
 * and recreated mid-run.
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

  /**
   * qits-3419, qits-3463: a CI lease is given, and makes, only ci-git and ci-daemon on every target;
   * ci-m2, ci-pnpm and ci-gomod are the old dependency caches the runner removes.
   */
  @Test
  void noCiDependencyCacheIsMountedOrMade() {
    assertEquals(
        java.util.List.of(
            "qits-system-runner-ci-m2-r1",
            "qits-system-runner-ci-pnpm-r1",
            "qits-system-runner-ci-gomod-r1"),
        volumes.ciDependencyCaches());
    assertEquals(
        java.util.List.of("qits-system-runner-ci-git-r1", "qits-system-runner-ci-daemon-r1"),
        volumes.ciCaches());
    SlotPolicy.Mounts mounts = volumes.mounts("w");
    assertEquals(volumes.ciGit(), mounts.ciGit());
    assertEquals(volumes.ciDaemon(), mounts.ciDaemon());
    assertEquals(volumes.m2(), mounts.m2(), "the agent caches are not this ticket's");
    assertEquals(volumes.pnpm(), mounts.pnpm());
    assertEquals(volumes.nodeGit(), mounts.nodeGit());
    for (String old : volumes.ciDependencyCaches()) {
      assertFalse(volumes.owned().contains(old), "never an agent type's node volume");
    }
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
