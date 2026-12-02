package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.containers.driver.spec.ContainerSpec;
import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import eu.wohlben.qits.runner.toolkit.RunnerIdentity;
import eu.wohlben.qits.runner.toolkit.TeardownItem;
import eu.wohlben.qits.runner.toolkit.testing.FakeDocker;
import eu.wohlben.qits.systemrunner.protocol.NodeMirror;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * The node mirror and the git routing file against {@link FakeDocker} (qits-3003): on creates the
 * container under its derived name, on the lease network with its alias, the lease's resolvers,
 * its environment, its state volume and its memory cap; healthy routes the leases' git reads
 * through it, anything else leaves the file empty; off removes the container and keeps the state;
 * a moved stamp replaces it. The plane runs no thread of its own, so a test needs no close.
 */
@EnabledOnOs(OS.LINUX)
class NodeMirrorPlaneTest {

  private static final RunnerIdentity IDENTITY = SystemRunnerIdentity.IDENTITY;
  private static final String TARGET = "r1";
  private static final String MIRROR = "qits-system-runner-mirror-r1";
  private static final String STATE = "qits-system-runner-mirror-state-r1";
  private static final String NODE_GIT = "qits-system-runner-node-git-r1";
  private static final String WRITER = "qits-system-runner-node-git-write-r1";
  private static final String LEASE_NET = "qits-system-runner-leases-r1";
  private static final String RUNNER_IMAGE = "registry.example:5000/qits/qits-system-runner:1";
  private static final String IMAGE = "registry.example:5000/qits/qits-mirror-node:2026.1202.1";
  private static final String GITHOST = "https://githost.qits.example.eu/git";
  private static final String SECRET = "s3cr3t-mirror-secret";

  private static final NodeMirror ON =
      NodeMirror.on(
          IMAGE,
          "node-mirror-client",
          SECRET,
          "https://idp.qits.example.eu/idp/token",
          GITHOST,
          "https://events.qits.example.eu",
          "https://projects.qits.example.eu");

  private static final String ROUTING =
      "[url \"http://qits-node-mirror:8080/git/\"]\n"
          + "\tinsteadOf = https://githost.qits.example.eu/git/\n"
          + "[url \"https://githost.qits.example.eu/git/\"]\n"
          + "\tpushInsteadOf = https://githost.qits.example.eu/git/\n";

  @TempDir Path dir;
  private FakeDocker docker;
  private RunnerDocker runnerDocker;

  /** The lease's networking pass: what PrivateEdge then NodeTunnel would add. */
  private UnaryOperator<ContainerSpec> networking =
      spec -> PrivateEdge.with(spec, List.of("100.96.0.1", "192.168.188.1"), List.of());

  private NodeMirrorPlane plane;

  @BeforeEach
  void setUp() throws Exception {
    docker = new FakeDocker(dir);
    runnerDocker = new RunnerDocker(IDENTITY, docker.binary(), Duration.ofSeconds(10));
    // the writer is a --rm container: answered, so the fake keeps no state of it
    docker.answerFor("run", NodeMirrorPlane.WRITER_ARG0, 0, "", "");
    plane = plane();
  }

  private NodeMirrorPlane plane() {
    return new NodeMirrorPlane(
        IDENTITY,
        TARGET,
        runnerDocker,
        new LeaseNetwork(IDENTITY, TARGET, runnerDocker),
        spec -> networking.apply(spec),
        () -> Optional.of(RUNNER_IMAGE));
  }

  private void mirrorIs(String stamp, String status, String health) throws Exception {
    docker.answerFor("inspect", MIRROR, 0, stamp + "|" + status + "|" + health + "\n", "");
  }

  private void mirrorAbsent() throws Exception {
    docker.answerFor("inspect", MIRROR, 1, "", "Error: No such object: " + MIRROR);
  }

  // --- on -----------------------------------------------------------------------------------------

  @Test
  void onCreatesTheMirrorOnTheLeaseNetworkWithItsAliasResolversEnvStateAndMemoryCap()
      throws Exception {
    mirrorAbsent();

    plane.converge(ON, true);

    List<String> create = docker.calls("create").getFirst();
    // the driver renders the environment sorted by key
    String stamp = plane.desired(ON).stamp();
    assertEquals(
        List.of(
            "create",
            "--name",
            MIRROR,
            "--network",
            LEASE_NET,
            "--network-alias",
            "qits-node-mirror",
            "--dns",
            "100.96.0.1",
            "--dns",
            "192.168.188.1",
            "--label",
            "qits.system.runner.mirror=" + stamp,
            "--memory",
            "536870912",
            "--restart",
            "unless-stopped",
            "-v",
            STATE + ":/var/lib/qits-mirror-node",
            "-e",
            "QITS_MIRROR_NODE_CLIENT_ID=node-mirror-client",
            "-e",
            "QITS_MIRROR_NODE_CLIENT_SECRET=" + SECRET,
            "-e",
            "QITS_MIRROR_NODE_DATA_DIR=/var/lib/qits-mirror-node",
            "-e",
            "QITS_MIRROR_NODE_EVENTS_URL=https://events.qits.example.eu",
            "-e",
            "QITS_MIRROR_NODE_GITHOST_URL=" + GITHOST,
            "-e",
            "QITS_MIRROR_NODE_PORT=8080",
            "-e",
            "QITS_MIRROR_NODE_PROJECTS_URL=https://projects.qits.example.eu",
            "-e",
            "QITS_MIRROR_NODE_TOKEN_URL=https://idp.qits.example.eu/idp/token",
            IMAGE),
        FakeDocker.withoutConfig(create));
    assertFalse(create.contains("qits.system.runner=r1"), "never the owner label");
    assertFalse(stamp.contains(SECRET));
    assertTrue(has(List.of("start", MIRROR)), docker.calls()::toString);
    assertEquals(Map.of("qits.system.runner.mirror", "state"), docker.volumes().get(STATE));
  }

  /** qits-2270: a mirror the private edge puts on qits-private joins it before its start. */
  @Test
  void aMirrorOnTheOverlayJoinsItBetweenItsCreateAndItsStart() throws Exception {
    networking = spec -> PrivateEdge.with(spec, List.of("10.0.9.2"), List.of("qits-private"));
    mirrorAbsent();

    plane.converge(ON, true);

    List<List<String>> calls = docker.calls().stream().map(FakeDocker::withoutConfig).toList();
    int create = indexOf(calls, c -> c.getFirst().equals("create"));
    int join = indexOf(calls, c -> c.equals(List.of("network", "connect", "qits-private", MIRROR)));
    int start = indexOf(calls, c -> c.equals(List.of("start", MIRROR)));
    assertTrue(create >= 0 && create < join && join < start, calls::toString);
  }

  @Test
  void aRunningMirrorOfTheConfiguredStampIsLeftAlone() throws Exception {
    mirrorIs(plane.desired(ON).stamp(), "running", "starting");

    plane.converge(ON, true);

    assertTrue(docker.calls("create").isEmpty(), docker.calls()::toString);
    assertTrue(docker.calls("rm").isEmpty());
    assertTrue(docker.calls("stop").isEmpty());
  }

  @Test
  void aMovedStampReplacesTheMirrorAndKeepsItsStateVolume() throws Exception {
    docker.volume(STATE, Map.of("qits.system.runner.mirror", "state"));
    mirrorIs("0123456789abcdef", "running", "healthy");

    plane.converge(ON, true);

    assertTrue(has(List.of("stop", "-t", "10", MIRROR)), docker.calls()::toString);
    assertTrue(has(List.of("rm", "-f", MIRROR)), docker.calls()::toString);
    assertEquals(1, docker.calls("create").size());
    assertTrue(docker.volumes().containsKey(STATE), "the state volume rides across");
  }

  @Test
  void theStampMovesWithTheImageTheSecretAndTheResolversAndNeverCarriesTheSecret() {
    String stamp = plane.desired(ON).stamp();
    NodeMirror bumped =
        NodeMirror.on(
            IMAGE.replace("2026.1202.1", "2026.1203.1"),
            ON.clientId(),
            SECRET,
            ON.tokenUrl(),
            GITHOST,
            ON.eventsUrl(),
            ON.projectsUrl());
    NodeMirror rotated =
        NodeMirror.on(
            IMAGE,
            ON.clientId(),
            "another-secret",
            ON.tokenUrl(),
            GITHOST,
            ON.eventsUrl(),
            ON.projectsUrl());
    assertNotEquals(stamp, plane.desired(bumped).stamp());
    assertNotEquals(stamp, plane.desired(rotated).stamp());
    networking = spec -> PrivateEdge.with(spec, List.of("10.0.9.2"), List.of("qits-private"));
    assertNotEquals(stamp, plane.desired(ON).stamp());
    networking = spec -> PrivateEdge.with(spec, List.of("100.96.0.1", "192.168.188.1"), List.of());
    assertEquals(stamp, plane.desired(ON).stamp(), "the same inputs, the same stamp");
  }

  @Test
  void aForeignContainerUnderTheMirrorsNameIsLeftAlone() throws Exception {
    mirrorIs("<no value>", "running", "");

    plane.converge(ON, true);
    plane.converge(NodeMirror.OFF, false);

    assertTrue(docker.calls("create").isEmpty(), docker.calls()::toString);
    assertTrue(docker.calls("rm").isEmpty());
    assertTrue(docker.calls("stop").isEmpty());
  }

  // --- off ----------------------------------------------------------------------------------------

  @Test
  void offStopsAndRemovesTheMirrorKeepsTheStateVolumeAndEmptiesTheRouting() throws Exception {
    docker.volume(STATE, Map.of("qits.system.runner.mirror", "state"));
    mirrorIs(plane.desired(ON).stamp(), "running", "healthy");
    plane.converge(ON, true);
    assertEquals(ROUTING, plane.written());

    mirrorIs(plane.desired(ON).stamp(), "running", "healthy");
    plane.converge(NodeMirror.OFF, true);

    assertTrue(has(List.of("stop", "-t", "10", MIRROR)), docker.calls()::toString);
    assertTrue(has(List.of("rm", "-f", MIRROR)), docker.calls()::toString);
    assertTrue(docker.volumes().containsKey(STATE), "turned off, the mirror keeps its clones");
    assertEquals("", plane.written());
    assertEquals("", lastWritten());
  }

  @Test
  void anAckWithoutTheKeyIsOffAndAnAbsentMirrorCostsOneInspect() throws Exception {
    mirrorAbsent();

    plane.converge(null, true);

    assertTrue(docker.calls("create").isEmpty());
    assertTrue(docker.calls("rm").isEmpty());
    assertTrue(docker.calls("stop").isEmpty());
    assertEquals("", plane.written(), "written once at the start, empty");
  }

  // --- the routing file ---------------------------------------------------------------------------

  @Test
  void aHealthyMirrorRoutesTheLeasesGitReadsThroughItAndPushesToGithost() throws Exception {
    mirrorIs(plane.desired(ON).stamp(), "running", "healthy");

    plane.converge(ON, true);

    assertEquals(ROUTING, plane.written());
    assertEquals(ROUTING, lastWritten());
    List<String> write = writes().getLast();
    assertEquals(
        List.of(
            "run",
            "--rm",
            "--name",
            WRITER,
            "--network",
            "none",
            "-v",
            NODE_GIT + ":/node-git",
            "-e",
            "QITS_NODE_GITCONFIG=" + ROUTING,
            "--entrypoint",
            "/bin/sh",
            RUNNER_IMAGE,
            "-c",
            NodeMirrorPlane.WRITE_SCRIPT,
            "qits-node-gitconfig"),
        FakeDocker.withoutConfig(write));
    assertTrue(NodeMirrorPlane.WRITE_SCRIPT.contains("chmod 0644"));
    assertEquals(Map.of("qits.system.runner", TARGET), docker.volumes().get(NODE_GIT));
  }

  @Test
  void anUnhealthyStartingOrStoppedMirrorLeavesTheRoutingEmpty() throws Exception {
    String stamp = plane.desired(ON).stamp();
    for (String[] state :
        List.of(
            new String[] {"running", "starting"},
            new String[] {"running", "unhealthy"},
            new String[] {"running", ""},
            new String[] {"restarting", "healthy"})) {
      mirrorIs(stamp, state[0], state[1]);
      plane.converge(ON, false);
      assertEquals("", plane.written(), String.join("/", state));
    }
    assertEquals(1, writes().size(), "written once, then only when it would change");
  }

  @Test
  void aMirrorThatTurnsUnhealthySendsTheLeasesBackToGithostAtTheNextLook() throws Exception {
    String stamp = plane.desired(ON).stamp();
    mirrorIs(stamp, "running", "healthy");
    plane.converge(ON, true);
    assertEquals(ROUTING, lastWritten());

    plane.converge(ON, false);
    assertEquals(1, writes().size(), "unchanged: not written again");

    mirrorIs(stamp, "running", "unhealthy");
    plane.converge(ON, false);
    assertEquals("", lastWritten());
    assertEquals(2, writes().size());

    mirrorIs(stamp, "running", "healthy");
    plane.converge(ON, false);
    assertEquals(ROUTING, lastWritten());
    assertEquals(3, writes().size());
  }

  @Test
  void aRestartedRunnerWritesTheRoutingOnceEvenWhenItIsUnchanged() throws Exception {
    mirrorAbsent();
    plane.converge(NodeMirror.OFF, true);
    plane.converge(NodeMirror.OFF, false);
    assertEquals(1, writes().size());

    plane().converge(NodeMirror.OFF, true);
    assertEquals(2, writes().size(), "a new process does not know what is in the file");
  }

  @Test
  void aWriteThatFailsIsTriedAgainAtTheNextLook() throws Exception {
    mirrorAbsent();
    docker.answerFor("run", NodeMirrorPlane.WRITER_ARG0, 1, "", "Error: boom");
    plane.converge(NodeMirror.OFF, true);
    assertNull(plane.written());

    docker.answerFor("run", NodeMirrorPlane.WRITER_ARG0, 0, "", "");
    plane.converge(NodeMirror.OFF, false);
    assertEquals("", plane.written());
  }

  @Test
  void aGithostUrlThatCouldBreakOutOfTheConfigIsRefusedAndRoutesNothing() throws Exception {
    NodeMirror hostile =
        NodeMirror.on(
            IMAGE,
            ON.clientId(),
            SECRET,
            ON.tokenUrl(),
            "https://githost.qits.example.eu/git\"]\n[core]\n\tsshCommand = evil",
            ON.eventsUrl(),
            ON.projectsUrl());
    mirrorIs(plane.desired(ON).stamp(), "running", "healthy");

    plane.converge(hostile, true);

    assertTrue(docker.calls("create").isEmpty());
    assertEquals("", plane.written());
    assertTrue(NodeMirrorPlane.refusal(ON).isEmpty());
    assertTrue(NodeMirrorPlane.refusal(hostile).isPresent());
    assertEquals(
        ROUTING, NodeMirrorPlane.routing(GITHOST + "/"), "a trailing slash is not doubled");
  }

  // --- names and reporting ------------------------------------------------------------------------

  @Test
  void itsNamesAreDerivedAndItsTeardownRemovesContainersBeforeVolumes() {
    assertEquals(MIRROR, plane.container());
    assertEquals(STATE, plane.stateVolume());
    assertEquals(NODE_GIT, plane.nodeGitVolume());
    assertEquals(
        List.of(
            new TeardownItem(TeardownItem.Type.CONTAINER, MIRROR),
            new TeardownItem(TeardownItem.Type.CONTAINER, WRITER)),
        plane.teardownContainers());
    assertEquals(
        List.of(
            new TeardownItem(TeardownItem.Type.VOLUME, STATE),
            new TeardownItem(TeardownItem.Type.VOLUME, NODE_GIT)),
        plane.teardownVolumes());
  }

  @Test
  void theHealthCheckReportsTheMirrorsStateAndIsAlwaysOk() throws Exception {
    mirrorAbsent();
    var absent = TargetHealthChecks.nodeMirror(plane, null);
    assertTrue(absent.ok());
    assertEquals("absent", absent.data().get("state"));
    assertEquals(false, absent.data().get("option"));

    mirrorIs(plane.desired(ON).stamp(), "running", "unhealthy");
    var unhealthy = TargetHealthChecks.nodeMirror(plane, ON);
    assertTrue(unhealthy.ok(), "a mirror that is down never quarantines the target");
    assertEquals("unhealthy", unhealthy.data().get("state"));
    assertEquals("unwritten", unhealthy.data().get("routing"));

    mirrorIs(plane.desired(ON).stamp(), "running", "healthy");
    plane.converge(ON, true);
    var healthy = TargetHealthChecks.nodeMirror(plane, ON);
    assertEquals("healthy", healthy.data().get("state"));
    assertEquals("mirror", healthy.data().get("routing"));
    assertFalse(String.valueOf(healthy.data()).contains(SECRET));
  }

  // --- helpers ------------------------------------------------------------------------------------

  private List<List<String>> writes() {
    return docker.calls("run").stream()
        .filter(c -> c.contains(NodeMirrorPlane.WRITER_ARG0))
        .toList();
  }

  private String lastWritten() {
    List<String> write = writes().getLast();
    String env = write.get(write.indexOf("-e") + 1);
    return env.substring((NodeMirrorPlane.CONTENT_ENV + "=").length());
  }

  private boolean has(List<String> call) {
    return docker.calls().stream().map(FakeDocker::withoutConfig).anyMatch(call::equals);
  }

  private static int indexOf(
      List<List<String>> calls, java.util.function.Predicate<List<String>> which) {
    for (int i = 0; i < calls.size(); i++) {
      if (which.test(calls.get(i))) {
        return i;
      }
    }
    return -1;
  }
}
