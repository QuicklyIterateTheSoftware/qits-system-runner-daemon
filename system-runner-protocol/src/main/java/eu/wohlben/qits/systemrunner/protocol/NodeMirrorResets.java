package eu.wohlben.qits.systemrunner.protocol;

import eu.wohlben.qits.runner.protocol.WireMaps;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerProtocol.Field;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The reset the host asks of each node mirror option (qits-3021): the {@code Ack}'s {@code
 * nodeMirrorResets} object ({@link SystemRunnerAck#nodeMirrorResets()}), {@code {"git":
 * <generation>, "images": <generation>}}.
 *
 * <p>A reset is pulled, not pushed: the node may be offline when an operator asks for one, so the
 * host keeps a generation per option on the target's row, raises it on each ask and puts it into
 * every {@code Ack}. The runner resets an option whose generation is newer than the one it last
 * applied — it drops the option's cache (the mirror container and that option's own state volume:
 * for git the git state, for images the image cache, never the other option's) and,
 * while the option is on, starts it again from nothing — and remembers what it applied outside the
 * cache it deletes. Asked whether the option is on or off.
 *
 * <p>Strictly additive: a host leaves the key out while no reset was ever asked, so every {@code
 * Ack} before the first reset keeps its spelling, and a runner before qits-3021 ignores it. One key
 * per option as the options land: {@code images} with qits-3005, additive the same way — an absent
 * key is 0, so an old host's object (and the runner's own record of it) reads as no images reset,
 * and a runner before qits-3005 ignores the key.
 *
 * @param git the git mirror's reset generation; 0 while none was asked, never negative
 * @param images the image cache's reset generation (qits-3005); 0 while none was asked, never
 *     negative
 */
public record NodeMirrorResets(long git, long images) {

  /** No reset ever asked: what an {@code Ack} without the key means. */
  public static final NodeMirrorResets NONE = new NodeMirrorResets(0, 0);

  public NodeMirrorResets {
    if (git < 0) {
      throw new IllegalArgumentException(
          Field.NODE_MIRROR_RESETS + "." + Field.GIT + " is negative: " + git);
    }
    if (images < 0) {
      throw new IllegalArgumentException(
          Field.NODE_MIRROR_RESETS + "." + Field.IMAGES + " is negative: " + images);
    }
  }

  /** Git alone, the record as it was before qits-3005: no images reset asked. */
  public NodeMirrorResets(long git) {
    this(git, 0);
  }

  /**
   * The wire object: every option's generation, in a fixed order — {@code images} only once one was
   * asked, so the object is spelled as before qits-3005 until then.
   */
  public Map<String, Object> toWire() {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put(Field.GIT, git);
    if (images != 0) {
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
    return new NodeMirrorResets(generation(wire, Field.GIT), generation(wire, Field.IMAGES));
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
