package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.containers.driver.docker.ContainerProcess;
import eu.wohlben.qits.containers.driver.docker.DockerArgv;
import eu.wohlben.qits.containers.driver.docker.HostRunArgv;
import eu.wohlben.qits.containers.driver.docker.SwarmArgv;
import eu.wohlben.qits.containers.driver.spec.HostRunSpec;
import eu.wohlben.qits.runner.toolkit.DockerCommand;
import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import eu.wohlben.qits.runner.toolkit.RunnerIdentity;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeSet;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;

/**
 * <b>Stale UDP conntrack entries go when a container with a host-published UDP port starts</b>
 * (qits-3554). A container that publishes a UDP port on the host (a {@code -p} publish, or a swarm
 * {@code mode=host} publish) and is replaced leaves behind the conntrack entries its old instance
 * opened itself: original source port the published port, original source address on {@code
 * docker_gwbridge}. A peer that keeps sending from the same port matches their reply side, its
 * packets go to the old container's address and are lost, and the entry never ages out. Docker
 * clears only entries whose original destination port is the published one.
 *
 * <p>So, on a daemon thread of its own:
 *
 * <ol>
 *   <li>{@code docker events --filter type=container --filter event=start --format
 *       {{.Actor.ID}}} is kept open. Before the first stream, and before each one after a stream
 *       that failed, every running container is swept once ({@code docker ps -q}), which covers a
 *       runner that was down when one started; such a restart waits {@link #RESTART_PAUSE}. A
 *       stream renewed after its {@link #HOLD} starts at once with {@code --since} the second the
 *       last one ended, so no start falls between them and no healthy container is swept hourly;
 *   <li>per started container, {@code docker inspect} over {@code NetworkSettings.Ports} ({@link
 *       #PORTS_FORMAT}): every host port of a key ending in {@code /udp}. A swarm {@code mode=host}
 *       publish shows up there exactly as a {@code -p} publish does ({@code
 *       "47812/udp":[{"HostIp":"0.0.0.0","HostPort":"47812"},{"HostIp":"::",...}]}); a swarm
 *       ingress publish does not appear there at all and is not this problem. None: nothing else
 *       is asked;
 *   <li>{@code docker network inspect docker_gwbridge} for its first subnet. No such network: the
 *       node has no swarm task bridge, and nothing is done;
 *   <li>per port, a helper from the runner's own image, {@code docker run --rm --privileged
 *       --network host --entrypoint conntrack <image> -D -p udp --orig-port-src <port> -s
 *       <subnet>} ({@link #helperArgv}), at the start and again after {@link #SCHEDULE}'s delays,
 *       since the old task's flows may be re-made while the new one comes up. The deleted count is
 *       logged at INFO; a failure is a WARN.
 * </ol>
 *
 * <p>The port (an integer 1–65535) and the subnet (an IPv4 or IPv6 CIDR) are checked before they
 * reach an argv, and each is one argument; no shell is involved. {@code --privileged} rather than
 * {@code --cap-add NET_ADMIN} because the driver's host-run spec has no {@code --cap-add}; the
 * helper runs one fixed program with no mount. Never throws.
 */
final class UdpConntrackSweep {

  private static final Logger LOG = Logger.getLogger(UdpConntrackSweep.class);

  /** The helper's name purpose: {@code qits-system-runner-conntrack-<id8>-<n>}. */
  static final String PURPOSE = "conntrack";

  /** The swarm task bridge whose addresses the stale entries come from. */
  static final String GWBRIDGE = "docker_gwbridge";

  /** When the helper runs, after a start: at once, then twice more. */
  static final List<Duration> SCHEDULE =
      List.of(Duration.ZERO, Duration.ofSeconds(10), Duration.ofSeconds(60));

  /** One {@code <key>=<host port> <host port> ;} group per exposed port. */
  static final String PORTS_FORMAT =
      "{{range $p, $b := .NetworkSettings.Ports}}{{$p}}={{range $b}}{{.HostPort}} {{end}};{{end}}";

  static final String SUBNET_FORMAT = "{{(index .IPAM.Config 0).Subnet}}";

  /** The events stream: one container id per start. */
  static final String EVENTS_FORMAT = "{{.Actor.ID}}";

  /** How long one events stream is held before it is started again. */
  static final Duration HOLD = Duration.ofHours(1);

  /** The pause before an events stream that ended is started again. */
  static final Duration RESTART_PAUSE = Duration.ofSeconds(5);

  private static final Pattern CONTAINER_ID = Pattern.compile("[0-9a-f]{12,64}");
  private static final Pattern PORT = Pattern.compile("[1-9][0-9]{0,4}");
  private static final Pattern IPV4_CIDR =
      Pattern.compile("([0-9]{1,3})\\.([0-9]{1,3})\\.([0-9]{1,3})\\.([0-9]{1,3})/([0-9]{1,2})");
  private static final Pattern IPV6_CIDR = Pattern.compile("[0-9a-fA-F:]{2,39}/([0-9]{1,3})");
  private static final Pattern DELETED =
      Pattern.compile("([0-9]+) flow entries have been deleted");

  /** Delayed work; the seam a suite records instead of waiting. */
  @FunctionalInterface
  interface Scheduler {
    void schedule(Duration delay, Runnable task);
  }

  /** A pause between two streams; the seam a suite skips. */
  @FunctionalInterface
  interface Pause {
    void pause(Duration duration) throws InterruptedException;
  }

  private final DockerCommand docker;
  private final ContainerEvents.Stream stream;
  private final Supplier<Optional<String>> image;
  private final RunnerIdentity identity;
  private final String runnerId;
  private final Scheduler scheduler;
  private final Pause pause;
  private final ScheduledThreadPoolExecutor executor;

  private final java.util.function.LongSupplier nowSeconds;

  private volatile boolean closed;
  private Thread thread;
  private int helpers;

  /** Where the next stream starts: null for "sweep, then from now". */
  private Long since;

  UdpConntrackSweep(
      DockerCommand docker,
      ContainerEvents.Stream stream,
      Supplier<Optional<String>> image,
      RunnerIdentity identity,
      String runnerId) {
    this.docker = docker;
    this.stream = stream;
    this.image = image;
    this.identity = identity;
    this.runnerId = runnerId;
    this.executor =
        new ScheduledThreadPoolExecutor(
            1,
            r -> {
              Thread t = new Thread(r, "system-runner-conntrack");
              t.setDaemon(true);
              return t;
            });
    executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    this.scheduler =
        (delay, task) -> {
          try {
            executor.schedule(task, delay.toMillis(), TimeUnit.MILLISECONDS);
          } catch (RejectedExecutionException closing) {
            // On the way out.
          }
        };
    this.pause = duration -> Thread.sleep(duration.toMillis());
    this.nowSeconds = () -> System.currentTimeMillis() / 1000;
  }

  /** With the scheduler and the pause as seams: for the suite only. */
  UdpConntrackSweep(
      DockerCommand docker,
      ContainerEvents.Stream stream,
      Supplier<Optional<String>> image,
      RunnerIdentity identity,
      String runnerId,
      Scheduler scheduler,
      Pause pause,
      java.util.function.LongSupplier nowSeconds) {
    this.docker = docker;
    this.stream = stream;
    this.image = image;
    this.identity = identity;
    this.runnerId = runnerId;
    this.scheduler = scheduler;
    this.pause = pause;
    this.nowSeconds = nowSeconds;
    this.executor = null;
  }

  /** Start the reader on a daemon thread of its own; a second call does nothing. */
  synchronized void start() {
    if (thread != null || closed) {
      return;
    }
    thread = new Thread(this::runSafely, "system-runner-conntrack-events");
    thread.setDaemon(true);
    thread.start();
  }

  void close() {
    closed = true;
    Thread t;
    synchronized (this) {
      t = thread;
    }
    if (executor != null) {
      executor.shutdownNow();
    }
    if (t != null) {
      t.interrupt();
    }
  }

  private void runSafely() {
    try {
      run();
    } catch (InterruptedException e) {
      // closing
    } catch (RuntimeException | Error e) {
      LOG.warnf("system-runner stopped clearing stale UDP conntrack entries: %s", e.toString());
    }
  }

  /** The loop: {@link #once} until {@link #close}, pausing after a stream that failed. */
  void run() throws InterruptedException {
    while (!closed) {
      boolean renewed = once();
      if (closed) {
        return;
      }
      if (!renewed) {
        pause.pause(RESTART_PAUSE);
      }
    }
  }

  /**
   * One subscription: the sweep of every running container unless the last stream ended by its
   * hold, then the stream until it ends. Answers whether it ended by its hold.
   */
  boolean once() {
    Long from = since;
    if (from == null) {
      sweepRunning();
    }
    ContainerProcess.Result result;
    try {
      result = stream.run(eventsArgv(docker.binary(), from), HOLD, this::startedSafely);
    } catch (RuntimeException e) {
      result = new ContainerProcess.Result(-1, String.valueOf(e.getMessage()), false, false);
    }
    if (result.timedOut()) {
      since = nowSeconds.getAsLong() - 1;
      return true;
    }
    since = null;
    if (!closed) {
      LOG.debugf(
          "system-runner's docker events stream for UDP publishes ended: exit %d, %s",
          result.exitCode(), result.output());
    }
    return false;
  }

  /** The stream's argv; {@code since} a Unix second, or null for "from now". */
  static List<String> eventsArgv(String binary, Long since) {
    List<String> argv =
        new ArrayList<>(
            List.of(binary, "events", "--filter", "type=container", "--filter", "event=start"));
    if (since != null) {
      argv.add("--since");
      argv.add(Long.toString(since));
    }
    argv.add("--format");
    argv.add(EVENTS_FORMAT);
    return List.copyOf(argv);
  }

  private void sweepRunning() {
    RunnerDocker.Result listed;
    try {
      listed = docker.run(List.of(docker.binary(), "ps", "-q", "--no-trunc"));
    } catch (RuntimeException e) {
      LOG.warnf("system-runner could not list containers for UDP publishes: %s", e.getMessage());
      return;
    }
    if (!listed.ok()) {
      LOG.warnf(
          "system-runner could not list containers for UDP publishes: %s",
          LeaseLauncher.brief(listed.detail()));
      return;
    }
    for (String line : lines(listed.stdout())) {
      startedSafely(line);
    }
  }

  private void startedSafely(String line) {
    try {
      started(line);
    } catch (RuntimeException e) {
      LOG.warnf("system-runner could not check %s for UDP publishes: %s", line, e.getMessage());
    }
  }

  /**
   * One started container: its host UDP ports, the bridge's subnet, and a helper per port now and
   * on {@link #SCHEDULE}. Answers the ports acted on.
   */
  List<Integer> started(String line) {
    String id = line == null ? "" : line.strip();
    if (!CONTAINER_ID.matcher(id).matches()) {
      return List.of();
    }
    RunnerDocker.Result inspected =
        docker.run(DockerArgv.inspectTypeContainerFormat(docker.binary(), id, PORTS_FORMAT));
    if (!inspected.ok()) {
      LOG.debugf("system-runner could not inspect %s for UDP publishes: %s", id,
          inspected.detail());
      return List.of();
    }
    List<Integer> ports = udpHostPorts(inspected.stdout());
    if (ports.isEmpty()) {
      return List.of();
    }
    Optional<String> subnet = gwbridgeSubnet();
    if (subnet.isEmpty()) {
      return List.of();
    }
    String brief = id.substring(0, 12);
    for (int port : ports) {
      for (Duration delay : SCHEDULE) {
        scheduler.schedule(delay, () -> clearSafely(brief, port, subnet.get()));
      }
    }
    return ports;
  }

  /** {@code docker_gwbridge}'s first subnet; empty, quietly, on a node without it. */
  private Optional<String> gwbridgeSubnet() {
    RunnerDocker.Result inspected =
        docker.run(SwarmArgv.networkInspect(docker.binary(), GWBRIDGE, SUBNET_FORMAT));
    if (!inspected.ok()) {
      LOG.debugf("system-runner's node has no %s: %s", GWBRIDGE, inspected.detail());
      return Optional.empty();
    }
    String subnet = inspected.stdout() == null ? "" : inspected.stdout().strip();
    if (!cidr(subnet)) {
      LOG.warnf("system-runner read no usable subnet of %s: \"%s\"", GWBRIDGE, brief(subnet));
      return Optional.empty();
    }
    return Optional.of(subnet);
  }

  private void clearSafely(String container, int port, String subnet) {
    if (closed) {
      return;
    }
    try {
      clear(container, port, subnet);
    } catch (RuntimeException e) {
      LOG.warnf(
          "system-runner could not clear UDP conntrack entries from port %d: %s",
          port, e.getMessage());
    }
  }

  private void clear(String container, int port, String subnet) {
    Optional<String> own = image.get();
    if (own.isEmpty()) {
      LOG.warnf(
          "system-runner cannot clear UDP conntrack entries from port %d: it knows no image of its"
              + " own",
          port);
      return;
    }
    int n;
    synchronized (this) {
      n = ++helpers;
    }
    RunnerDocker.Result result =
        docker.run(helperArgv(docker.binary(), identity, runnerId, own.get(), n, port, subnet));
    Optional<Integer> deleted = deleted(result);
    if (deleted.isPresent()) {
      LOG.infof(
          "system-runner cleared %d UDP conntrack entries from port %d in %s (container %s)",
          deleted.get(), port, subnet, container);
    } else {
      LOG.warnf(
          "system-runner could not clear UDP conntrack entries from port %d in %s: exit %d%s, %s",
          port,
          subnet,
          result.exitCode(),
          result.timedOut() ? " (timed out)" : "",
          LeaseLauncher.brief(result.detail()));
    }
  }

  /**
   * The count {@code conntrack -D} reports, also on its exit 1 for "0 flow entries have been
   * deleted"; empty for any other failure.
   */
  static Optional<Integer> deleted(RunnerDocker.Result result) {
    if (result.timedOut()) {
      return Optional.empty();
    }
    String text = (result.stdout() == null ? "" : result.stdout()) + "\n"
        + (result.stderr() == null ? "" : result.stderr());
    Matcher m = DELETED.matcher(text);
    Integer count = null;
    while (m.find()) {
      try {
        count = Integer.parseInt(m.group(1));
      } catch (NumberFormatException e) {
        return Optional.empty();
      }
    }
    if (count == null) {
      return Optional.empty();
    }
    if (result.exitCode() == 0 || (result.exitCode() == 1 && count == 0)) {
      return Optional.of(count);
    }
    return Optional.empty();
  }

  /**
   * {@code docker run --rm --name <helper>-<n> --label <owner> --privileged --network host
   * --entrypoint conntrack <image> -D -p udp --orig-port-src <port> -s <subnet>}.
   *
   * @throws IllegalArgumentException for a port or subnet that is not one
   */
  static List<String> helperArgv(
      String binary,
      RunnerIdentity identity,
      String runnerId,
      String image,
      int n,
      int port,
      String subnet) {
    if (port < 1 || port > 65535) {
      throw new IllegalArgumentException("not a port: " + port);
    }
    if (!cidr(subnet)) {
      throw new IllegalArgumentException("not a subnet: " + brief(String.valueOf(subnet)));
    }
    return HostRunArgv.render(
        binary,
        HostRunSpec.removed(image)
            .name(identity.nodeName(runnerId, PURPOSE) + "-" + n)
            .label(identity.ownerLabel(), runnerId)
            .privileged()
            .network("host")
            .entrypoint("conntrack")
            .args(
                "-D", "-p", "udp", "--orig-port-src", Integer.toString(port), "-s", subnet)
            .build());
  }

  /**
   * The host ports of every {@code <port>/udp} key in {@link #PORTS_FORMAT}'s output, each once
   * and in order; anything that is not exactly that shape is skipped.
   */
  static List<Integer> udpHostPorts(String output) {
    TreeSet<Integer> ports = new TreeSet<>();
    if (output == null) {
      return List.of();
    }
    for (String group : output.split(";")) {
      int eq = group.indexOf('=');
      if (eq < 0) {
        continue;
      }
      String key = group.substring(0, eq).strip();
      if (!key.endsWith("/udp") || port(key.substring(0, key.length() - 4)).isEmpty()) {
        continue;
      }
      for (String host : group.substring(eq + 1).strip().split("\\s+")) {
        port(host).ifPresent(ports::add);
      }
    }
    return new ArrayList<>(ports);
  }

  /** An integer 1–65535 written plainly, or empty. */
  static Optional<Integer> port(String text) {
    if (text == null || !PORT.matcher(text).matches()) {
      return Optional.empty();
    }
    int value = Integer.parseInt(text);
    return value <= 65535 ? Optional.of(value) : Optional.empty();
  }

  /** An IPv4 CIDR with octets 0–255 and a prefix 0–32, or an IPv6 one with a prefix 0–128. */
  static boolean cidr(String text) {
    if (text == null) {
      return false;
    }
    Matcher v4 = IPV4_CIDR.matcher(text);
    if (v4.matches()) {
      for (int i = 1; i <= 4; i++) {
        if (Integer.parseInt(v4.group(i)) > 255) {
          return false;
        }
      }
      return Integer.parseInt(v4.group(5)) <= 32;
    }
    Matcher v6 = IPV6_CIDR.matcher(text);
    if (!v6.matches() || Integer.parseInt(v6.group(1)) > 128) {
      return false;
    }
    try {
      // ofLiteral parses only: a literal never reaches a resolver.
      return InetAddress.ofLiteral(text.substring(0, text.indexOf('/'))) instanceof Inet6Address;
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  private static List<String> lines(String output) {
    return output == null
        ? List.of()
        : output.lines().map(String::strip).filter(l -> !l.isEmpty()).toList();
  }

  private static String brief(String text) {
    return text.length() > 60 ? text.substring(0, 60) : text;
  }
}
