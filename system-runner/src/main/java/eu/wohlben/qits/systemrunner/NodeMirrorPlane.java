package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.containers.driver.docker.DockerArgv;
import eu.wohlben.qits.containers.driver.docker.HostRunArgv;
import eu.wohlben.qits.containers.driver.docker.SwarmArgv;
import eu.wohlben.qits.containers.driver.spec.ContainerSpec;
import eu.wohlben.qits.containers.driver.spec.HostRunSpec;
import eu.wohlben.qits.containers.driver.spec.LabelNamespace;
import eu.wohlben.qits.containers.driver.spec.LifecyclePolicy;
import eu.wohlben.qits.containers.driver.spec.VolumeSpec;
import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import eu.wohlben.qits.runner.toolkit.RunnerIdentity;
import eu.wohlben.qits.runner.toolkit.SelfContainer;
import eu.wohlben.qits.runner.toolkit.TeardownItem;
import eu.wohlben.qits.systemrunner.protocol.NodeMirror;
import eu.wohlben.qits.systemrunner.protocol.NodeMirrorResets;
import io.vertx.core.json.JsonObject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;

/**
 * The node's git mirror and the routing file that points the node's leases at it (qits-3003).
 *
 * <p><b>The mirror</b> is one container the {@code Ack}'s {@code nodeMirror} asks for, modelled on
 * {@link BuildPlane}'s builder:
 *
 * <ul>
 *   <li>container {@code qits-system-runner-mirror-<id8>}, {@code --restart unless-stopped}, under
 *       {@value #MEMORY_BYTES} bytes of memory, its image the {@code Ack}'s;
 *   <li>{@code --network host}, listening only on the lease network's gateway address ({@code
 *       QITS_MIRROR_NODE_BIND_ADDRESS}, read from {@code docker network inspect}) at port {@value
 *       #PORT}. Not on the lease network itself: that bridge has {@code enable_icc=false}
 *       (qits-2269), which drops traffic between two containers on it, while a container reaching
 *       its own bridge's gateway is traffic to the host. So no alias and no {@code --dns}: the
 *       mirror resolves with the host's resolver, and nothing off the node can reach it unless the
 *       node routes to that bridge;
 *   <li>state volume {@code qits-system-runner-mirror-state-<id8>} at {@value #DATA_DIR}, which
 *       outlives every replacement and the option going off — only a reset (below) and the
 *       decommission remove it;
 *   <li>ownership is the stamp label {@code qits.system.runner.mirror}, never the owner label,
 *       which the toolkit's reconcile removes every non-lease container by. The stamp hashes the
 *       image, the environment — the client secret only as its own SHA-256, so the label never
 *       carries it, the bind address and the port with it — the network, the memory cap and the
 *       state volume: a change to any, a moved gateway included, replaces the container. A container under the name
 *       without the label is somebody else's and is left alone.
 * </ul>
 *
 * <p>Off ({@code git: false}, or an {@code Ack} without the key) stops and removes the container;
 * the state volume stays, so turning the option on again does not clone the estate again.
 *
 * <p><b>A reset</b> (qits-3021) drops that cache on demand, whether the option is on or off: to
 * free the disk after turning it off, or to make a broken or stale cache clone afresh. It is pulled,
 * not pushed — the node may be offline when it is asked — so the {@code Ack}'s {@code
 * nodeMirrorResets.git} carries a generation the host raises on each ask, and the plane resets when
 * it sees one newer than the one it last applied. In order, each step only after the one before it
 * succeeded: the routing file is emptied (so every lease reads from githost before the mirror goes
 * away), the mirror container is stopped and removed, the state volume is removed (absent counts as
 * removed), and the generation is recorded. Anything that fails records nothing and is tried again
 * at the next look; a container of somebody else's under the name refuses the reset the same way.
 * The ordinary reconcile follows at once: with the option on it creates a fresh state volume and
 * container, which clones from nothing, and the routing comes back only once that mirror is healthy
 * and reachable — the state before a first start. The routing volume is never removed: running
 * leases mount it. What was applied is kept in {@value #RESETS_FILE} in the runner's own state
 * directory, never in the volume it deletes, so a restart, an upgrade or a reinstall does not reset
 * again; an absent record is generation 0, so a reset asked before the runner understood resets is
 * applied once it does, and a record that cannot be read counts as 0 too — a rebuilt cache is
 * cheaper than a reset that never happens.
 *
 * <p><b>The routing file</b> is {@code gitconfig} in the node volume {@code
 * qits-system-runner-node-git-<id8>}, which every WORKSPACE, DESK and AGENT lease mounts at {@code
 * /run/qits-node} ({@link SlotPolicy}) and the workspace image's {@code /etc/qits-gitconfig}
 * includes. It holds {@link #routing(String, String)} — reads through {@code
 * http://<gateway>:47380/git/}, pushes where the container points them — only while the option is on, the mirror
 * container's own health check says {@code healthy} <b>and</b> a probe from the lease network
 * reached it ({@link #reachable}: a {@code docker run --rm --network <lease network>} of the
 * runner's own image, busybox {@code wget} of {@code /ready}, kept per stamp and gateway and asked
 * again after the mirror was unhealthy or replaced); otherwise it is empty, so a mirror that dies or is not ready yet sends every fetch back to
 * githost within one look. It is written only when what it should hold differs from what this
 * process last wrote (and once after the start), by one short {@code docker run --rm} of the
 * runner's own image ({@link #ownImage}), never a long-running helper: a temp file, {@code chmod
 * 0644}, a rename. The volume's root stays root's, {@code 0755}, so a lease's user (never root,
 * {@link SlotPolicy#root}) can read the file and cannot write it.
 *
 * <p>Every call goes through {@link RunnerDocker} under its deadline; the pull under its pull
 * deadline. {@link #converge} is synchronized: the domain runs it on one thread of its own, never
 * under the converge lock, because a cold pull of the mirror image must not hold up a lease.
 */
final class NodeMirrorPlane {

  private static final Logger LOG = Logger.getLogger(NodeMirrorPlane.class);

  /** The mirror container's purpose in {@code <namePrefix>-<purpose>-<id8>}. */
  static final String MIRROR = "mirror";

  /** The mirror's state volume's purpose. */
  static final String STATE = "mirror-state";

  /** The routing volume's purpose: {@code qits-system-runner-node-git-<id8>}. */
  static final String NODE_GIT = "node-git";

  /** The routing file writer's purpose: a {@code --rm} container, gone after each write. */
  static final String WRITER = "node-git-write";

  /** The stamp label's suffix: {@code qits.system.runner.mirror}. */
  static final String STAMP_LABEL_SUFFIX = "mirror";

  /** The reachability probe's purpose: a {@code --rm} container on the lease network. */
  static final String PROBE = "mirror-probe";

  /** What the runner last reset, in its state directory: {@code {"git": <generation>}}. */
  static final String RESETS_FILE = "node-mirror-resets.json";

  /** The port the mirror listens on, at the lease network's gateway address. */
  static final int PORT = 47380;

  /** An IPv4 address, as a gateway must be before it goes into a config file and an argv. */
  static final Pattern IPV4 =
      Pattern.compile(
          "(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])"
              + "(\\.(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])){3}");

  /** How long the probe's {@code wget} waits for {@code /ready}, in seconds. */
  static final int PROBE_TIMEOUT_SECONDS = 5;

  /** Where the state volume is mounted, and the mirror's data directory. */
  static final String DATA_DIR = "/var/lib/qits-mirror-node";

  /** 512 MiB: the mirror holds bare repositories on disk, not in memory. */
  static final long MEMORY_BYTES = 512L * 1024 * 1024;

  /** Where a lease mounts the routing volume, and where the writer mounts it. */
  static final String LEASE_TARGET = SlotPolicy.NODE_GIT_TARGET;

  static final String WRITER_TARGET = "/node-git";

  /** The routing file's name inside the volume. */
  static final String FILE = "gitconfig";

  /** The writer's environment key carrying the file's content. */
  static final String CONTENT_ENV = "QITS_NODE_GITCONFIG";

  /** The writer's last argument: {@code $0} of its script, and what a log line names it by. */
  static final String WRITER_ARG0 = "qits-node-gitconfig";

  /** Writes {@code $QITS_NODE_GITCONFIG} to the file whole: a temp file, its mode, a rename. */
  static final String WRITE_SCRIPT =
      """
      set -e
      umask 022
      chmod 0755 /node-git
      printf '%s' "$QITS_NODE_GITCONFIG" > /node-git/gitconfig.tmp
      chmod 0644 /node-git/gitconfig.tmp
      mv -f /node-git/gitconfig.tmp /node-git/gitconfig
      """;

  /**
   * What a {@code githostUrl} may be before it goes into a git config file every lease includes: an
   * https URL of host, port and plain path characters — no quote, space, bracket or newline that
   * could close the section and open another ({@code core.sshCommand} and the like).
   */
  static final Pattern GITHOST_URL =
      Pattern.compile("https://[A-Za-z0-9.-]+(:[0-9]{1,5})?(/[A-Za-z0-9._~-]+)*/?");

  /** The mirror's environment keys. */
  static final String ENV_CLIENT_ID = "QITS_MIRROR_NODE_CLIENT_ID";

  static final String ENV_CLIENT_SECRET = "QITS_MIRROR_NODE_CLIENT_SECRET";
  static final String ENV_TOKEN_URL = "QITS_MIRROR_NODE_TOKEN_URL";
  static final String ENV_GITHOST_URL = "QITS_MIRROR_NODE_GITHOST_URL";
  static final String ENV_EVENTS_URL = "QITS_MIRROR_NODE_EVENTS_URL";
  static final String ENV_PROJECTS_URL = "QITS_MIRROR_NODE_PROJECTS_URL";
  static final String ENV_DATA_DIR = "QITS_MIRROR_NODE_DATA_DIR";
  static final String ENV_BIND_ADDRESS = "QITS_MIRROR_NODE_BIND_ADDRESS";
  static final String ENV_PORT = "QITS_MIRROR_NODE_PORT";

  /** The mirror container as docker sees it now. */
  record Mirror(BuildPlane.Presence presence, String stamp, String status, String health, String detail) {

    /**
     * {@code absent}, {@code healthy}, {@code starting} (its health check has not decided yet) or
     * {@code unhealthy} — anything else: unhealthy, stopped, restarting, or an image without a
     * health check. {@code unknown} when docker did not answer.
     */
    String state() {
      return switch (presence) {
        case ABSENT -> "absent";
        case UNKNOWN -> "unknown";
        case FOREIGN -> "foreign";
        case PRESENT -> {
          if (!"running".equals(status)) {
            yield "unhealthy";
          }
          yield switch (health == null ? "" : health) {
            case "healthy" -> "healthy";
            case "starting" -> "starting";
            default -> "unhealthy";
          };
        }
      };
    }

    boolean healthy() {
      return "healthy".equals(state());
    }
  }

  /** The container the configuration asks for, the gateway it binds to, and its stamp. */
  record Desired(ContainerSpec spec, String gateway, String stamp) {}

  private final RunnerIdentity identity;
  private final String targetId;
  private final RunnerDocker docker;
  private final LeaseNetwork leaseNetwork;
  private final Supplier<Optional<String>> helperImage;
  private final String container;
  private final String stateVolume;
  private final String nodeGitVolume;
  private final String writer;
  private final String prober;

  /** What the last convergence of an on configuration built; null when off or not buildable. */
  private volatile Desired built;

  /** The {@code stamp@gateway} a probe last reached; null until one does, or after unhealthy. */
  private String reachedFor;

  /** Whether the last probe, since the mirror turned healthy, failed. */
  private volatile boolean unreachable;

  /** What this process last wrote to the routing file; null until the first write. */
  private volatile String written;

  /** The last configuration refused, so it is warned of once. */
  private NodeMirror refused;

  /** The runner's registry pull: empty on success, else why not. */
  private final Function<String, Optional<String>> pull;

  /** The last foreign container warned of. */
  private boolean foreignWarned;

  /** {@code <stateDir>/}{@value #RESETS_FILE}. */
  private final Path resetsFile;

  /** The reset generations applied; null until read from {@link #resetsFile}. */
  private volatile NodeMirrorResets applied;

  /** The reset generation last warned of as not done, so each is warned of once. */
  private long resetWarned;

  /**
   * @param helperImage the image the routing file's writer runs: the runner's own ({@link
   *     #ownImage}) in production — always on the node, and it has a shell
   * @param pull the runner's own registry pull ({@code RunnerSession#registry()}, the one a lease's
   *     image comes through): empty on success, else docker's words. The mirror's image lives in the
   *     platform registry, which refuses an anonymous pull (qits-3003 verification)
   * @param stateDir the runner's own state directory, where {@value #RESETS_FILE} is kept
   */
  NodeMirrorPlane(
      RunnerIdentity identity,
      String targetId,
      RunnerDocker docker,
      LeaseNetwork leaseNetwork,
      Supplier<Optional<String>> helperImage,
      Function<String, Optional<String>> pull,
      Path stateDir) {
    this.identity = identity;
    this.resetsFile = stateDir.resolve(RESETS_FILE);
    this.pull = pull;
    this.targetId = targetId;
    this.docker = docker;
    this.leaseNetwork = leaseNetwork;
    this.helperImage = helperImage;
    this.container = owned(identity.nodeName(targetId, MIRROR));
    this.stateVolume = owned(identity.nodeVolume(targetId, STATE));
    this.nodeGitVolume = nodeGitVolume(identity, targetId);
    this.writer = owned(identity.nodeName(targetId, WRITER));
    this.prober = owned(identity.nodeName(targetId, PROBE));
  }

  /** {@code qits-system-runner-node-git-<id8>}: what {@link TargetVolumes#nodeGit()} names too. */
  static String nodeGitVolume(RunnerIdentity identity, String targetId) {
    return owned(identity, identity.nodeVolume(targetId, NODE_GIT));
  }

  private String owned(String name) {
    return owned(identity, name);
  }

  private static String owned(RunnerIdentity identity, String name) {
    if (BuildPlane.PLATFORM_NAMES.contains(name) || !identity.ownsName(name)) {
      throw new IllegalStateException(name + " is not this runner's to create");
    }
    return name;
  }

  String container() {
    return container;
  }

  String stateVolume() {
    return stateVolume;
  }

  String nodeGitVolume() {
    return nodeGitVolume;
  }

  /** {@code qits.system.runner.mirror}. */
  String stampLabel() {
    return identity.driverNamespace() + STAMP_LABEL_SUFFIX;
  }

  /** What this process last wrote to the routing file; null before the first write. */
  String written() {
    return written;
  }

  /**
   * The mirror container, the state volume and the routing volume — and the writer, should a write
   * have been cut off — in the order the decommission removes them: containers first.
   */
  List<TeardownItem> teardownContainers() {
    return List.of(
        new TeardownItem(TeardownItem.Type.CONTAINER, container),
        new TeardownItem(TeardownItem.Type.CONTAINER, writer),
        new TeardownItem(TeardownItem.Type.CONTAINER, prober));
  }

  /** The state volume and the routing volume, after every container that mounts them. */
  List<TeardownItem> teardownVolumes() {
    return List.of(
        new TeardownItem(TeardownItem.Type.VOLUME, stateVolume),
        new TeardownItem(TeardownItem.Type.VOLUME, nodeGitVolume));
  }

  /**
   * Bring the mirror to {@code config} and the routing file after it, the lease network's gateway
   * read afresh each time (one inspect), so a moved gateway replaces the mirror at the next look.
   * Never throws.
   */
  synchronized void converge(NodeMirror config) {
    converge(config, null);
  }

  /**
   * {@link #converge(NodeMirror)}, a reset {@code resets} asks for first ({@code null}: none asked).
   * Never throws.
   */
  synchronized void converge(NodeMirror config, NodeMirrorResets resets) {
    NodeMirror wanted = config == null ? NodeMirror.OFF : config;
    try {
      reset(resets == null ? NodeMirrorResets.NONE : resets);
    } catch (RuntimeException e) {
      LOG.warnf("system-runner could not reset its node mirror: %s", e.getMessage());
    }
    try {
      reconcile(wanted);
    } catch (RuntimeException e) {
      LOG.warnf("system-runner could not reconcile its node mirror: %s", e.getMessage());
    }
    try {
      route(wanted);
    } catch (RuntimeException e) {
      LOG.warnf("system-runner could not write its node's git routing: %s", e.getMessage());
    }
  }

  // --- the reset (qits-3021) ---------------------------------------------------------------------

  /** The reset generations applied so far, read once from {@link #resetsFile}. */
  NodeMirrorResets applied() {
    NodeMirrorResets known = applied;
    if (known == null) {
      known = readApplied();
      applied = known;
    }
    return known;
  }

  private NodeMirrorResets readApplied() {
    if (!Files.exists(resetsFile)) {
      return NodeMirrorResets.NONE;
    }
    try {
      return NodeMirrorResets.of(
          new JsonObject(Files.readString(resetsFile, StandardCharsets.UTF_8)).getMap());
    } catch (IOException | RuntimeException e) {
      LOG.warnf(
          "system-runner cannot read %s, so it counts no node mirror reset as applied: %s",
          resetsFile,
          e.getMessage());
      return NodeMirrorResets.NONE;
    }
  }

  /** Each option {@code asked} resets whose generation is newer than the one applied. */
  private void reset(NodeMirrorResets asked) {
    long done = applied().git();
    if (asked.git() <= done) {
      return;
    }
    LOG.infof(
        "system-runner resets its node git mirror: generation %d asked, %d applied",
        asked.git(),
        done);
    Optional<String> notDone = resetGit();
    if (notDone.isPresent()) {
      if (resetWarned != asked.git()) {
        resetWarned = asked.git();
        LOG.warnf(
            "system-runner could not reset its node git mirror yet (generation %d), it tries again"
                + " at the next look: %s",
            asked.git(),
            notDone.get());
      }
      return;
    }
    NodeMirrorResets now = new NodeMirrorResets(asked.git());
    Optional<String> unrecorded = record(now);
    applied = now;
    built = null;
    reachedFor = null;
    unreachable = false;
    if (unrecorded.isPresent()) {
      LOG.warnf(
          "system-runner reset its node git mirror (generation %d) but could not record it, so a"
              + " restart resets it once more: %s",
          asked.git(),
          unrecorded.get());
      return;
    }
    LOG.infof(
        "system-runner reset its node git mirror (generation %d): %s and %s are gone",
        asked.git(),
        container,
        stateVolume);
  }

  /**
   * The routing emptied, the mirror container gone, the state volume gone: empty when all three
   * are done, else what stopped it.
   */
  private Optional<String> resetGit() {
    Mirror seen = mirror();
    if (seen.presence() == BuildPlane.Presence.UNKNOWN) {
      return Optional.of("docker did not say whether " + container + " exists: " + seen.detail());
    }
    if (seen.presence() == BuildPlane.Presence.FOREIGN) {
      return Optional.of("a container named " + container + " is not this runner's node mirror");
    }
    // Without an image of its own the runner never wrote the routing, so there is none to empty.
    if (!"".equals(written) && helperImage.get().isPresent()) {
      Optional<String> notRouted = write("");
      if (notRouted.isPresent()) {
        return Optional.of("the routing could not be sent back to githost: " + notRouted.get());
      }
    }
    if (seen.presence() == BuildPlane.Presence.PRESENT && !remove()) {
      return Optional.of(container + " could not be removed");
    }
    RunnerDocker.Result gone = docker.run(DockerArgv.volumeRm(docker.binary(), stateVolume));
    if (!gone.ok() && !TargetVolumes.absent(gone.detail())) {
      return Optional.of(stateVolume + " could not be removed: " + gone.detail());
    }
    return Optional.empty();
  }

  /** {@code resets} written to {@link #resetsFile} whole: a temp file moved over it. */
  private Optional<String> record(NodeMirrorResets resets) {
    String text = new JsonObject(resets.toWire()).encode() + "\n";
    Path temp = resetsFile.resolveSibling(RESETS_FILE + ".tmp");
    try {
      Files.createDirectories(resetsFile.getParent());
      Files.writeString(temp, text, StandardCharsets.UTF_8);
      try {
        Files.move(
            temp, resetsFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      } catch (AtomicMoveNotSupportedException e) {
        Files.move(temp, resetsFile, StandardCopyOption.REPLACE_EXISTING);
      }
      return Optional.empty();
    } catch (IOException e) {
      return Optional.of("cannot write " + resetsFile + ": " + e.getMessage());
    }
  }

  // --- the mirror ---------------------------------------------------------------------------------

  private void reconcile(NodeMirror config) {
    Optional<String> why = refusal(config);
    if (why.isPresent()) {
      if (!config.equals(refused)) {
        refused = config;
        LOG.warnf("system-runner runs no node mirror: %s", why.get());
      }
    } else {
      refused = null;
    }
    Mirror seen = mirror();
    if (!config.git() || why.isPresent()) {
      built = null;
      if (seen.presence() == BuildPlane.Presence.PRESENT) {
        LOG.infof("system-runner removes its node mirror %s: the option is off", container);
        remove();
      }
      return;
    }
    Optional<String> network = leaseNetwork.ensure();
    if (network.isPresent()) {
      built = null;
      LOG.warnf("system-runner runs no node mirror: %s", network.get());
      return;
    }
    Optional<String> gateway = gateway();
    if (gateway.isEmpty()) {
      built = null;
      return;
    }
    built = desired(config, gateway.get());
    switch (seen.presence()) {
      case UNKNOWN -> {
        LOG.warnf("system-runner could not inspect its node mirror %s: %s", container, seen.detail());
        return;
      }
      case FOREIGN -> {
        if (!foreignWarned) {
          foreignWarned = true;
          LOG.warnf(
              "a container named %s exists and is not this runner's node mirror; it was left alone",
              container);
        }
        return;
      }
      case PRESENT -> {
        foreignWarned = false;
        if (built.stamp().equals(seen.stamp())) {
          if (!"running".equals(seen.status()) && !"restarting".equals(seen.status())) {
            RunnerDocker.Result started =
                docker.run(DockerArgv.startByReference(docker.binary(), container));
            if (!started.ok()) {
              LOG.warnf("system-runner could not start its node mirror: %s", started.detail());
            }
          }
          return;
        }
        LOG.infof(
            "system-runner replaces its node mirror: stamp %s, configured %s",
            seen.stamp(),
            built.stamp());
        if (!remove()) {
          return;
        }
      }
      case ABSENT -> foreignWarned = false;
    }
    create(config);
  }

  /** Why {@code config} cannot run; empty for one that can, and for off. */
  static Optional<String> refusal(NodeMirror config) {
    if (!config.git()) {
      return Optional.empty();
    }
    for (Map.Entry<String, String> required :
        List.of(
            Map.entry("image", String.valueOf(config.image())),
            Map.entry("clientId", String.valueOf(config.clientId())),
            Map.entry("clientSecret", String.valueOf(config.clientSecret())),
            Map.entry("tokenUrl", String.valueOf(config.tokenUrl())),
            Map.entry("eventsUrl", String.valueOf(config.eventsUrl())),
            Map.entry("projectsUrl", String.valueOf(config.projectsUrl())))) {
      if (required.getValue().equals("null") || required.getValue().isBlank()) {
        return Optional.of("the Ack's nodeMirror has no " + required.getKey());
      }
    }
    if (config.githostUrl() == null || !GITHOST_URL.matcher(config.githostUrl()).matches()) {
      return Optional.of(
          "the Ack's nodeMirror.githostUrl is not an https URL of plain characters: "
              + config.githostUrl());
    }
    return Optional.empty();
  }

  /**
   * The lease network's gateway IPv4 address, from one {@code docker network inspect} ({@code
   * {{range .IPAM.Config}}{{.Gateway}} {{end}}}, the first IPv4 of it); empty, logged, when docker
   * does not answer or names none.
   */
  Optional<String> gateway() {
    RunnerDocker.Result inspected =
        docker.run(
            SwarmArgv.networkInspect(
                docker.binary(),
                leaseNetwork.name(),
                "{{range .IPAM.Config}}{{.Gateway}} {{end}}"));
    if (!inspected.ok()) {
      LOG.warnf(
          "system-runner runs no node mirror: docker did not say %s's gateway: %s",
          leaseNetwork.name(),
          inspected.detail());
      return Optional.empty();
    }
    for (String address : inspected.stdout().strip().split("\\s+")) {
      if (IPV4.matcher(address).matches()) {
        return Optional.of(address);
      }
    }
    LOG.warnf(
        "system-runner runs no node mirror: %s names no IPv4 gateway (%s)",
        leaseNetwork.name(),
        inspected.stdout().strip());
    return Optional.empty();
  }

  /** The container {@code config} asks for, bound to {@code gateway}, and its stamp. */
  Desired desired(NodeMirror config, String gateway) {
    ContainerSpec.Builder b =
        ContainerSpec.builder(config.image())
            .name(container)
            .network("host")
            .pullPolicy(ContainerSpec.PullPolicy.MISSING)
            .security(
                new ContainerSpec.SecurityPosture(
                    false, false, String.valueOf(MEMORY_BYTES), null, null, null, null));
    environment(config, gateway).forEach(b::env);
    b.shared(stateVolume, DATA_DIR);
    ContainerSpec spec = b.build();
    return new Desired(spec, gateway, stamp(spec));
  }

  /** The mirror's environment, in a fixed order. */
  static Map<String, String> environment(NodeMirror config, String gateway) {
    Map<String, String> env = new LinkedHashMap<>();
    env.put(ENV_CLIENT_ID, config.clientId());
    env.put(ENV_CLIENT_SECRET, config.clientSecret());
    env.put(ENV_TOKEN_URL, config.tokenUrl());
    env.put(ENV_GITHOST_URL, trimSlash(config.githostUrl()));
    env.put(ENV_EVENTS_URL, config.eventsUrl());
    env.put(ENV_PROJECTS_URL, config.projectsUrl());
    env.put(ENV_DATA_DIR, DATA_DIR);
    env.put(ENV_BIND_ADDRESS, gateway);
    env.put(ENV_PORT, String.valueOf(PORT));
    return env;
  }

  /**
   * The stamp over everything that shapes the container. The client secret goes in as its own
   * SHA-256, so a rotated secret replaces the container while the label, which {@code docker
   * inspect} shows anyone, never carries it.
   */
  String stamp(ContainerSpec spec) {
    StringBuilder material = new StringBuilder();
    material.append(spec.image()).append('\n');
    spec.env()
        .forEach(
            (key, value) ->
                material
                    .append(key)
                    .append('=')
                    .append(ENV_CLIENT_SECRET.equals(key) ? "sha256:" + sha256(value) : value)
                    .append('\n'));
    material.append("network=").append(spec.network()).append('\n');
    material.append("memory=").append(MEMORY_BYTES).append('\n');
    material.append("state=").append(stateVolume);
    return sha256(material.toString()).substring(0, 16);
  }

  private void create(NodeMirror config) {
    RunnerDocker.Result volume =
        docker.run(
            DockerArgv.volumeCreate(
                docker.binary(),
                new LabelNamespace(identity.driverNamespace()),
                new VolumeSpec(stateVolume),
                Map.of(stampLabel(), "state")));
    if (!volume.ok()) {
      LOG.warnf("system-runner could not create %s: %s", stateVolume, volume.detail());
      return;
    }
    Optional<String> notHere = NodeImages.ensure(docker, pull, config.image());
    if (notHere.isPresent()) {
      LOG.warnf(
          "system-runner could not pull its node mirror's image %s: %s",
          config.image(),
          LeaseLauncher.brief(notHere.get()));
      return;
    }
    ContainerSpec spec = built.spec();
    Map<String, String> labels = new LinkedHashMap<>();
    labels.put(stampLabel(), built.stamp());
    List<String> argv;
    try {
      argv =
          DockerArgv.create(
              docker.binary(),
              new LabelNamespace(identity.driverNamespace()),
              container,
              spec,
              labels,
              LifecyclePolicy.explicitLifetime());
    } catch (RuntimeException refusedSpec) {
      LOG.warnf("system-runner runs no node mirror: %s", refusedSpec.getMessage());
      return;
    }
    // Never logged: the argv carries the client secret.
    RunnerDocker.Result created = docker.run(argv);
    if (!created.ok()) {
      LOG.warnf(
          "system-runner could not create its node mirror: %s",
          LeaseLauncher.brief(created.detail()));
      discard();
      return;
    }
    RunnerDocker.Result started =
        docker.run(DockerArgv.startByReference(docker.binary(), container));
    if (!started.ok()) {
      LOG.warnf("system-runner could not start its node mirror: %s", started.detail());
      discard();
      return;
    }
    LOG.infof(
        "system-runner runs its node mirror %s on the host network at %s:%d, %s's gateway",
        container,
        built.gateway(),
        PORT,
        leaseNetwork.name());
  }

  /** A graceful stop, then the removal. True when the container is gone. */
  private boolean remove() {
    RunnerDocker.Result stopped =
        docker.run(DockerArgv.stopByReference(docker.binary(), container, 10));
    if (!stopped.ok() && !TargetVolumes.absent(stopped.detail())) {
      LOG.warnf("system-runner could not stop its node mirror: %s", stopped.detail());
    }
    RunnerDocker.Result gone = docker.run(DockerArgv.rm(docker.binary(), List.of(container)));
    if (!gone.ok() && !TargetVolumes.absent(gone.detail())) {
      LOG.warnf("system-runner could not remove its node mirror: %s", gone.detail());
      return false;
    }
    return true;
  }

  private void discard() {
    RunnerDocker.Result gone = docker.run(DockerArgv.rm(docker.binary(), List.of(container)));
    if (!gone.ok() && !TargetVolumes.absent(gone.detail())) {
      LOG.warnf("system-runner could not remove %s after a failed start: %s", container, gone.detail());
    }
  }

  /**
   * The mirror's presence, stamp, state and health status — read-only, one inspect. Also the
   * {@code nodeMirror} health check's and the routing's question.
   */
  Mirror mirror() {
    RunnerDocker.Result inspected =
        docker.run(
            DockerArgv.inspectTypeContainerFormat(
                docker.binary(),
                container,
                "{{index .Config.Labels \""
                    + stampLabel()
                    + "\"}}|{{.State.Status}}|{{if .State.Health}}{{.State.Health.Status}}{{end}}"));
    if (!inspected.ok()) {
      return BuildPlane.absent(inspected)
          ? new Mirror(BuildPlane.Presence.ABSENT, null, null, null, null)
          : new Mirror(BuildPlane.Presence.UNKNOWN, null, null, null, inspected.detail());
    }
    String line = inspected.stdout().strip();
    if (line.isEmpty()) {
      return new Mirror(BuildPlane.Presence.ABSENT, null, null, null, null);
    }
    String[] answer = line.split("\\|", 3);
    String stamp = answer[0];
    String status = answer.length > 1 ? answer[1] : "";
    String health = answer.length > 2 && !answer[2].isBlank() ? answer[2].strip() : null;
    if (stamp.isEmpty() || stamp.equals("<no value>")) {
      return new Mirror(BuildPlane.Presence.FOREIGN, null, status, health, null);
    }
    return new Mirror(BuildPlane.Presence.PRESENT, stamp, status, health, null);
  }

  // --- the routing file ---------------------------------------------------------------------------

  /**
   * The routing file's content for a githost git base: fetches and clones through the mirror,
   * pushes never redirected.
   *
   * <p>Git applies {@code insteadOf} to pushes too, so without a push rule every push from a
   * container on a mirrored node would be rewritten to the read-only node mirror and fail. The
   * base's scheme and host root therefore gets an identity {@code pushInsteadOf}: a push keeps
   * the URL it has. That holds regardless of how many githosts exist (qits-3300): the mirror
   * still redirects fetches and clones on its own, so a push still needs this rule to stay on
   * its own URL. The root is shorter than any {@code <base>/git/} push rule a container sets
   * itself, and git takes the longest matching prefix, so a container's own rule wins, while a
   * container without one pushes to its origin.
   */
  static String routing(String gateway, String githostUrl) {
    String root = root(githostUrl);
    return "[url \"http://"
        + gateway
        + ":"
        + PORT
        + "/git/\"]\n\tinsteadOf = "
        + trimSlash(githostUrl)
        + "/\n[url \""
        + root
        + "\"]\n\tpushInsteadOf = "
        + root
        + "\n";
  }

  /** {@code https://host[:port]/} of a git base. */
  static String root(String base) {
    java.net.URI uri = java.net.URI.create(trimSlash(base));
    return uri.getScheme() + "://" + uri.getRawAuthority() + "/";
  }

  /**
   * What the routing file should hold now: the routing while the option is on, the mirror healthy
   * and reachable from the lease network; else empty.
   */
  String desiredRouting(NodeMirror config) {
    Desired now = built;
    if (!config.git() || refusal(config).isPresent() || now == null) {
      reachedFor = null;
      unreachable = false;
      return "";
    }
    Mirror seen = mirror();
    if (!seen.healthy() || !now.stamp().equals(seen.stamp())) {
      // asked again once it is healthy: a mirror that was down, or replaced, is probed afresh
      reachedFor = null;
      unreachable = false;
      return "";
    }
    return reachable(now) ? routing(now.gateway(), config.githostUrl()) : "";
  }

  /**
   * Whether a container on the lease network reaches the mirror's {@code /ready}: one {@code
   * docker run --rm --network <lease network>} of the runner's own image, busybox {@code wget},
   * which exits non-zero on anything but a 2xx. A success is kept for this stamp and gateway; a
   * failure is asked again at the next look and reported as {@code routing: unreachable}.
   */
  boolean reachable(Desired now) {
    String key = now.stamp() + "@" + now.gateway();
    if (key.equals(reachedFor)) {
      return true;
    }
    Optional<String> image = helperImage.get();
    if (image.isEmpty()) {
      LOG.debugf("system-runner cannot probe its node mirror: it has no image of its own");
      return false;
    }
    RunnerDocker.Result probed = docker.run(probeArgv(image.get(), now.gateway()));
    if (!probed.ok() && String.valueOf(probed.detail()).contains("is already in use")) {
      docker.run(DockerArgv.rm(docker.binary(), List.of(prober)));
      probed = docker.run(probeArgv(image.get(), now.gateway()));
    }
    if (!probed.ok()) {
      if (!unreachable) {
        LOG.warnf(
            "system-runner's node mirror is healthy but not reachable from %s at %s:%d: %s",
            leaseNetwork.name(),
            now.gateway(),
            PORT,
            LeaseLauncher.brief(probed.detail()));
      }
      unreachable = true;
      return false;
    }
    unreachable = false;
    reachedFor = key;
    return true;
  }

  /**
   * {@code docker run --rm --name <prober> --network <lease network> --entrypoint wget <image> -q
   * -O /dev/null -T 5 http://<gateway>:47380/ready}.
   */
  List<String> probeArgv(String image, String gateway) {
    return HostRunArgv.render(
        docker.binary(),
        HostRunSpec.removed(image)
            .name(prober)
            .network(leaseNetwork.name())
            .entrypoint("wget")
            .args(
                "-q",
                "-O",
                "/dev/null",
                "-T",
                String.valueOf(PROBE_TIMEOUT_SECONDS),
                "http://" + gateway + ":" + PORT + "/ready")
            .build());
  }

  private void route(NodeMirror config) {
    String content = desiredRouting(config);
    if (content.equals(written)) {
      return;
    }
    if (helperImage.get().isEmpty()) {
      LOG.debugf("system-runner writes no git routing: it has no image of its own to write with");
      return;
    }
    write(content).ifPresent(LOG::warn);
  }

  /** {@code content} written to the routing file: empty when it was, else why not. */
  private Optional<String> write(String content) {
    Optional<String> image = helperImage.get();
    if (image.isEmpty()) {
      return Optional.of("the runner has no image of its own to write it with");
    }
    RunnerDocker.Result volume =
        docker.run(
            DockerArgv.volumeCreate(
                docker.binary(),
                new LabelNamespace(identity.driverNamespace()),
                new VolumeSpec(nodeGitVolume),
                Map.of(identity.ownerLabel(), targetId)));
    if (!volume.ok()) {
      return Optional.of(
          "system-runner could not create " + nodeGitVolume + ": " + volume.detail());
    }
    RunnerDocker.Result wrote = docker.run(writerArgv(image.get(), content));
    if (!wrote.ok() && String.valueOf(wrote.detail()).contains("is already in use")) {
      // A writer cut off before its --rm: gone first, then once more.
      docker.run(DockerArgv.rm(docker.binary(), List.of(writer)));
      wrote = docker.run(writerArgv(image.get(), content));
    }
    if (!wrote.ok()) {
      return Optional.of(
          "system-runner could not write "
              + nodeGitVolume
              + "/"
              + FILE
              + ": "
              + LeaseLauncher.brief(wrote.detail()));
    }
    String before = written;
    written = content;
    if (content.isEmpty()) {
      LOG.infof(
          "system-runner routes its leases' git to githost%s",
          before == null ? "" : ": the node mirror is off or not healthy");
    } else {
      LOG.infof(
          "system-runner routes its leases' git reads to the node mirror: %s",
          content.lines().findFirst().orElse(""));
    }
    return Optional.empty();
  }

  /**
   * {@code docker run --rm --name <writer> --network none -v <node-git>:/node-git -e
   * QITS_NODE_GITCONFIG=<content> --entrypoint /bin/sh <image> -c <script> qits-node-gitconfig}.
   */
  List<String> writerArgv(String image, String content) {
    return HostRunArgv.render(
        docker.binary(),
        HostRunSpec.removed(image)
            .name(writer)
            .network("none")
            .volume(nodeGitVolume + ":" + WRITER_TARGET)
            .env(CONTENT_ENV, content)
            .entrypoint("/bin/sh")
            .args("-c", WRITE_SCRIPT, WRITER_ARG0)
            .build());
  }

  // --- reporting ----------------------------------------------------------------------------------

  /**
   * The {@code nodeMirror} health check's data — read-only, one inspect: {@code {option, container,
   * state, health, stamp, configuredStamp, gateway, routing, resets}}, {@code resets} the reset
   * generations applied ({@code {"git": n}}, qits-3021), {@code routing} {@code unreachable}
   * while the mirror is healthy and the last probe from the lease network failed. Always ok: the mirror is an optimisation, and
   * a failed check would quarantine the target out of the very leases it serves.
   */
  Map<String, Object> report(NodeMirror config) {
    Mirror seen = mirror();
    Map<String, Object> data = new LinkedHashMap<>();
    NodeMirror wanted = config == null ? NodeMirror.OFF : config;
    data.put("option", wanted.git());
    data.put("container", container);
    data.put("state", seen.state());
    data.put("health", seen.health());
    data.put("stamp", seen.stamp());
    Desired last = built;
    data.put("configuredStamp", last == null ? null : last.stamp());
    data.put("gateway", last == null ? null : last.gateway());
    String routed = written;
    data.put(
        "routing",
        routed == null
            ? "unwritten"
            : !routed.isEmpty() ? "mirror" : unreachable ? "unreachable" : "githost");
    data.put("resets", applied().toWire());
    return data;
  }

  // --- helpers ------------------------------------------------------------------------------------

  private static String trimSlash(String url) {
    String s = url == null ? "" : url;
    while (s.endsWith("/")) {
      s = s.substring(0, s.length() - 1);
    }
    return s;
  }

  private static String sha256(String text) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is missing from this JVM", e);
    }
  }

  /**
   * The runner's own image, as {@link NodeTunnelUpdate}'s helpers find it: its container from
   * {@link SelfContainer}, then one inspect, kept once read. Empty off a container, or while docker
   * cannot say — asked again the next time.
   */
  static Supplier<Optional<String>> ownImage(RunnerDocker docker) {
    return new Supplier<>() {
      private String image;

      @Override
      public synchronized Optional<String> get() {
        if (image != null) {
          return Optional.of(image);
        }
        Optional<String> self = SelfContainer.detect();
        if (self.isEmpty()) {
          return Optional.empty();
        }
        RunnerDocker.Result inspected =
            docker.run(
                DockerArgv.inspectTypeContainerFormat(
                    docker.binary(), self.get(), "{{.Config.Image}}"));
        String found = inspected.ok() ? inspected.stdout().strip() : "";
        if (found.isEmpty()) {
          return Optional.empty();
        }
        image = found;
        return Optional.of(image);
      }
    };
  }
}
