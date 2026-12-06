package eu.wohlben.qits.systemrunner.protocol;

import eu.wohlben.qits.runner.protocol.WireMaps;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerProtocol.Field;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The reset the host asks of each node mirror option (qits-3021): the {@code Ack}'s {@code
 * nodeMirrorResets} object ({@link SystemRunnerAck#nodeMirrorResets()}), {@code {"git":
 * <generation>, "artifacts": <generation>, "images": <generation>}}.
 *
 * <p>A reset is pulled, not pushed: the node may be offline when an operator asks for one, so the
 * host keeps a generation per option on the target's row, raises it on each ask and puts it into
 * every {@code Ack}. The runner resets an option whose generation is newer than the one it last
 * applied — it drops the option's cache (for git, the mirror container and its state volume; for
 * artifacts, the mirror container and its artifacts volume; for images, the mirror container and
 * its image cache volume) and,
 * while the option is on, starts it again from nothing — and remembers what it applied outside the
 * cache it deletes. Asked whether the option is on or off.
 *
 * <p>Strictly additive: a host leaves the key out while no reset was ever asked, so every {@code
 * Ack} before the first reset keeps its spelling, and a runner before qits-3021 ignores it. One key
 * per option as the artifacts (qits-3004) and image (qits-3005) options land; {@code artifacts}
 * and {@code images} are each left out while their generation is 0, so every object before them
 * keeps its spelling, and an absent option reads as 0. {@code git} keeps the spelling it has always had: always written.
 *
 * @param git the git mirror's reset generation; 0 while none was asked, never negative
 * @param artifacts the artifacts cache's reset generation (qits-3004); 0 while none was asked,
 *     never negative
 * @param images the image cache's reset generation (qits-3005); 0 while none was asked, never
 *     negative
 */
public record NodeMirrorResets(long git, long artifacts, long images) {

  /** No reset ever asked: what an {@code Ack} without the key means. */
  public static final NodeMirrorResets NONE = new NodeMirrorResets(0, 0, 0);

  public NodeMirrorResets {
    if (git < 0) {
      throw new IllegalArgumentException(
          Field.NODE_MIRROR_RESETS + "." + Field.GIT + " is negative: " + git);
    }
    if (artifacts < 0) {
      throw new IllegalArgumentException(
          Field.NODE_MIRROR_RESETS + "." + Field.ARTIFACTS + " is negative: " + artifacts);
    }
    if (images < 0) {
      throw new IllegalArgumentException(
          Field.NODE_MIRROR_RESETS + "." + Field.IMAGES + " is negative: " + images);
    }
  }

  /** The git generation alone, as before qits-3004. */
  public NodeMirrorResets(long git) {
    this(git, 0, 0);
  }

  /** Git and artifacts, as before qits-3005: no images reset asked. */
  public NodeMirrorResets(long git, long artifacts) {
    this(git, artifacts, 0);
  }

  /**
   * The wire object: every option's generation, in a fixed order; {@code artifacts} and {@code
   * images} only above 0.
   */
  public Map<String, Object> toWire() {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put(Field.GIT, git);
    if (artifacts > 0) {
      map.put(Field.ARTIFACTS, artifacts);
    }
    if (images > 0) {
      map.put(Field.IMAGES, images);
    }
    return map;
  }

  /**
   * The object read back; an absent option is 0.
   *
   * @throws IllegalArgumentException when an option holds anything but a whole, non-negative number
   */
  public static NodeMirrorResets of(Map<String, Object> wire) {
    return new NodeMirrorResets(
        generation(wire, Field.GIT),
        generation(wire, Field.ARTIFACTS),
        generation(wire, Field.IMAGES));
  }

  private static long generation(Map<String, Object> wire, String key) {
    Number number = WireMaps.number(wire, key);
    if (number == null) {
      return 0;
    }
    if (number instanceof Double || number instanceof Float) {
      if (number.doubleValue() != Math.rint(number.doubleValue())) {
        throw new IllegalArgumentException(
            Field.NODE_MIRROR_RESETS + "." + key + " is not a whole number: " + number);
      }
    }
    return number.longValue();
  }
}
