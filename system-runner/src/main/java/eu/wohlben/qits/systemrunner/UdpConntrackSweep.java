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
 *   <li>ONE helper per container and slot, from the runner's own image ({@link #helperArgv}:
 *       {@code docker run --rm --privileged --network host --entrypoint /bin/sh <image> -c
 *       <SCRIPT> sh <subnet> <port>…}), which runs {@code conntrack -D -p udp --orig-port-src
 *       <port> -s <subnet>} per port, at the start and again after {@link #SCHEDULE}'s delays,
 *       since the old task's flows may be re-made while the new one comes up. The deleted count is
 *       logged at INFO; a failure is a WARN.
 * </ol>
 *
 * <p><b>Bounded</b>, so a port range or a crash loop cannot flood the node with privileged
 * helpers: at most {@link #MAX_PORTS} ports per container (the lowest; one WARN names the
 * container and its count); a (port, subnet, slot) already queued is not queued again; at most
 * {@link #MAX_QUEUED} slots wait, and one more is dropped with a WARN; and a container id is acted
 * on at most once per {@link #MIN_INTERVAL}. Helpers run one at a time, on one thread.
 *
 * <p>The ports (integers 1–65535) and the subnet (an IPv4 or IPv6 CIDR) are checked before they
 * reach an argv, and each is one argument after the fixed {@link #SCRIPT}, which reads them as
 * {@code "$1"} and {@code "$@"} and never as script text. {@code --privileged} rather than {@code
 * --cap-add NET_ADMIN} because the driver's host-run spec has no {@code --cap-add}; the helper has
 * no mount. Never throws.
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

  /** The most ports acted on per container: the lowest this many. */
  static final int MAX_PORTS = 16;

  /** The most helper slots waiting at once; one more is dropped with a WARN. */
  static final int MAX_QUEUED = 32;

  /** A container id is acted on at most once in this time: a crash loop is not a helper loop. */
  static final Duration MIN_INTERVAL = Duration.ofSeconds(10);

  /**
   * The helper's script: {@code $1} the subnet, the rest the ports. One {@code qits-conntrack
   * <port> <exit> <conntrack's summary>} line per port.
   */
  static final String SCRIPT =
      """
      s=$1; shift
      for p in "$@"; do
        out=$(conntrack -D -p udp --orig-port-src "$p" -s "$s" 2>&1 >/dev/null)
        echo "qits-conntrack $p $? $out"
      done
      """;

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
  private static final Pattern RESULT_LINE = Pattern.compile("qits-conntrack ([0-9]{1,5}) ([0-9]{1,3}) (.*)");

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

  private final java.util.function.LongSupplier nowMillis;

  private volatile boolean closed;
  private Thread thread;
  private int helpers;

  /** (port, subnet, slot) keys queued and not yet run; guarded by {@code this}. */
  private final java.util.Set<String> queued = new java.util.HashSet<>();

  /** Slots queued and not yet run; guarded by {@code this}. */
  private int waiting;

  /** When each container id was last acted on, in millis; guarded by {@code this}. */
  private final java.util.Map<String, Long> lastActed = new java.util.HashMap<>();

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
    this.nowMillis = System::currentTimeMillis;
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
      java.util.function.LongSupplier nowMillis) {
    this.docker = docker;
    this.stream = stream;
    this.image = image;
    this.identity = identity;
    this.runnerId = runnerId;
    this.scheduler = scheduler;
    this.pause = pause;
    this.nowMillis = nowMillis;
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
      since = nowMillis.getAsLong() / 1000 - 1;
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
   * One started container: its host UDP ports (at most {@link #MAX_PORTS}), the bridge's subnet,
   * and one helper per {@link #SCHEDULE} slot for the ports not already queued there. Answers the
   * ports acted on.
   */
  List<Integer> started(String line) {
    String id = line == null ? "" : line.strip();
    if (!CONTAINER_ID.matcher(id).matches()) {
      return List.of();
    }
    String brief = id.substring(0, 12);
    if (!admit(id)) {
      LOG.debugf(
          "system-runner skips %s for UDP publishes: acted on it less than %ds ago",
          brief, MIN_INTERVAL.toSeconds());
      return List.of();
    }
    RunnerDocker.Result inspected =
        docker.run(DockerArgv.inspectTypeContainerFormat(docker.binary(), id, PORTS_FORMAT));
    if (!inspected.ok()) {
      LOG.debugf("system-runner could not inspect %s for UDP publishes: %s", id,
          inspected.detail());
      return List.of();
    }
    List<Integer> all = udpHostPorts(inspected.stdout());
    if (all.isEmpty()) {
      return List.of();
    }
    List<Integer> ports = all;
    if (all.size() > MAX_PORTS) {
      ports = List.copyOf(all.subList(0, MAX_PORTS));
      LOG.warnf(
          "system-runner clears stale UDP conntrack entries of container %s for its lowest %d of"
              + " %d published UDP ports only (%d-%d)",
          brief, MAX_PORTS, all.size(), ports.getFirst(), ports.getLast());
    }
    Optional<String> subnet = gwbridgeSubnet();
    if (subnet.isEmpty()) {
      return List.of();
    }
    List<Integer> acted = new ArrayList<>();
    for (int slot = 0; slot < SCHEDULE.size(); slot++) {
      List<Integer> slotPorts = enqueue(brief, ports, subnet.get(), slot);
      for (int port : slotPorts) {
        if (!acted.contains(port)) {
          acted.add(port);
        }
      }
    }
    return acted;
  }

  /** Whether {@code container} may be acted on now: not within {@link #MIN_INTERVAL} of the last. */
  private synchronized boolean admit(String container) {
    long now = nowMillis.getAsLong();
    Long last = lastActed.get(container);
    if (last != null && now - last < MIN_INTERVAL.toMillis()) {
      return false;
    }
    if (lastActed.size() > 256) {
      lastActed.values().removeIf(at -> now - at >= MIN_INTERVAL.toMillis());
    }
    lastActed.put(container, now);
    return true;
  }

  /**
   * Queue slot {@code slot} for the ports not already queued there with this subnet; answers them.
   * None left, or {@link #MAX_QUEUED} slots waiting, queues nothing (the latter with a WARN).
   */
  private List<Integer> enqueue(String container, List<Integer> ports, String subnet, int slot) {
    List<Integer> fresh = new ArrayList<>();
    synchronized (this) {
      for (int port : ports) {
        if (!queued.contains(key(port, subnet, slot))) {
          fresh.add(port);
        }
      }
      if (fresh.isEmpty()) {
        return List.of();
      }
      if (waiting >= MAX_QUEUED) {
        LOG.warnf(
            "system-runner drops a UDP conntrack sweep of container %s (ports %s): %d sweeps"
                + " already wait",
            container, fresh, waiting);
        return List.of();
      }
      waiting++;
      for (int port : fresh) {
        queued.add(key(port, subnet, slot));
      }
    }
    List<Integer> run = List.copyOf(fresh);
    scheduler.schedule(SCHEDULE.get(slot), () -> runSlot(container, run, subnet, slot));
    return run;
  }

  private static String key(int port, String subnet, int slot) {
    return port + "|" + subnet + "|" + slot;
  }

  private void runSlot(String container, List<Integer> ports, String subnet, int slot) {
    synchronized (this) {
      waiting--;
      for (int port : ports) {
        queued.remove(key(port, subnet, slot));
      }
    }
    if (closed) {
      return;
    }
    try {
      clear(container, ports, subnet);
    } catch (RuntimeException e) {
      LOG.warnf(
          "system-runner could not clear UDP conntrack entries from ports %s: %s",
          ports, e.getMessage());
    }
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

  private void clear(String container, List<Integer> ports, String subnet) {
    Optional<String> own = image.get();
    if (own.isEmpty()) {
      LOG.warnf(
          "system-runner cannot clear UDP conntrack entries from ports %s: it knows no image of"
              + " its own",
          ports);
      return;
    }
    int n;
    synchronized (this) {
      n = ++helpers;
    }
    RunnerDocker.Result result =
        docker.run(helperArgv(docker.binary(), identity, runnerId, own.get(), n, ports, subnet));
    Outcome outcome = outcome(result, ports);
    if (outcome.deleted() > 0 || outcome.failed().isEmpty()) {
      LOG.infof(
          "system-runner cleared %d UDP conntrack entries from ports %s in %s (container %s)",
          outcome.deleted(), outcome.cleared(), subnet, container);
    }
    if (!outcome.failed().isEmpty()) {
      LOG.warnf(
          "system-runner could not clear UDP conntrack entries from ports %s in %s: exit %d%s, %s",
          outcome.failed(),
          subnet,
          result.exitCode(),
          result.timedOut() ? " (timed out)" : "",
          LeaseLauncher.brief(result.detail()));
    }
  }

  /** What one helper did: entries deleted, ports cleared, ports that failed. */
  record Outcome(int deleted, List<Integer> cleared, List<Integer> failed) {}

  /**
   * The helper's {@code qits-conntrack} lines read per port: a port counts as cleared on exit 0
   * with its count, or exit 1 with "0 flow entries have been deleted" (conntrack's answer for
   * none); every port asked without such a line has failed.
   */
  static Outcome outcome(RunnerDocker.Result result, List<Integer> ports) {
    int deleted = 0;
    List<Integer> cleared = new ArrayList<>();
    if (!result.timedOut() && result.stdout() != null) {
      for (String line : result.stdout().lines().toList()) {
        Matcher m = RESULT_LINE.matcher(line.strip());
        if (!m.matches()) {
          continue;
        }
        int port = Integer.parseInt(m.group(1));
        int exit = Integer.parseInt(m.group(2));
        Matcher count = DELETED.matcher(m.group(3));
        if (!ports.contains(port) || cleared.contains(port) || !count.find()) {
          continue;
        }
        int n;
        try {
          n = Integer.parseInt(count.group(1));
        } catch (NumberFormatException e) {
          continue;
        }
        if (exit == 0 || (exit == 1 && n == 0)) {
          cleared.add(port);
          deleted += n;
        }
      }
    }
    List<Integer> failed = ports.stream().filter(p -> !cleared.contains(p)).toList();
    return new Outcome(deleted, List.copyOf(cleared), failed);
  }

  /**
   * {@code docker run --rm --name <helper>-<n> --label <owner> --privileged --network host
   * --entrypoint /bin/sh <image> -c <SCRIPT> sh <subnet> <port>…}.
   *
   * @throws IllegalArgumentException for no port, more than {@link #MAX_PORTS}, a port or a subnet
   *     that is not one
   */
  static List<String> helperArgv(
      String binary,
      RunnerIdentity identity,
      String runnerId,
      String image,
      int n,
      List<Integer> ports,
      String subnet) {
    if (ports == null || ports.isEmpty() || ports.size() > MAX_PORTS) {
      throw new IllegalArgumentException("between 1 and " + MAX_PORTS + " ports, not " + ports);
    }
    if (!cidr(subnet)) {
      throw new IllegalArgumentException("not a subnet: " + brief(String.valueOf(subnet)));
    }
    List<String> args = new ArrayList<>(List.of("-c", SCRIPT, "sh", subnet));
    for (Integer port : ports) {
      if (port == null || port < 1 || port > 65535) {
        throw new IllegalArgumentException("not a port: " + port);
      }
      args.add(Integer.toString(port));
    }
    return HostRunArgv.render(
        binary,
        HostRunSpec.removed(image)
            .name(identity.nodeName(runnerId, PURPOSE) + "-" + n)
            .label(identity.ownerLabel(), runnerId)
            .privileged()
            .network("host")
            .entrypoint("/bin/sh")
            .args(args)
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
