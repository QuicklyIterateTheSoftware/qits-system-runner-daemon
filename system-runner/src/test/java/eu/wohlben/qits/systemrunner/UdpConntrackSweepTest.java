package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.containers.driver.docker.ContainerProcess;
import eu.wohlben.qits.runner.toolkit.DockerCommand;
import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link UdpConntrackSweep} against a scripted docker (qits-3554): the helper's argv, the ports read
 * off odd and hostile inspect output, the three runs per port, the sweep at (re)subscribe, and no
 * effect on a node without {@code docker_gwbridge} or without a UDP publish.
 */
class UdpConntrackSweepTest {

  private static final String RUNNER = "28272007-0418-45c1-97f3-6505a89c6502";
  private static final String IMAGE = "registry.qits.example.eu/qits/qits-system-runner:2026.1208.1";
  private static final String GATEWAY = "a".repeat(64);
  private static final String OTHER = "b".repeat(64);

  private final Map<String, RunnerDocker.Result> answers = new LinkedHashMap<>();
  private final List<List<String>> calls = new ArrayList<>();
  private final List<Duration> scheduled = new ArrayList<>();
  private final List<Runnable> tasks = new ArrayList<>();
  private final List<List<String>> streams = new ArrayList<>();
  private final List<ContainerProcess.Result> streamResults = new ArrayList<>();
  private final List<List<String>> streamLines = new ArrayList<>();

  private UdpConntrackSweep sweep;

  @BeforeEach
  void setUp() {
    sweep =
        new UdpConntrackSweep(
            DockerCommand.of(
                "docker",
                Duration.ofSeconds(7),
                (argv, deadline) -> {
                  calls.add(argv);
                  String joined = String.join(" ", argv);
                  for (Map.Entry<String, RunnerDocker.Result> a : answers.entrySet()) {
                    if (joined.contains(a.getKey())) {
                      return a.getValue();
                    }
                  }
                  return new RunnerDocker.Result(1, "", "Error: No such object", false, false);
                }),
            (argv, deadline, line) -> {
              streams.add(argv);
              int i = streams.size() - 1;
              if (i < streamLines.size()) {
                streamLines.get(i).forEach(line);
              }
              return i < streamResults.size()
                  ? streamResults.get(i)
                  : new ContainerProcess.Result(1, "Cannot connect", false, false);
            },
            () -> Optional.of(IMAGE),
            SystemRunnerIdentity.IDENTITY,
            RUNNER,
            (delay, task) -> {
              scheduled.add(delay);
              tasks.add(task);
            },
            duration -> {},
            () -> now);
  }

  /** The clock the sweep reads, in millis; tests move it. */
  private long now = 1_765_000_000_000L;

  private void answer(String part, int code, String out, String err) {
    answers.put(part, new RunnerDocker.Result(code, out, err, false, false));
  }

  /** A swarm node whose gateway publishes 47812/udp in host mode, as docker 29 inspects it. */
  private void gatewayNode() {
    answer("ps -q", 0, GATEWAY + "\n" + OTHER + "\n", "");
    answer(GATEWAY, 0, "47812/udp=47812 47812 ;8080/tcp=;", "");
    answer(OTHER, 0, "8080/tcp=8080 ;", "");
    answer("docker_gwbridge", 0, "172.18.0.0/16\n", "");
    answer(
        "/bin/sh",
        0,
        "qits-conntrack 47812 0 conntrack v1.4.9 (conntrack-tools): 2 flow entries have been"
            + " deleted.\n",
        "");
  }

  // ---- the helper's argv -----------------------------------------------------------------------

  @Test
  void theHelperIsTheRunnersImageOnTheHostNetworkWithSubnetAndPortsAsSeparateArguments() {
    assertEquals(
        List.of(
            "docker",
            "run",
            "--rm",
            "--name",
            "qits-system-runner-conntrack-28272007-3",
            "--label",
            SystemRunnerIdentity.IDENTITY.ownerLabel() + "=" + RUNNER,
            "--privileged",
            "--network",
            "host",
            "--entrypoint",
            "/bin/sh",
            IMAGE,
            "-c",
            UdpConntrackSweep.SCRIPT,
            "sh",
            "172.18.0.0/16",
            "47812",
            "5353"),
        UdpConntrackSweep.helperArgv(
            "docker",
            SystemRunnerIdentity.IDENTITY,
            RUNNER,
            IMAGE,
            3,
            List.of(47812, 5353),
            "172.18.0.0/16"));
    assertFalse(UdpConntrackSweep.SCRIPT.contains("172.18"), "values never enter the script");
  }

  @Test
  void theHelperRefusesAPortOrSubnetThatIsNotOne() {
    for (List<Integer> ports :
        List.of(List.of(0), List.of(-1), List.of(65536), List.<Integer>of(), range(1, 17))) {
      assertThrows(
          IllegalArgumentException.class,
          () ->
              UdpConntrackSweep.helperArgv(
                  "docker", SystemRunnerIdentity.IDENTITY, RUNNER, IMAGE, 1, ports, "10.0.0.0/8"),
          ports::toString);
    }
    for (String subnet :
        new String[] {
          null, "", "172.18.0.0", "172.18.0.0/33", "300.1.1.1/8", "172.18.0.0/16; rm -rf /",
          "-F", "172.18.0.0/16 -D", "fd00::/129", "::::::::::/64", "$(id)/8"
        }) {
      assertThrows(
          IllegalArgumentException.class,
          () ->
              UdpConntrackSweep.helperArgv(
                  "docker", SystemRunnerIdentity.IDENTITY, RUNNER, IMAGE, 1, List.of(47812),
                  subnet),
          String.valueOf(subnet));
    }
    assertTrue(UdpConntrackSweep.cidr("fd00:1::/64"));
    assertTrue(UdpConntrackSweep.cidr("0.0.0.0/0"));
  }

  private static List<Integer> range(int from, int to) {
    List<Integer> ports = new ArrayList<>();
    for (int p = from; p <= to; p++) {
      ports.add(p);
    }
    return ports;
  }

  // ---- reading the ports -----------------------------------------------------------------------

  @Test
  void theHostPortsOfUdpKeysAreReadOnceEachAndInOrder() {
    assertEquals(
        List.of(47812), UdpConntrackSweep.udpHostPorts("47812/udp=47812 47812 ;8080/tcp=;"));
    assertEquals(
        List.of(53, 5353),
        UdpConntrackSweep.udpHostPorts("53/udp=5353 ;53/tcp=53 ;5300/udp=53 ;"),
        "the host port, not the container port; tcp ignored");
    assertEquals(List.of(), UdpConntrackSweep.udpHostPorts("53/udp=;"), "exposed, not published");
    assertEquals(List.of(), UdpConntrackSweep.udpHostPorts(""));
    assertEquals(List.of(), UdpConntrackSweep.udpHostPorts(null));
  }

  @Test
  void oddOrHostileInspectOutputYieldsNoPort() {
    assertEquals(
        List.of(),
        UdpConntrackSweep.udpHostPorts(
            "47812/udp=0 65536 99999999999 -1 +53 053 4e4 47812x ;"
                + "x/udp=53 ;/udp=53 ;53/udpx=53 ;53/UDP=53 ;"
                + "53/udp53 ;<no value>;=;;;"));
    assertEquals(
        List.of(500),
        UdpConntrackSweep.udpHostPorts("500/udp=500 $(reboot) ;`id`/udp=1 ;"),
        "only the well-formed host port survives");
    assertEquals(Optional.of(65535), UdpConntrackSweep.port("65535"));
    assertEquals(Optional.empty(), UdpConntrackSweep.port("65536"));
    assertEquals(Optional.empty(), UdpConntrackSweep.port("0"));
  }

  @Test
  void theOutcomeIsReadPerPortIncludingConntracksExitOneForNone() {
    UdpConntrackSweep.Outcome outcome =
        UdpConntrackSweep.outcome(
            new RunnerDocker.Result(
                0,
                "qits-conntrack 47812 0 conntrack v1.4.9 (conntrack-tools): 3 flow entries have"
                    + " been deleted.\n"
                    + "qits-conntrack 5353 1 conntrack v1.4.9 (conntrack-tools): 0 flow entries"
                    + " have been deleted.\n"
                    + "qits-conntrack 9999 1 conntrack v1.4.9: Operation failed: not permitted\n"
                    + "qits-conntrack 1234 0 9 flow entries have been deleted\n",
                "",
                false,
                false),
            List.of(47812, 5353, 9999, 4444));
    assertEquals(3, outcome.deleted(), "a port not asked about counts nothing");
    assertEquals(List.of(47812, 5353), outcome.cleared());
    assertEquals(List.of(9999, 4444), outcome.failed(), "a failure, and a port with no line");
    assertEquals(
        List.of(47812),
        UdpConntrackSweep.outcome(new RunnerDocker.Result(-1, "", "", true, false), List.of(47812))
            .failed());
  }

  // ---- the schedule ----------------------------------------------------------------------------

  @Test
  void aStartedUdpPublisherIsClearedNowAndAfterTenAndSixtySeconds() {
    gatewayNode();

    assertEquals(List.of(47812), sweep.started(GATEWAY));
    assertEquals(
        List.of(Duration.ZERO, Duration.ofSeconds(10), Duration.ofSeconds(60)), scheduled);
    tasks.forEach(Runnable::run);
    List<List<String>> helpers = helpers();
    assertEquals(3, helpers.size(), calls::toString);
    for (int i = 0; i < 3; i++) {
      assertEquals(
          UdpConntrackSweep.helperArgv(
              "docker", SystemRunnerIdentity.IDENTITY, RUNNER, IMAGE, i + 1, List.of(47812),
              "172.18.0.0/16"),
          helpers.get(i));
    }
  }

  @Test
  void aContainerWithoutAUdpPublishAsksNothingFurther() {
    gatewayNode();

    assertEquals(List.of(), sweep.started(OTHER));
    assertTrue(scheduled.isEmpty());
    assertTrue(calls.stream().noneMatch(c -> c.contains("docker_gwbridge")), calls::toString);
  }

  @Test
  void aNodeWithoutDockerGwbridgeDoesNothing() {
    gatewayNode();
    answer("docker_gwbridge", 1, "", "Error response from daemon: network docker_gwbridge not found");

    assertEquals(List.of(), sweep.started(GATEWAY));
    assertTrue(scheduled.isEmpty());
  }

  @Test
  void anEventLineThatIsNoContainerIdIsIgnored() {
    gatewayNode();

    assertEquals(List.of(), sweep.started("Cannot connect to the Docker daemon"));
    assertEquals(List.of(), sweep.started(GATEWAY + " --rm"));
    assertTrue(calls.isEmpty(), calls::toString);
  }

  @Test
  void aFailingHelperIsAWarningAndTheOtherRunsStillHappen() {
    gatewayNode();
    answer("/bin/sh", 125, "", "docker: Error response from daemon: no such image");

    sweep.started(GATEWAY);
    tasks.forEach(Runnable::run);

    assertEquals(3, helpers().size());
  }

  private List<List<String>> helpers() {
    return calls.stream().filter(c -> c.contains("/bin/sh")).toList();
  }

  // ---- bounds (port ranges, repeats, crash loops) ----------------------------------------------

  @Test
  void aPortRangeIsCappedToItsLowestPortsInOneHelperPerSlot() {
    gatewayNode();
    StringBuilder range = new StringBuilder();
    for (int p = 10000; p <= 20000; p++) {
      range.append(p).append("/udp=").append(p).append(" ;");
    }
    answer(GATEWAY, 0, range.toString(), "");

    List<Integer> acted = sweep.started(GATEWAY);

    assertEquals(range(10000, 10015), acted, "the lowest " + UdpConntrackSweep.MAX_PORTS);
    assertEquals(3, scheduled.size(), "one helper per slot, not one per port");
    tasks.forEach(Runnable::run);
    List<List<String>> helpers = helpers();
    assertEquals(3, helpers.size());
    List<String> first = helpers.getFirst();
    assertEquals(
        range(10000, 10015).stream().map(String::valueOf).toList(),
        first.subList(first.size() - 16, first.size()));
  }

  @Test
  void aPortAlreadyQueuedForASlotIsNotQueuedAgain() {
    gatewayNode();
    answer(OTHER, 0, "47812/udp=47812 ;5353/udp=5353 ;", "");

    sweep.started(GATEWAY);
    List<Integer> second = sweep.started(OTHER);

    assertEquals(List.of(5353), second, "47812 waits in every slot already");
    assertEquals(6, scheduled.size());
    tasks.forEach(Runnable::run);
    List<List<String>> helpers = helpers();
    assertEquals("47812", helpers.get(0).getLast());
    assertEquals("5353", helpers.get(3).getLast());
    assertFalse(helpers.get(3).contains("47812"), helpers.get(3)::toString);

    // Run, the keys are free again.
    now += UdpConntrackSweep.MIN_INTERVAL.toMillis();
    assertEquals(List.of(47812), sweep.started(GATEWAY));
  }

  @Test
  void theQueueIsBoundedAndASlotBeyondItIsDropped() {
    gatewayNode();
    // Distinct containers with distinct ports, never run: the queue fills.
    int containers = UdpConntrackSweep.MAX_QUEUED / 3 + 2;
    for (int i = 0; i < containers; i++) {
      String id = String.format("%064x", i + 1);
      answer(id, 0, (20000 + i) + "/udp=" + (20000 + i) + " ;", "");
      sweep.started(id);
    }

    assertEquals(UdpConntrackSweep.MAX_QUEUED, scheduled.size());
  }

  @Test
  void aCrashLoopingContainerIsActedOnAtMostOncePerInterval() {
    gatewayNode();

    assertEquals(List.of(47812), sweep.started(GATEWAY));
    tasks.forEach(Runnable::run);
    for (int i = 0; i < 5; i++) {
      now += 1_000;
      assertEquals(List.of(), sweep.started(GATEWAY), "start " + i + " within the interval");
    }
    assertEquals(3, scheduled.size());
    assertEquals(
        1,
        calls.stream().filter(c -> c.contains(GATEWAY)).count(),
        "not even inspected again");

    now += UdpConntrackSweep.MIN_INTERVAL.toMillis();
    assertEquals(List.of(47812), sweep.started(GATEWAY));
    assertEquals(6, scheduled.size());
  }

  // ---- (re)subscribing -------------------------------------------------------------------------

  @Test
  void aFirstStreamSweepsEveryRunningContainerThenActsOnEachStartItDelivers() {
    gatewayNode();
    streamLines.add(List.of(GATEWAY));
    streamResults.add(new ContainerProcess.Result(1, "Cannot connect", false, false));

    assertFalse(sweep.once(), "a stream that failed is no renewal");

    assertEquals(
        List.of(
            "docker", "events", "--filter", "type=container", "--filter", "event=start",
            "--format", "{{.Actor.ID}}"),
        streams.getFirst());
    assertTrue(calls.getFirst().containsAll(List.of("ps", "-q")), calls::toString);
    assertEquals(
        3, scheduled.size(), "the sweep's three runs; the event right after it is rate-limited");
    tasks.forEach(Runnable::run);
    now += UdpConntrackSweep.MIN_INTERVAL.toMillis();
    streamLines.add(List.of(GATEWAY));
    streamResults.add(new ContainerProcess.Result(1, "Cannot connect", false, false));
    sweep.once();
    assertEquals(6, scheduled.size(), "a later start is acted on");
  }

  @Test
  void aStreamEndedByItsHoldIsRenewedFromItsEndWithoutASweepAndAFailedOneSweepsAgain() {
    gatewayNode();
    streamResults.add(new ContainerProcess.Result(-1, "", true, false));
    streamResults.add(new ContainerProcess.Result(1, "Cannot connect", false, false));

    assertTrue(sweep.once(), "ended by its hold");
    int psAfterFirst = (int) calls.stream().filter(c -> c.contains("ps")).count();
    assertFalse(sweep.once());
    assertEquals(
        List.of(
            "docker", "events", "--filter", "type=container", "--filter", "event=start",
            "--since", "1764999999", "--format", "{{.Actor.ID}}"),
        streams.get(1));
    assertEquals(
        psAfterFirst,
        (int) calls.stream().filter(c -> c.contains("ps")).count(),
        "no sweep before a renewed stream");
    sweep.once();
    assertEquals(
        psAfterFirst + 1,
        (int) calls.stream().filter(c -> c.contains("ps")).count(),
        "a sweep after a failed one");
    assertFalse(streams.get(2).contains("--since"));
  }
}
