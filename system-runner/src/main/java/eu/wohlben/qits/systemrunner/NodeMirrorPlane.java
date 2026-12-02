package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.containers.driver.docker.DockerArgv;
import eu.wohlben.qits.containers.driver.docker.HostRunArgv;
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
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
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
 *   <li>on the lease network ({@link LeaseNetwork}) with the network alias {@value #ALIAS}, and the
 *       resolvers a lease gets — the same {@link PrivateEdge} then {@link NodeTunnel} pass a lease
 *       is created through, so it joins {@code qits-private} where the private edge is visible, and
 *       it is created, joined and only then started (qits-2270);
 *   <li>state volume {@code qits-system-runner-mirror-state-<id8>} at {@value #DATA_DIR}, which
 *       outlives every replacement and the option going off — only the decommission removes it;
 *   <li>ownership is the stamp label {@code qits.system.runner.mirror}, never the owner label,
 *       which the toolkit's reconcile removes every non-lease container by. The stamp hashes the
 *       image, the environment — the client secret only as its own SHA-256, so the label never
 *       carries it — the network, the alias, the resolvers, the extra networks, the memory cap and
 *       the state volume: a change to any replaces the container. A container under the name
 *       without the label is somebody else's and is left alone.
 * </ul>
 *
 * <p>Off ({@code git: false}, or an {@code Ack} without the key) stops and removes the container;
 * the state volume stays, so turning the option on again does not clone the estate again.
 *
 * <p><b>The routing file</b> is {@code gitconfig} in the node volume {@code
 * qits-system-runner-node-git-<id8>}, which every WORKSPACE, DESK and AGENT lease mounts at {@code
 * /run/qits-node} ({@link SlotPolicy}) and the workspace image's {@code /etc/qits-gitconfig}
 * includes. It holds {@link #routing(String)} — reads through the mirror, pushes to githost — only
 * while the option is on <b>and</b> the mirror container's own health check says {@code healthy};
 * otherwise it is empty, so a mirror that dies or is not ready yet sends every fetch back to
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

  /** The name every lease on the lease network reaches the mirror by. */
  static final String ALIAS = "qits-node-mirror";

  /** The port the mirror serves on. */
  static final int PORT = 8080;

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

  /** The container the configuration asks for, and its stamp. */
  record Desired(ContainerSpec spec, String stamp) {}

  private final RunnerIdentity identity;
  private final String targetId;
  private final RunnerDocker docker;
  private final LeaseNetwork leaseNetwork;
  private final UnaryOperator<ContainerSpec> networking;
  private final Supplier<Optional<String>> helperImage;
  private final String container;
  private final String stateVolume;
  private final String nodeGitVolume;
  private final String writer;

  /** The configuration {@link #desired} was last built for, and what it built. */
  private NodeMirror builtFor;

  private Desired built;

  /** What this process last wrote to the routing file; null until the first write. */
  private volatile String written;

  /** The last configuration refused, so it is warned of once. */
  private NodeMirror refused;

  /** The last foreign container warned of. */
  private boolean foreignWarned;

  /**
   * @param networking the pass a lease's spec goes through just before its create: {@code
   *     nodeTunnel.apply(privateEdge.apply(spec, name), name)} in production, so the mirror gets the
   *     resolvers (and {@code qits-private}) a lease would
   * @param helperImage the image the routing file's writer runs: the runner's own ({@link
   *     #ownImage}) in production — always on the node, and it has a shell
   */
  NodeMirrorPlane(
      RunnerIdentity identity,
      String targetId,
      RunnerDocker docker,
      LeaseNetwork leaseNetwork,
      UnaryOperator<ContainerSpec> networking,
      Supplier<Optional<String>> helperImage) {
    this.identity = identity;
    this.targetId = targetId;
    this.docker = docker;
    this.leaseNetwork = leaseNetwork;
    this.networking = networking;
    this.helperImage = helperImage;
    this.container = owned(identity.nodeName(targetId, MIRROR));
    this.stateVolume = owned(identity.nodeVolume(targetId, STATE));
    this.nodeGitVolume = nodeGitVolume(identity, targetId);
    this.writer = owned(identity.nodeName(targetId, WRITER));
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
        new TeardownItem(TeardownItem.Type.CONTAINER, writer));
  }

  /** The state volume and the routing volume, after every container that mounts them. */
  List<TeardownItem> teardownVolumes() {
    return List.of(
        new TeardownItem(TeardownItem.Type.VOLUME, stateVolume),
        new TeardownItem(TeardownItem.Type.VOLUME, nodeGitVolume));
  }

  /**
   * Bring the mirror to {@code config} and the routing file after it. {@code force} rebuilds the
   * desired container — the resolvers asked afresh — as every {@code Ack} does; the look passes
   * false, and rebuilds only when the configuration moved. Never throws.
   */
  synchronized void converge(NodeMirror config, boolean force) {
    NodeMirror wanted = config == null ? NodeMirror.OFF : config;
    try {
      reconcile(wanted, force);
    } catch (RuntimeException e) {
      LOG.warnf("system-runner could not reconcile its node mirror: %s", e.getMessage());
    }
    try {
      route(wanted);
    } catch (RuntimeException e) {
      LOG.warnf("system-runner could not write its node's git routing: %s", e.getMessage());
    }
  }

  // --- the mirror ---------------------------------------------------------------------------------

  private void reconcile(NodeMirror config, boolean force) {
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
      builtFor = null;
      if (seen.presence() == BuildPlane.Presence.PRESENT) {
        LOG.infof("system-runner removes its node mirror %s: the option is off", container);
        remove();
      }
      return;
    }
    if (force || built == null || !config.equals(builtFor)) {
      built = desired(config);
      builtFor = config;
    }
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

  /** The container {@code config} asks for, through the lease's networking pass, and its stamp. */
  Desired desired(NodeMirror config) {
    ContainerSpec.Builder b =
        ContainerSpec.builder(config.image())
            .name(container)
            .network(leaseNetwork.name())
            .alias(ALIAS)
            .pullPolicy(ContainerSpec.PullPolicy.MISSING)
            .security(
                new ContainerSpec.SecurityPosture(
                    false, false, String.valueOf(MEMORY_BYTES), null, null, null, null));
    environment(config).forEach(b::env);
    b.shared(stateVolume, DATA_DIR);
    ContainerSpec spec = networking.apply(b.build());
    return new Desired(spec, stamp(spec));
  }

  /** The mirror's environment, in a fixed order. */
  static Map<String, String> environment(NodeMirror config) {
    Map<String, String> env = new LinkedHashMap<>();
    env.put(ENV_CLIENT_ID, config.clientId());
    env.put(ENV_CLIENT_SECRET, config.clientSecret());
    env.put(ENV_TOKEN_URL, config.tokenUrl());
    env.put(ENV_GITHOST_URL, trimSlash(config.githostUrl()));
    env.put(ENV_EVENTS_URL, config.eventsUrl());
    env.put(ENV_PROJECTS_URL, config.projectsUrl());
    env.put(ENV_DATA_DIR, DATA_DIR);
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
    material.append("aliases=").append(String.join(",", spec.aliases())).append('\n');
    material.append("dns=").append(String.join(",", spec.dns())).append('\n');
    material.append("extra=").append(String.join(",", spec.extraNetworks())).append('\n');
    material.append("memory=").append(MEMORY_BYTES).append('\n');
    material.append("state=").append(stateVolume);
    return sha256(material.toString()).substring(0, 16);
  }

  private void create(NodeMirror config) {
    Optional<String> network = leaseNetwork.ensure();
    if (network.isPresent()) {
      LOG.warnf("system-runner runs no node mirror: %s", network.get());
      return;
    }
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
    if (!docker
        .run(DockerArgv.imageInspectFormat(docker.binary(), config.image(), "{{.Id}}"))
        .ok()) {
      RunnerDocker.Result pulled =
          docker.run(DockerArgv.pull(docker.binary(), config.image()), docker.pullDeadline());
      if (!pulled.ok()) {
        LOG.warnf(
            "system-runner could not pull its node mirror's image %s: %s",
            config.image(),
            LeaseLauncher.brief(pulled.detail()));
        return;
      }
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
    // qits-2270: every network joined before the process starts.
    for (String extra : spec.extraNetworks()) {
      RunnerDocker.Result joined =
          docker.run(DockerArgv.networkConnect(docker.binary(), extra, container));
      if (!joined.ok() && !String.valueOf(joined.detail()).contains("already exists")) {
        LOG.warnf(
            "system-runner could not join its node mirror to %s: %s", extra, joined.detail());
        discard();
        return;
      }
    }
    RunnerDocker.Result started =
        docker.run(DockerArgv.startByReference(docker.binary(), container));
    if (!started.ok()) {
      LOG.warnf("system-runner could not start its node mirror: %s", started.detail());
      discard();
      return;
    }
    LOG.infof(
        "system-runner runs its node mirror %s on %s as %s, resolvers %s",
        container,
        spec.network(),
        ALIAS,
        spec.dns());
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
   * pushes to githost. Git prefers {@code pushInsteadOf} over {@code insteadOf} for a push, so the
   * second section keeps every push where it was.
   */
  static String routing(String githostUrl) {
    String base = trimSlash(githostUrl) + "/";
    return "[url \"http://"
        + ALIAS
        + ":"
        + PORT
        + "/git/\"]\n\tinsteadOf = "
        + base
        + "\n[url \""
        + base
        + "\"]\n\tpushInsteadOf = "
        + base
        + "\n";
  }

  /** What the routing file should hold now: the routing while the option is on and the mirror healthy. */
  String desiredRouting(NodeMirror config) {
    if (!config.git() || refusal(config).isPresent()) {
      return "";
    }
    return mirror().healthy() ? routing(config.githostUrl()) : "";
  }

  private void route(NodeMirror config) {
    String content = desiredRouting(config);
    if (content.equals(written)) {
      return;
    }
    Optional<String> image = helperImage.get();
    if (image.isEmpty()) {
      LOG.debugf("system-runner writes no git routing: it has no image of its own to write with");
      return;
    }
    RunnerDocker.Result volume =
        docker.run(
            DockerArgv.volumeCreate(
                docker.binary(),
                new LabelNamespace(identity.driverNamespace()),
                new VolumeSpec(nodeGitVolume),
                Map.of(identity.ownerLabel(), targetId)));
    if (!volume.ok()) {
      LOG.warnf("system-runner could not create %s: %s", nodeGitVolume, volume.detail());
      return;
    }
    RunnerDocker.Result wrote = docker.run(writerArgv(image.get(), content));
    if (!wrote.ok() && String.valueOf(wrote.detail()).contains("is already in use")) {
      // A writer cut off before its --rm: gone first, then once more.
      docker.run(DockerArgv.rm(docker.binary(), List.of(writer)));
      wrote = docker.run(writerArgv(image.get(), content));
    }
    if (!wrote.ok()) {
      LOG.warnf(
          "system-runner could not write %s/%s: %s",
          nodeGitVolume,
          FILE,
          LeaseLauncher.brief(wrote.detail()));
      return;
    }
    String before = written;
    written = content;
    if (content.isEmpty()) {
      LOG.infof(
          "system-runner routes its leases' git to githost%s",
          before == null ? "" : ": the node mirror is off or not healthy");
    } else {
      LOG.infof("system-runner routes its leases' git reads to the node mirror %s", ALIAS);
    }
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
   * The {@code nodeMirror} health check's data — read-only, one inspect: {@code {container,
   * state, health, stamp, configuredStamp, routing}}. Always ok: the mirror is an optimisation, and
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
    String routed = written;
    data.put(
        "routing",
        routed == null ? "unwritten" : routed.isEmpty() ? "githost" : "mirror");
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
