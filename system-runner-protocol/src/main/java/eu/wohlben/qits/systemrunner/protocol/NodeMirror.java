package eu.wohlben.qits.systemrunner.protocol;

import eu.wohlben.qits.runner.protocol.WireMaps;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerProtocol.Field;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The node mirror the host wants on this target (qits-3003, qits-3004): the {@code Ack}'s {@code
 * nodeMirror} object ({@link SystemRunnerAck#nodeMirror()}). It has three options, {@code git}
 * (the node's git mirror, qits-3003), {@code artifacts} (its artifacts cache, qits-3004) and {@code
 * images} (its container image cache for the node's builder, qits-3005), served by one container.
 * All off is {@code {"git": false}} ({@link #OFF}); any on names the mirror's image, the idp client
 * it was commissioned ({@code node-mirror}, {@code qits:agent}) and the platform addresses it reads
 * from:
 *
 * <pre>
 *   {"git": true, "artifacts": true, "images": true,
 *    "image": "registry.qits.&lt;d&gt;/qits/qits-mirror-node:&lt;version&gt;",
 *    "clientId": "…", "clientSecret": "…", "tokenUrl": "https://idp.qits.&lt;d&gt;/idp/token",
 *    "githostUrl": "https://githost.qits.&lt;d&gt;/git", "eventsUrl": "https://events.qits.&lt;d&gt;",
 *    "projectsUrl": "https://projects.qits.&lt;d&gt;",
 *    "registryUrl": "https://registry.qits.&lt;d&gt;", "mirrorUrl": "https://mirror.qits.&lt;d&gt;",
 *    "imageMirrorUrl": "https://mirror.qits.&lt;d&gt;", "goModulePrefix": "qits.&lt;d&gt;"}
 * </pre>
 *
 * <p>Strictly additive (qits-3004): {@code artifacts}, {@code registryUrl} and {@code mirrorUrl}
 * are left out while false or null, so a git-only object keeps the exact spelling it had before,
 * and a decoder reads a missing {@code artifacts} as false. An artifacts-only object is {@code
 * {"git": false, "artifacts": true, …}}: a runner before qits-3004 reads {@code git: false} and
 * runs nothing, which is what it did before.
 *
 * <p>{@code images} and {@code imageMirrorUrl} (qits-3005) are additive the same way: left out
 * while false or null, an absent {@code images} read as false, an images-only object {@code {"git":
 * false, "images": true, …}} with the git addresses possibly absent. {@code registryUrl} is shared:
 * the host sends it while artifacts or images is on.
 *
 * <p>{@code goModulePrefix} (qits-3357) is additive the same way: left out while null, an absent
 * one read as null. A runner before it ignores the key, as a decoder reads only the keys it knows;
 * a runner after it, talking to a host before it, gets null and leaves the mirror's variable unset.
 *
 * <p>All off carries nothing else, and a decoded off is always {@link #OFF}, whatever else the
 * object held. {@link #toString()} never prints the client secret: a record's own would, and an
 * {@code Ack} is the kind of thing that ends up in a log line.
 *
 * @param git whether the mirror serves git and workspaces fetch from it
 * @param artifacts whether the mirror caches artifacts and the node's leases resolve through it
 * @param images whether the mirror caches container images and the node's builder pulls through it
 *     (qits-3005)
 * @param image the mirror's full image reference; null when off
 * @param clientId the commissioned client's id; null when off
 * @param clientSecret its secret; null when off
 * @param tokenUrl qits-idp's token endpoint; null when off
 * @param githostUrl githost's git base, {@code https://githost.qits.<d>/git}, no trailing slash;
 *     null when off
 * @param eventsUrl qits-events' public url; null when off
 * @param projectsUrl qits-projects' public url; null when off
 * @param registryUrl qits-artifacts' public registry base, {@code https://registry.qits.<d>},
 *     shared by the artifacts and image parts; null when unknown or both are off
 * @param mirrorUrl qits-mirror's public base, {@code https://mirror.qits.<d>}; null when unknown
 *     or off
 * @param imageMirrorUrl qits-mirror's public base for the image part (qits-3005), {@code
 *     https://mirror.qits.<d>}; null when unknown or images is off
 * @param goModulePrefix the platform's Go module prefix (qits-3357), {@code qits.<d>}, which the
 *     mirror answers hosted Go lookups for other modules without the platform by; null when
 *     unknown or artifacts is off
 */
public record NodeMirror(
    boolean git,
    boolean artifacts,
    boolean images,
    String image,
    String clientId,
    String clientSecret,
    String tokenUrl,
    String githostUrl,
    String eventsUrl,
    String projectsUrl,
    String registryUrl,
    String mirrorUrl,
    String imageMirrorUrl,
    String goModulePrefix) {

  /** Off: {@code {"git": false}}. What an {@code Ack} without the key means too. */
  public static final NodeMirror OFF =
      new NodeMirror(
          false, false, false, null, null, null, null, null, null, null, null, null, null, null);

  /** Every option and address, without a Go module prefix: the object before qits-3357. */
  public NodeMirror(
      boolean git,
      boolean artifacts,
      boolean images,
      String image,
      String clientId,
      String clientSecret,
      String tokenUrl,
      String githostUrl,
      String eventsUrl,
      String projectsUrl,
      String registryUrl,
      String mirrorUrl,
      String imageMirrorUrl) {
    this(
        git,
        artifacts,
        images,
        image,
        clientId,
        clientSecret,
        tokenUrl,
        githostUrl,
        eventsUrl,
        projectsUrl,
        registryUrl,
        mirrorUrl,
        imageMirrorUrl,
        null);
  }

  /** Git alone, as before qits-3004: no artifacts, no images, no registry or mirror url. */
  public NodeMirror(
      boolean git,
      String image,
      String clientId,
      String clientSecret,
      String tokenUrl,
      String githostUrl,
      String eventsUrl,
      String projectsUrl) {
    this(
        git,
        false,
        false,
        image,
        clientId,
        clientSecret,
        tokenUrl,
        githostUrl,
        eventsUrl,
        projectsUrl,
        null,
        null,
        null,
        null);
  }

  /** Git on, artifacts off, with everything the mirror needs; the object before qits-3004. */
  public static NodeMirror on(
      String image,
      String clientId,
      String clientSecret,
      String tokenUrl,
      String githostUrl,
      String eventsUrl,
      String projectsUrl) {
    return new NodeMirror(
        true, image, clientId, clientSecret, tokenUrl, githostUrl, eventsUrl, projectsUrl);
  }

  /** Whether the mirror runs at all: any option on. */
  public boolean any() {
    return git || artifacts || images;
  }

  /**
   * The wire object: {@code {"git": false}} when both options are off, else every key in the order
   * above — {@code artifacts}, {@code images}, {@code registryUrl}, {@code mirrorUrl}, {@code
   * imageMirrorUrl} and {@code goModulePrefix} only when true or set.
   */
  public Map<String, Object> toWire() {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put(Field.GIT, git);
    if (!any()) {
      return map;
    }
    if (artifacts) {
      map.put(Field.ARTIFACTS, true);
    }
    if (images) {
      map.put(Field.IMAGES, true);
    }
    map.put(Field.IMAGE, image);
    map.put(Field.CLIENT_ID, clientId);
    map.put(Field.CLIENT_SECRET, clientSecret);
    map.put(Field.TOKEN_URL, tokenUrl);
    map.put(Field.GITHOST_URL, githostUrl);
    map.put(Field.EVENTS_URL, eventsUrl);
    map.put(Field.PROJECTS_URL, projectsUrl);
    if (registryUrl != null) {
      map.put(Field.REGISTRY_URL, registryUrl);
    }
    if (mirrorUrl != null) {
      map.put(Field.MIRROR_URL, mirrorUrl);
    }
    if (imageMirrorUrl != null) {
      map.put(Field.IMAGE_MIRROR_URL, imageMirrorUrl);
    }
    if (goModulePrefix != null) {
      map.put(Field.GO_MODULE_PREFIX, goModulePrefix);
    }
    return map;
  }

  /**
   * The object read back; {@link #OFF} when {@code git}, {@code artifacts} and {@code images} are
   * all false or absent.
   *
   * @throws IllegalArgumentException when {@code git}, {@code artifacts}, {@code images} or a
   *     string key holds the wrong shape
   */
  public static NodeMirror of(Map<String, Object> wire) {
    boolean git = flag(wire, Field.GIT);
    boolean artifacts = flag(wire, Field.ARTIFACTS);
    boolean images = flag(wire, Field.IMAGES);
    if (!git && !artifacts && !images) {
      return OFF;
    }
    return new NodeMirror(
        git,
        artifacts,
        images,
        WireMaps.str(wire, Field.IMAGE),
        WireMaps.str(wire, Field.CLIENT_ID),
        WireMaps.str(wire, Field.CLIENT_SECRET),
        WireMaps.str(wire, Field.TOKEN_URL),
        WireMaps.str(wire, Field.GITHOST_URL),
        WireMaps.str(wire, Field.EVENTS_URL),
        WireMaps.str(wire, Field.PROJECTS_URL),
        WireMaps.str(wire, Field.REGISTRY_URL),
        WireMaps.str(wire, Field.MIRROR_URL),
        WireMaps.str(wire, Field.IMAGE_MIRROR_URL),
        WireMaps.str(wire, Field.GO_MODULE_PREFIX));
  }

  private static boolean flag(Map<String, Object> wire, String key) {
    Object value = wire.get(key);
    if (value != null && !(value instanceof Boolean)) {
      throw new IllegalArgumentException(
          Field.NODE_MIRROR + "." + key + " is not a boolean: " + value);
    }
    return Boolean.TRUE.equals(value);
  }

  /** Every field but the secret, which reads {@code ***} when there is one. */
  @Override
  public String toString() {
    return "NodeMirror[git="
        + git
        + ", artifacts="
        + artifacts
        + ", images="
        + images
        + ", image="
        + image
        + ", clientId="
        + clientId
        + ", clientSecret="
        + (clientSecret == null ? null : "***")
        + ", tokenUrl="
        + tokenUrl
        + ", githostUrl="
        + githostUrl
        + ", eventsUrl="
        + eventsUrl
        + ", projectsUrl="
        + projectsUrl
        + ", registryUrl="
        + registryUrl
        + ", mirrorUrl="
        + mirrorUrl
        + ", imageMirrorUrl="
        + imageMirrorUrl
        + ", goModulePrefix="
        + goModulePrefix
        + "]";
  }
}
