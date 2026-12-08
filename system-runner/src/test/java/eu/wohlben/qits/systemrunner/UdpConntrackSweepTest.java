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
            () -> 1_765_000_000L);
  }

  private void answer(String part, int code, String out, String err) {
    answers.put(part, new RunnerDocker.Result(code, out, err, false, false));
  }

  /** A swarm node whose gateway publishes 47812/udp in host mode, as docker 29 inspects it. */
  private void gatewayNode() {
    answer("ps -q", 0, GATEWAY + "\n" + OTHER + "\n", "");
    answer(GATEWAY, 0, "47812/udp=47812 47812 ;8080/tcp=;", "");
    answer(OTHER, 0, "8080/tcp=8080 ;", "");
    answer("docker_gwbridge", 0, "172.18.0.0/16\n", "");
    answer("conntrack", 0, "", "conntrack v1.4.9 (conntrack-tools): 2 flow entries have been deleted.");
  }

  // ---- the helper's argv -----------------------------------------------------------------------

  @Test
  void theHelperIsTheRunnersImageOnTheHostNetworkWithPortAndSubnetAsSeparateArguments() {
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
            "conntrack",
            IMAGE,
            "-D",
            "-p",
            "udp",
            "--orig-port-src",
            "47812",
            "-s",
            "172.18.0.0/16"),
        UdpConntrackSweep.helperArgv(
            "docker", SystemRunnerIdentity.IDENTITY, RUNNER, IMAGE, 3, 47812, "172.18.0.0/16"));
  }

  @Test
  void theHelperRefusesAPortOrSubnetThatIsNotOne() {
    for (int port : new int[] {0, -1, 65536}) {
      assertThrows(
          IllegalArgumentException.class,
          () ->
              UdpConntrackSweep.helperArgv(
                  "docker", SystemRunnerIdentity.IDENTITY, RUNNER, IMAGE, 1, port, "10.0.0.0/8"));
    }
    for (String subnet :
        new String[] {
          null, "", "172.18.0.0", "172.18.0.0/33", "300.1.1.1/8", "172.18.0.0/16; rm -rf /",
          "-F", "172.18.0.0/16 -D", "fd00::/129", "::::::::::/64"
        }) {
      assertThrows(
          IllegalArgumentException.class,
          () ->
              UdpConntrackSweep.helperArgv(
                  "docker", SystemRunnerIdentity.IDENTITY, RUNNER, IMAGE, 1, 47812, subnet),
          String.valueOf(subnet));
    }
    assertTrue(UdpConntrackSweep.cidr("fd00:1::/64"));
    assertTrue(UdpConntrackSweep.cidr("0.0.0.0/0"));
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
  void theDeletedCountIsReadAlsoFromConntracksExitOneForNone() {
    assertEquals(
        Optional.of(0),
        UdpConntrackSweep.deleted(
            new RunnerDocker.Result(
                1, "", "conntrack v1.4.9 (conntrack-tools): 0 flow entries have been deleted.",
                false, false)));
    assertEquals(
        Optional.of(3),
        UdpConntrackSweep.deleted(
            new RunnerDocker.Result(
                0, "udp 17 29 src=172.18.0.5 ...\n",
                "conntrack v1.4.9 (conntrack-tools): 3 flow entries have been deleted.", false,
                false)));
    assertEquals(
        Optional.empty(),
        UdpConntrackSweep.deleted(
            new RunnerDocker.Result(
                1, "", "conntrack v1.4.9: Operation failed: Operation not permitted", false,
                false)));
    assertEquals(
        Optional.empty(),
        UdpConntrackSweep.deleted(new RunnerDocker.Result(-1, "", "", true, false)));
  }

  // ---- the schedule ----------------------------------------------------------------------------

  @Test
  void aStartedUdpPublisherIsClearedNowAndAfterTenAndSixtySeconds() {
    gatewayNode();

    assertEquals(List.of(47812), sweep.started(GATEWAY));
    assertEquals(
        List.of(Duration.ZERO, Duration.ofSeconds(10), Duration.ofSeconds(60)), scheduled);
    tasks.forEach(Runnable::run);
    List<List<String>> helpers =
        calls.stream().filter(c -> c.contains("conntrack")).toList();
    assertEquals(3, helpers.size(), calls::toString);
    for (int i = 0; i < 3; i++) {
      assertEquals(
          UdpConntrackSweep.helperArgv(
              "docker", SystemRunnerIdentity.IDENTITY, RUNNER, IMAGE, i + 1, 47812,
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
    answer("conntrack", 125, "", "docker: Error response from daemon: no such image");

    sweep.started(GATEWAY);
    tasks.forEach(Runnable::run);

    assertEquals(3, calls.stream().filter(c -> c.contains("conntrack")).count());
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
    assertEquals(6, scheduled.size(), "the sweep's start and the event's: three runs each");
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
