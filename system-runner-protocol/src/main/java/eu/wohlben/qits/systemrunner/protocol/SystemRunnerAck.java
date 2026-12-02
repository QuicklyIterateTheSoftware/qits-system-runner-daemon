package eu.wohlben.qits.systemrunner.protocol;

import eu.wohlben.qits.runner.protocol.Ack;
import eu.wohlben.qits.runner.protocol.WireMaps;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerProtocol.Field;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The target runner's keys in the host's {@link Ack} — its {@link Ack#extensions()}: {@code
 * slotImages{ci, workspace, desk, agent}}, {@code probeImage}, {@code registryMirrors} and {@code
 * nodeMirror} (qits-3003). The host writes them with {@link #extensions()}, the runner reads them
 * with {@link #of(Ack)}; one spelling, here.
 *
 * <p>{@code nodeMirror} is strictly additive, no capability bump: a runner before it ignores the
 * key, and an {@code Ack} without it (a host before it) reads as null, which the runner takes as
 * off ({@link #nodeMirrorOrOff()}). A host puts it in with the four-argument constructor; the
 * three-argument one leaves it out, spelling the {@code Ack} exactly as before.
 *
 * @param slotImages each slot type's image prefix; never null when decoded ({@link SlotImages#NONE})
 * @param probeImage the pinned workspace image the login probe runs, or null
 * @param registryMirrors {@code from → to} registry mirrors for the build plane; null when the host
 *     sent none, which is not the same as an empty map
 * @param nodeMirror the node mirror the host wants ({@link NodeMirror#OFF} or {@link
 *     NodeMirror#on}); null when the host sent none, which means off
 */
public record SystemRunnerAck(
    SlotImages slotImages,
    String probeImage,
    Map<String, String> registryMirrors,
    NodeMirror nodeMirror) {

  public SystemRunnerAck {
    slotImages = slotImages == null ? SlotImages.NONE : slotImages;
  }

  /** Without a node mirror: the {@code Ack} as a host before qits-3003 spells it. */
  public SystemRunnerAck(
      SlotImages slotImages, String probeImage, Map<String, String> registryMirrors) {
    this(slotImages, probeImage, registryMirrors, null);
  }

  /** {@link #nodeMirror()}, with "the host sent none" read as {@link NodeMirror#OFF}. */
  public NodeMirror nodeMirrorOrOff() {
    return nodeMirror == null ? NodeMirror.OFF : nodeMirror;
  }

  /** The keys as the host puts them into {@code new Ack(capability, slots, adopted, extensions)}. */
  public Map<String, Object> extensions() {
    Map<String, Object> map = new LinkedHashMap<>();
    Map<String, Object> images = new LinkedHashMap<>();
    images.put(Field.CI, slotImages.ci());
    images.put(Field.WORKSPACE, slotImages.workspace());
    images.put(Field.DESK, slotImages.desk());
    // strictly additive (qits-2519): absent rather than null when unknown, so an Ack without an
    // agent prefix keeps the spelling every runner before it read
    if (slotImages.agent() != null) {
      images.put(Field.AGENT, slotImages.agent());
    }
    map.put(Field.SLOT_IMAGES, images);
    map.put(Field.PROBE_IMAGE, probeImage);
    map.put(Field.REGISTRY_MIRRORS, registryMirrors == null ? null : new LinkedHashMap<>(registryMirrors));
    // qits-3003, additive: absent rather than null when the host names none
    if (nodeMirror != null) {
      map.put(Field.NODE_MIRROR, nodeMirror.toWire());
    }
    return map;
  }

  /**
   * The keys out of {@code ack}; every absent one is null (or {@link SlotImages#NONE}) — {@code
   * nodeMirror} too, which means off.
   */
  public static SystemRunnerAck of(Ack ack) {
    return of(ack.extensions());
  }

  /**
   * The keys out of an {@code Ack}'s extension map.
   *
   * @throws IllegalArgumentException when a key holds the wrong shape
   */
  public static SystemRunnerAck of(Map<String, Object> extensions) {
    Map<String, Object> images = WireMaps.object(extensions, Field.SLOT_IMAGES);
    SlotImages slotImages =
        images == null
            ? SlotImages.NONE
            : new SlotImages(
                WireMaps.str(images, Field.CI),
                WireMaps.str(images, Field.WORKSPACE),
                WireMaps.str(images, Field.DESK),
                WireMaps.str(images, Field.AGENT));
    Map<String, Object> mirror = WireMaps.object(extensions, Field.NODE_MIRROR);
    return new SystemRunnerAck(
        slotImages,
        WireMaps.str(extensions, Field.PROBE_IMAGE),
        WireMaps.nullableStringMap(extensions, Field.REGISTRY_MIRRORS),
        mirror == null ? null : NodeMirror.of(mirror));
  }
}
