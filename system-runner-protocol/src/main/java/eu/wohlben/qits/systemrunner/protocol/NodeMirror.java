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
 * <p>Both qits-3145 keys are optional and sent only when set, so an object without them is spelled
 * and read exactly as before, and a runner before them ignores them. Remove with the toggles
 * (qits-3168).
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
 * @param upstreamUrl the git base the mirror reads from instead of {@code githostUrl}, which leases
 *     then also read through the mirror (qits-3145: the Go githost while {@code
 *     githost-go-ci-reads} is on); null = {@code githostUrl}, as before
 * @param pushUrl the git base pushes went to (qits-3145). Still parsed for compatibility, but
 *     ignored since qits-3220: the runner never redirects pushes, and qits-system no longer sends it
 */
public record NodeMirror(
    boolean git,
    String image,
    String clientId,
    String clientSecret,
    String tokenUrl,
    String githostUrl,
    String eventsUrl,
    String projectsUrl,
    String upstreamUrl,
    String pushUrl) {

  /** Without the qits-3145 keys: the object as before them. */
  public NodeMirror(
      boolean git,
      String image,
      String clientId,
      String clientSecret,
      String tokenUrl,
      String githostUrl,
      String eventsUrl,
      String projectsUrl) {
    this(git, image, clientId, clientSecret, tokenUrl, githostUrl, eventsUrl, projectsUrl, null, null);
  }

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

  /** This one with the qits-3145 keys; each null leaves its key out. Off stays {@link #OFF}. */
  public NodeMirror withGithost(String upstreamUrl, String pushUrl) {
    if (!git) {
      return OFF;
    }
    return new NodeMirror(
        true,
        image,
        clientId,
        clientSecret,
        tokenUrl,
        githostUrl,
        eventsUrl,
        projectsUrl,
        upstreamUrl,
        pushUrl);
  }

  /** The mirror's upstream: {@code upstreamUrl}, else {@code githostUrl}. */
  public String upstreamOrGithost() {
    return upstreamUrl == null ? githostUrl : upstreamUrl;
  }

  /** Where pushes go: {@code pushUrl}, else {@code githostUrl}. */
  public String pushOrGithost() {
    return pushUrl == null ? githostUrl : pushUrl;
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
    // qits-3145, additive: absent rather than null while the toggle is off
    if (upstreamUrl != null) {
      map.put(Field.UPSTREAM_URL, upstreamUrl);
    }
    if (pushUrl != null) {
      map.put(Field.PUSH_URL, pushUrl);
    }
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
            WireMaps.str(wire, Field.PROJECTS_URL))
        .withGithost(
            WireMaps.str(wire, Field.UPSTREAM_URL), WireMaps.str(wire, Field.PUSH_URL));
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
        + (upstreamUrl == null ? "" : ", upstreamUrl=" + upstreamUrl)
        + (pushUrl == null ? "" : ", pushUrl=" + pushUrl)
        + "]";
  }
}
