package eu.wohlben.qits.systemrunner.protocol;

import eu.wohlben.qits.runner.protocol.WireMaps;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerProtocol.Field;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The node mirror the host wants on this target (qits-3003): the {@code Ack}'s {@code nodeMirror}
 * object ({@link SystemRunnerAck#nodeMirror()}). Off is {@code {"git": false}} ({@link #OFF}); on
 * names the mirror's image, the idp client it was commissioned ({@code node-mirror}, {@code
 * qits:agent}) and the platform addresses it reads from:
 *
 * <pre>
 *   {"git": true, "image": "registry.qits.&lt;d&gt;/qits/qits-mirror-node:&lt;version&gt;",
 *    "clientId": "…", "clientSecret": "…", "tokenUrl": "https://idp.qits.&lt;d&gt;/idp/token",
 *    "githostUrl": "https://githost.qits.&lt;d&gt;/git", "eventsUrl": "https://events.qits.&lt;d&gt;",
 *    "projectsUrl": "https://projects.qits.&lt;d&gt;"}
 * </pre>
 *
 * <p>Off carries nothing else, and a decoded off is always {@link #OFF}, whatever else the object
 * held. {@link #toString()} never prints the client secret: a record's own would, and an {@code
 * Ack} is the kind of thing that ends up in a log line.
 *
 * @param git whether the mirror runs and workspaces fetch from it
 * @param image the mirror's full image reference; null when off
 * @param clientId the commissioned client's id; null when off
 * @param clientSecret its secret; null when off
 * @param tokenUrl qits-idp's token endpoint; null when off
 * @param githostUrl githost's git base, {@code https://githost.qits.<d>/git}, no trailing slash;
 *     null when off
 * @param eventsUrl qits-events' public url; null when off
 * @param projectsUrl qits-projects' public url; null when off
 */
public record NodeMirror(
    boolean git,
    String image,
    String clientId,
    String clientSecret,
    String tokenUrl,
    String githostUrl,
    String eventsUrl,
    String projectsUrl) {

  /** Off: {@code {"git": false}}. What an {@code Ack} without the key means too. */
  public static final NodeMirror OFF = new NodeMirror(false, null, null, null, null, null, null, null);

  /** On, with everything the mirror needs; what qits-system puts into the {@code Ack}. */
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

  /** The wire object: {@code {"git": false}} when off, every key in the order above when on. */
  public Map<String, Object> toWire() {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put(Field.GIT, git);
    if (!git) {
      return map;
    }
    map.put(Field.IMAGE, image);
    map.put(Field.CLIENT_ID, clientId);
    map.put(Field.CLIENT_SECRET, clientSecret);
    map.put(Field.TOKEN_URL, tokenUrl);
    map.put(Field.GITHOST_URL, githostUrl);
    map.put(Field.EVENTS_URL, eventsUrl);
    map.put(Field.PROJECTS_URL, projectsUrl);
    return map;
  }

  /**
   * The object read back; {@link #OFF} when {@code git} is false or absent.
   *
   * @throws IllegalArgumentException when {@code git} or a string key holds the wrong shape
   */
  public static NodeMirror of(Map<String, Object> wire) {
    Object git = wire.get(Field.GIT);
    if (git != null && !(git instanceof Boolean)) {
      throw new IllegalArgumentException(
          Field.NODE_MIRROR + "." + Field.GIT + " is not a boolean: " + git);
    }
    if (!Boolean.TRUE.equals(git)) {
      return OFF;
    }
    return on(
        WireMaps.str(wire, Field.IMAGE),
        WireMaps.str(wire, Field.CLIENT_ID),
        WireMaps.str(wire, Field.CLIENT_SECRET),
        WireMaps.str(wire, Field.TOKEN_URL),
        WireMaps.str(wire, Field.GITHOST_URL),
        WireMaps.str(wire, Field.EVENTS_URL),
        WireMaps.str(wire, Field.PROJECTS_URL));
  }

  /** Every field but the secret, which reads {@code ***} when there is one. */
  @Override
  public String toString() {
    return "NodeMirror[git="
        + git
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
        + "]";
  }
}
