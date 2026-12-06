package eu.wohlben.qits.systemrunner.protocol;

import eu.wohlben.qits.runner.protocol.WireMaps;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerProtocol.Field;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The node mirror the host wants on this target (qits-3003): the {@code Ack}'s {@code nodeMirror}
 * object ({@link SystemRunnerAck#nodeMirror()}). One container serves each option that is on — git
 * (qits-3003) and container images (qits-3005) — so the object carries one boolean per option and
 * the container is wanted while either is ({@link #on()}). Off is {@code {"git": false}} ({@link
 * #OFF}); on names the mirror's image, the idp client it was commissioned ({@code node-mirror},
 * {@code qits:agent}) and the platform addresses each option reads from:
 *
 * <pre>
 *   {"git": true, "images": true,
 *    "image": "registry.qits.&lt;d&gt;/qits/qits-mirror-node:&lt;version&gt;",
 *    "clientId": "…", "clientSecret": "…", "tokenUrl": "https://idp.qits.&lt;d&gt;/idp/token",
 *    "githostUrl": "https://githost.qits.&lt;d&gt;/git", "eventsUrl": "https://events.qits.&lt;d&gt;",
 *    "projectsUrl": "https://projects.qits.&lt;d&gt;",
 *    "registryUrl": "https://registry.qits.&lt;d&gt;", "imageMirrorUrl": "https://mirror.qits.&lt;d&gt;"}
 * </pre>
 *
 * <p><b>Strictly additive</b> (qits-3005, no capability bump). {@code images} and its two urls are
 * written only while {@code images} is on, so a git-only mirror is spelled exactly as before
 * qits-3005, and an absent {@code images} reads as false, so an old host's {@code Ack} keeps
 * meaning what it meant. An images-only mirror is {@code "git": false, "images": true} with the
 * credential and the two urls; the git urls may then be absent. A runner before qits-3005 reads that
 * object as off, which is what it can do with it.
 *
 * <p>Off carries nothing else, and a decoded object with neither option on is always {@link #OFF},
 * whatever else it held. {@link #toString()} never prints the client secret: a record's own would,
 * and an {@code Ack} is the kind of thing that ends up in a log line.
 *
 * @param git whether the mirror serves git and workspaces fetch from it
 * @param images whether the mirror serves container images to the node's builder (qits-3005)
 * @param image the mirror's full image reference; null when off
 * @param clientId the commissioned client's id; null when off
 * @param clientSecret its secret; null when off
 * @param tokenUrl qits-idp's token endpoint; null when off
 * @param githostUrl githost's git base, {@code https://githost.qits.<d>/git}, no trailing slash;
 *     null when off, and possibly null while git is off
 * @param eventsUrl qits-events' public url; null when off, possibly null while git is off
 * @param projectsUrl qits-projects' public url; null when off, possibly null while git is off
 * @param registryUrl the platform registry's public url, {@code https://registry.qits.<d>}; null
 *     while images is off
 * @param imageMirrorUrl the platform image mirror's public url, {@code https://mirror.qits.<d>};
 *     null while images is off
 */
public record NodeMirror(
    boolean git,
    boolean images,
    String image,
    String clientId,
    String clientSecret,
    String tokenUrl,
    String githostUrl,
    String eventsUrl,
    String projectsUrl,
    String registryUrl,
    String imageMirrorUrl) {

  /** Off: {@code {"git": false}}. What an {@code Ack} without the key means too. */
  public static final NodeMirror OFF =
      new NodeMirror(false, false, null, null, null, null, null, null, null, null, null);

  /** Git alone, the record as it was before qits-3005: {@code images} off, no image urls. */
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
        image,
        clientId,
        clientSecret,
        tokenUrl,
        githostUrl,
        eventsUrl,
        projectsUrl,
        null,
        null);
  }

  /** Git on, images off, with everything the git mirror needs; spelled as before qits-3005. */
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

  /**
   * Each option as asked, with everything the options that are on need; what qits-system puts into
   * the {@code Ack}. {@link #OFF} when neither is on.
   */
  public static NodeMirror on(
      boolean git,
      boolean images,
      String image,
      String clientId,
      String clientSecret,
      String tokenUrl,
      String githostUrl,
      String eventsUrl,
      String projectsUrl,
      String registryUrl,
      String imageMirrorUrl) {
    if (!git && !images) {
      return OFF;
    }
    return new NodeMirror(
        git,
        images,
        image,
        clientId,
        clientSecret,
        tokenUrl,
        githostUrl,
        eventsUrl,
        projectsUrl,
        registryUrl,
        imageMirrorUrl);
  }

  /** Whether the mirror container is wanted at all: either option on. */
  public boolean on() {
    return git || images;
  }

  /**
   * The wire object: {@code {"git": false}} when off; when on, {@code git}, then {@code images}
   * only while it is on, the credential, the git urls (always while git is on, else only those
   * known), and the image urls only while images is on.
   */
  public Map<String, Object> toWire() {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put(Field.GIT, git);
    if (!on()) {
      return map;
    }
    if (images) {
      map.put(Field.IMAGES, true);
    }
    map.put(Field.IMAGE, image);
    map.put(Field.CLIENT_ID, clientId);
    map.put(Field.CLIENT_SECRET, clientSecret);
    map.put(Field.TOKEN_URL, tokenUrl);
    putGitUrl(map, Field.GITHOST_URL, githostUrl);
    putGitUrl(map, Field.EVENTS_URL, eventsUrl);
    putGitUrl(map, Field.PROJECTS_URL, projectsUrl);
    if (images) {
      map.put(Field.REGISTRY_URL, registryUrl);
      map.put(Field.IMAGE_MIRROR_URL, imageMirrorUrl);
    }
    return map;
  }

  private void putGitUrl(Map<String, Object> map, String key, String value) {
    if (git || value != null) {
      map.put(key, value);
    }
  }

  /**
   * The object read back; {@link #OFF} when neither {@code git} nor {@code images} is true, an
   * absent one counting as false.
   *
   * @throws IllegalArgumentException when {@code git}, {@code images} or a string key holds the
   *     wrong shape
   */
  public static NodeMirror of(Map<String, Object> wire) {
    boolean git = flag(wire, Field.GIT);
    boolean images = flag(wire, Field.IMAGES);
    if (!git && !images) {
      return OFF;
    }
    return on(
        git,
        images,
        WireMaps.str(wire, Field.IMAGE),
        WireMaps.str(wire, Field.CLIENT_ID),
        WireMaps.str(wire, Field.CLIENT_SECRET),
        WireMaps.str(wire, Field.TOKEN_URL),
        WireMaps.str(wire, Field.GITHOST_URL),
        WireMaps.str(wire, Field.EVENTS_URL),
        WireMaps.str(wire, Field.PROJECTS_URL),
        images ? WireMaps.str(wire, Field.REGISTRY_URL) : null,
        images ? WireMaps.str(wire, Field.IMAGE_MIRROR_URL) : null);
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
        + ", imageMirrorUrl="
        + imageMirrorUrl
        + "]";
  }
}
