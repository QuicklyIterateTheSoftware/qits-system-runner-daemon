package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The small readers qits-3601 added: docker's size format, a work volume's key, and the
 * preparer's mounts hash.
 */
class ReleaseSizesTest {

  @Test
  void dockersSizeFormatReadsAsBytes() {
    assertEquals(1024L, LeaseLauncher.bytes("1024"));
    assertEquals(1024L, LeaseLauncher.bytes("1024b"));
    assertEquals(2048L, LeaseLauncher.bytes("2k"));
    assertEquals(4000L << 20, LeaseLauncher.bytes("4000m"));
    assertEquals(1L << 30, LeaseLauncher.bytes(" 1G "));
    assertNull(LeaseLauncher.bytes(null));
    assertNull(LeaseLauncher.bytes(""));
    assertNull(LeaseLauncher.bytes("m"));
    assertNull(LeaseLauncher.bytes("0m"));
    assertNull(LeaseLauncher.bytes("-1g"));
    assertNull(LeaseLauncher.bytes("1t"));
    assertNull(LeaseLauncher.bytes(Long.MAX_VALUE + "g"));
  }

  @Test
  void aWorkVolumesKeyIsReadBackFromItsName() {
    TargetNames names = new TargetNames(SystemRunnerIdentity.IDENTITY, "r1");
    assertEquals(Optional.of("rel-qrels-rr-1"), names.workKeyOf(names.workVolume("rel-qrels-rr-1")));
    assertEquals(Optional.empty(), names.workKeyOf("qits-system-runner-work-ws-1-ffffffff"));
    assertEquals(Optional.empty(), names.workKeyOf(null));
  }

  @Test
  void thePreparersMountsHashIsItsOwn() {
    TargetVolumes volumes =
        new TargetVolumes(SystemRunnerIdentity.IDENTITY, "r1", ExternalVolumes.NONE);
    String preparer = volumes.mountsHash(SlotPolicy.PREPARER, "qits-system-runner-release-work-r1");
    assertNotEquals(volumes.mountsHash(SlotPolicy.RELEASE, "qits-system-runner-release-work-r1"), preparer);
    assertNotEquals(volumes.mountsHash(SlotPolicy.PREPARER, null), preparer);
  }
}
