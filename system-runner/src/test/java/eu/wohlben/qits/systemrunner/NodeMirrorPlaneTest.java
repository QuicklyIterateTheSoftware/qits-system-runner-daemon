package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import eu.wohlben.qits.runner.toolkit.RunnerIdentity;
import eu.wohlben.qits.runner.toolkit.TeardownItem;
import eu.wohlben.qits.runner.toolkit.testing.FakeDocker;
import eu.wohlben.qits.systemrunner.protocol.NodeMirror;
import eu.wohlben.qits.systemrunner.protocol.NodeMirrorResets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
  private static final String PROBER = "qits-system-runner-mirror-probe-r1";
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

  private static final String GATEWAY = "172.30.0.1";
  private static final String READY = "http://172.30.0.1:47380/ready";

  private static final String ROUTING =
      "[url \"http://172.30.0.1:47380/git/\"]\n"
          + "\tinsteadOf = https://githost.qits.example.eu/git/\n"
          + "[url \"https://githost.qits.example.eu/\"]\n"
          + "\tpushInsteadOf = https://githost.qits.example.eu/\n";

  @TempDir Path dir;
  private FakeDocker docker;
  private RunnerDocker runnerDocker;

  private NodeMirrorPlane plane;

  /** The images handed to the runner's registry pull, and what it answers. */
  private final List<String> pulled = new java.util.ArrayList<>();

  private Optional<String> pullAnswer = Optional.empty();

  @BeforeEach
  void setUp() throws Exception {
    docker = new FakeDocker(dir);
    runnerDocker = new RunnerDocker(IDENTITY, docker.binary(), Duration.ofSeconds(10));
    // the writer is a --rm container: answered, so the fake keeps no state of it
    docker.answerFor("run", NodeMirrorPlane.WRITER_ARG0, 0, "", "");
    // the lease network's inspect: present (ensure) and its gateway, one answer for both
    docker.answerFor("network-inspect", LEASE_NET, 0, GATEWAY + " \n", "");
    // the reachability probe from the lease network: reached unless a test says otherwise
    docker.answerFor("run", READY, 0, "", "");
    plane = plane();
  }

  private NodeMirrorPlane plane() {
    return new NodeMirrorPlane(
        IDENTITY,
        TARGET,
        runnerDocker,
        new LeaseNetwork(IDENTITY, TARGET, runnerDocker),
        () -> Optional.of(RUNNER_IMAGE),
        image -> {
          pulled.add(image);
          return pullAnswer;
        },
        dir.resolve("runner-state"));
  }

  @Test
  void anAbsentImageComesThroughTheRunnersRegistryPullNeverAnAnonymousDockerPull()
      throws Exception {
    mirrorAbsent();
    docker.answerFor("image-inspect", IMAGE, 1, "", "Error: No such image: " + IMAGE);

    plane.converge(ON);

    assertEquals(List.of(IMAGE), pulled);
    assertTrue(docker.calls("pull").isEmpty(), docker.calls()::toString);
    assertFalse(docker.calls("create").isEmpty(), docker.calls()::toString);
  }

  @Test
  void aRefusedPullCreatesNoMirrorAndRoutesToGithost() throws Exception {
    mirrorAbsent();
    docker.answerFor("image-inspect", IMAGE, 1, "", "Error: No such image: " + IMAGE);
    pullAnswer = Optional.of("unauthorized: client credentials required");

    plane.converge(ON);

    assertEquals(List.of(IMAGE), pulled);
    assertTrue(docker.calls("create").isEmpty(), docker.calls()::toString);
  }

  @Test
  void aPresentImageIsNeverPulled() throws Exception {
    mirrorAbsent();
    docker.answerFor("image-inspect", IMAGE, 0, "sha256:aaaa\n", "");

    plane.converge(ON);

    assertTrue(pulled.isEmpty(), pulled::toString);
  }

  private void mirrorIs(String stamp, String status, String health) throws Exception {
    docker.answerFor("inspect", MIRROR, 0, stamp + "|" + status + "|" + health + "\n", "");
  }

  private void mirrorAbsent() throws Exception {
    docker.answerFor("inspect", MIRROR, 1, "", "Error: No such object: " + MIRROR);
  }

  // --- on -----------------------------------------------------------------------------------------

  @Test
  void onCreatesTheMirrorOnTheHostNetworkBoundToTheLeaseGatewayWithItsEnvStateAndMemoryCap()
      throws Exception {
    mirrorAbsent();

    plane.converge(ON);

    List<String> create = docker.calls("create").getFirst();
    // the driver renders the environment sorted by key
    String stamp = plane.desired(ON, GATEWAY).stamp();
    assertEquals(
        List.of(
            "create",
            "--name",
            MIRROR,
            "--network",
            "host",
            "--label",
            "qits.system.runner.mirror=" + stamp,
            "--memory",
            "536870912",
            "--restart",
            "unless-stopped",
            "-v",
            STATE + ":/var/lib/qits-mirror-node",
            "-e",
            "QITS_MIRROR_NODE_BIND_ADDRESS=" + GATEWAY,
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
            "QITS_MIRROR_NODE_PORT=47380",
            "-e",
            "QITS_MIRROR_NODE_PROJECTS_URL=https://projects.qits.example.eu",
            "-e",
            "QITS_MIRROR_NODE_TOKEN_URL=https://idp.qits.example.eu/idp/token",
            IMAGE),
        FakeDocker.withoutConfig(create));
    assertFalse(create.contains("qits.system.runner=r1"), "never the owner label");
    assertFalse(create.contains("--dns") || create.contains("--network-alias"), "the host's own");
    assertTrue(
        has(
            List.of(
                "network",
                "inspect",
                "--format",
                "{{range .IPAM.Config}}{{.Gateway}} {{end}}",
                LEASE_NET)),
        "the gateway is read from the lease network: " + docker.calls());
    assertFalse(stamp.contains(SECRET));
    assertTrue(has(List.of("start", MIRROR)), docker.calls()::toString);
    assertEquals(Map.of("qits.system.runner.mirror", "state"), docker.volumes().get(STATE));
  }

  @Test
  void aLeaseNetworkWithoutAnIpv4GatewayRunsNoMirrorAndRoutesNothing() throws Exception {
    mirrorAbsent();
    docker.answerFor("network-inspect", LEASE_NET, 0, "fd00::1 \n", "");

    plane.converge(ON);

    assertTrue(docker.calls("create").isEmpty(), docker.calls()::toString);
    assertEquals("", plane.written());
  }

  @Test
  void aRunningMirrorOfTheConfiguredStampIsLeftAlone() throws Exception {
    mirrorIs(plane.desired(ON, GATEWAY).stamp(), "running", "starting");

    plane.converge(ON);

    assertTrue(docker.calls("create").isEmpty(), docker.calls()::toString);
    assertTrue(docker.calls("rm").isEmpty());
    assertTrue(docker.calls("stop").isEmpty());
  }

  @Test
  void aMovedStampReplacesTheMirrorAndKeepsItsStateVolume() throws Exception {
    docker.volume(STATE, Map.of("qits.system.runner.mirror", "state"));
    mirrorIs("0123456789abcdef", "running", "healthy");

    plane.converge(ON);

    assertTrue(has(List.of("stop", "-t", "10", MIRROR)), docker.calls()::toString);
    assertTrue(has(List.of("rm", "-f", MIRROR)), docker.calls()::toString);
    assertEquals(1, docker.calls("create").size());
    assertTrue(docker.volumes().containsKey(STATE), "the state volume rides across");
  }

  @Test
  void theStampMovesWithTheImageTheSecretAndTheGatewayAndNeverCarriesTheSecret() {
    String stamp = plane.desired(ON, GATEWAY).stamp();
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
    assertNotEquals(stamp, plane.desired(bumped, GATEWAY).stamp());
    assertNotEquals(stamp, plane.desired(rotated, GATEWAY).stamp());
    assertNotEquals(stamp, plane.desired(ON, "172.31.0.1").stamp(), "a moved gateway");
    assertEquals(stamp, plane.desired(ON, GATEWAY).stamp(), "the same inputs, the same stamp");
  }

  // --- the routing file against real git (qits-3220) ---------------------------------------------

  /** A repository whose global and system config is only {@code routing}, origin {@code origin}. */
  private Path gitRepo(String routing, String origin) throws Exception {
    Path config = dir.resolve("routing-gitconfig");
    Files.writeString(config, routing);
    Path repo = dir.resolve("repo");
    git(repo.getParent(), Map.of(), config, "init", "-q", repo.toString());
    git(repo, Map.of(), config, "remote", "add", "origin", origin);
    return repo;
  }

  /** {@code git <args>} in {@code repo} with {@code globalConfig} as its only outside config. */
  private static String git(Path repo, Map<String, String> env, Path globalConfig, String... args)
      throws Exception {
    List<String> argv = new java.util.ArrayList<>(List.of("git"));
    argv.addAll(List.of(args));
    ProcessBuilder pb = new ProcessBuilder(argv).directory(repo.toFile()).redirectErrorStream(true);
    pb.environment().put("GIT_CONFIG_GLOBAL", globalConfig.toString());
    pb.environment().put("GIT_CONFIG_NOSYSTEM", "1");
    pb.environment().keySet().removeIf(k -> k.startsWith("GIT_CONFIG_") && !k.equals("GIT_CONFIG_GLOBAL") && !k.equals("GIT_CONFIG_NOSYSTEM"));
    pb.environment().putAll(env);
    Process p = pb.start();
    String out = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
    assertEquals(0, p.waitFor(), "git " + String.join(" ", args) + ": " + out);
    return out;
  }

  private static boolean gitInstalled() {
    try {
      return new ProcessBuilder("git", "--version").start().waitFor() == 0;
    } catch (Exception e) {
      return false;
    }
  }

  @Test
  void withRealGitAPlainPushLandsOnTheGithostNotTheMirror() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(gitInstalled(), "git is not installed");
    Path repo = gitRepo(ROUTING, GITHOST + "/qits/repo");
    Path config = dir.resolve("routing-gitconfig");
    assertEquals(
        GITHOST + "/qits/repo",
        git(repo, Map.of(), config, "remote", "get-url", "--push", "origin"));
  }

  private static final String ELSEWHERE = "https://push.example.eu/git";

  @Test
  void withRealGitAContainersOwnPushRuleWins() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(gitInstalled(), "git is not installed");
    Path repo = gitRepo(ROUTING, GITHOST + "/qits/repo");
    Path config = dir.resolve("routing-gitconfig");
    // a later config scope that sends githost's pushes elsewhere
    Map<String, String> rule =
        Map.of(
            "GIT_CONFIG_COUNT", "1",
            "GIT_CONFIG_KEY_0", "url." + ELSEWHERE + "/.pushInsteadOf",
            "GIT_CONFIG_VALUE_0", GITHOST + "/");
    assertEquals(ELSEWHERE + "/qits/repo", git(repo, rule, config, "remote", "get-url", "--push", "origin"));
    // and the -c form
    assertEquals(
        ELSEWHERE + "/qits/repo",
        git(
            repo,
            Map.of(),
            config,
            "-c",
            "url." + ELSEWHERE + "/.pushInsteadOf=" + GITHOST + "/",
            "remote",
            "get-url",
            "--push",
            "origin"));
  }

  @Test
  void withRealGitReadsStillGoThroughTheMirror() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(gitInstalled(), "git is not installed");
    Path repo = gitRepo(ROUTING, GITHOST + "/qits/repo");
    Path config = dir.resolve("routing-gitconfig");
    assertEquals(
        "http://172.30.0.1:47380/git/qits/repo",
        git(repo, Map.of(), config, "remote", "get-url", "origin"));
  }

  @Test
  void aForeignContainerUnderTheMirrorsNameIsLeftAlone() throws Exception {
    mirrorIs("<no value>", "running", "");

    plane.converge(ON);
    plane.converge(NodeMirror.OFF);

    assertTrue(docker.calls("create").isEmpty(), docker.calls()::toString);
    assertTrue(docker.calls("rm").isEmpty());
    assertTrue(docker.calls("stop").isEmpty());
  }

  // --- off ----------------------------------------------------------------------------------------

  @Test
  void offStopsAndRemovesTheMirrorKeepsTheStateVolumeAndEmptiesTheRouting() throws Exception {
    docker.volume(STATE, Map.of("qits.system.runner.mirror", "state"));
    mirrorIs(plane.desired(ON, GATEWAY).stamp(), "running", "healthy");
    plane.converge(ON);
    assertEquals(ROUTING, plane.written());

    mirrorIs(plane.desired(ON, GATEWAY).stamp(), "running", "healthy");
    plane.converge(NodeMirror.OFF);

    assertTrue(has(List.of("stop", "-t", "10", MIRROR)), docker.calls()::toString);
    assertTrue(has(List.of("rm", "-f", MIRROR)), docker.calls()::toString);
    assertTrue(docker.volumes().containsKey(STATE), "turned off, the mirror keeps its clones");
    assertEquals("", plane.written());
    assertEquals("", lastWritten());
  }

  @Test
  void anAckWithoutTheKeyIsOffAndAnAbsentMirrorCostsOneInspect() throws Exception {
    mirrorAbsent();

    plane.converge(null);

    assertTrue(docker.calls("create").isEmpty());
    assertTrue(docker.calls("rm").isEmpty());
    assertTrue(docker.calls("stop").isEmpty());
    assertEquals("", plane.written(), "written once at the start, empty");
  }

  // --- the reset (qits-3021) ---------------------------------------------------------------------

  private static final NodeMirrorResets RESET_1 = new NodeMirrorResets(1);

  private Path resetsFile() {
    return dir.resolve("runner-state").resolve(NodeMirrorPlane.RESETS_FILE);
  }

  @Test
  void aResetWithTheOptionOffRemovesTheStateVolumeKeepsTheRoutingVolumeAndIsRecorded()
      throws Exception {
    docker.volume(STATE, Map.of("qits.system.runner.mirror", "state"));
    docker.volume(NODE_GIT, Map.of("qits.system.runner", TARGET));
    mirrorAbsent();

    plane.converge(NodeMirror.OFF, RESET_1);

    assertFalse(docker.volumes().containsKey(STATE), "the cache is gone");
    assertTrue(docker.volumes().containsKey(NODE_GIT), "running leases mount the routing volume");
    assertTrue(docker.calls("create").isEmpty(), "off: nothing comes back");
    assertEquals("", plane.written(), "leases clone from githost");
    assertEquals("{\"git\":1}\n", Files.readString(resetsFile()));
    assertEquals(RESET_1, plane.applied());
    assertEquals(
        Map.of("git", 1L), TargetHealthChecks.nodeMirror(plane, NodeMirror.OFF).data().get("resets"));

    int calls = docker.calls().size();
    plane.converge(NodeMirror.OFF, RESET_1);
    assertFalse(
        docker.calls().subList(calls, docker.calls().size()).stream()
            .anyMatch(c -> c.contains("volume") && c.contains("rm")),
        "an applied generation is not applied again");
  }

  @Test
  void aResetWithTheOptionOnEmptiesTheRoutingFirstThenRemovesMirrorAndVolumeAndClonesAfresh()
      throws Exception {
    docker.volume(STATE, Map.of("qits.system.runner.mirror", "state"));
    docker.volume(NODE_GIT, Map.of("qits.system.runner", TARGET));
    mirrorIs(plane.desired(ON, GATEWAY).stamp(), "running", "healthy");
    plane.converge(ON);
    assertEquals(ROUTING, plane.written());
    // the mirror the reset finds: gone stale (the fake answers one inspect for every look, so the
    // stale stamp is what the reconcile after the reset sees too, and replaces)
    mirrorIs("0123456789abcdef", "running", "healthy");
    int before = docker.calls().size();

    plane.converge(ON, RESET_1);

    List<List<String>> calls =
        docker.calls().subList(before, docker.calls().size()).stream()
            .map(FakeDocker::withoutConfig)
            .toList();
    int emptied =
        indexOf(
            calls,
            c -> c.contains(NodeMirrorPlane.WRITER_ARG0)
                && c.contains(NodeMirrorPlane.CONTENT_ENV + "="));
    int stopped = indexOf(calls, c -> c.equals(List.of("stop", "-t", "10", MIRROR)));
    int removed = indexOf(calls, c -> c.equals(List.of("rm", "-f", MIRROR)));
    int volumeGone = indexOf(calls, c -> c.equals(List.of("volume", "rm", STATE)));
    int volumeBack =
        indexOf(calls, c -> c.size() > 1 && c.get(0).equals("volume") && c.get(1).equals("create") && c.contains(STATE));
    int created = indexOf(calls, c -> c.getFirst().equals("create"));
    assertTrue(emptied >= 0 && emptied < stopped, calls::toString);
    assertTrue(stopped < removed && removed < volumeGone, calls::toString);
    assertTrue(volumeGone < volumeBack && volumeBack < created, calls::toString);
    assertEquals("", plane.written(), "githost until the fresh mirror is healthy and reachable");
    assertTrue(docker.volumes().containsKey(STATE), "a fresh, empty state volume");
    assertTrue(docker.volumes().containsKey(NODE_GIT));
    assertEquals(RESET_1, plane.applied());
  }

  @Test
  void aResetThatCannotRemoveTheVolumeRecordsNothingAndIsTriedAgainAtTheNextLook()
      throws Exception {
    mirrorAbsent();
    docker.answerFor("volume-rm", STATE, 1, "", "Error response from daemon: remove " + STATE + ": volume is in use");

    plane.converge(NodeMirror.OFF, RESET_1);

    assertEquals(NodeMirrorResets.NONE, plane.applied());
    assertFalse(Files.exists(resetsFile()));

    docker.answerFor("volume-rm", STATE, 0, STATE + "\n", "");
    plane.converge(NodeMirror.OFF, RESET_1);
    assertEquals(RESET_1, plane.applied());
  }

  @Test
  void aForeignContainerUnderTheNameRefusesTheResetAndIsLeftAlone() throws Exception {
    docker.volume(STATE, Map.of("qits.system.runner.mirror", "state"));
    docker.answerFor("inspect", MIRROR, 0, "<no value>|running|\n", "");

    plane.converge(NodeMirror.OFF, RESET_1);

    assertTrue(docker.calls("rm").isEmpty(), docker.calls()::toString);
    assertTrue(docker.volumes().containsKey(STATE));
    assertEquals(NodeMirrorResets.NONE, plane.applied());
  }

  @Test
  void theAppliedGenerationOutlivesTheProcessAndAnAbsentOrUnreadableRecordIsZero()
      throws Exception {
    mirrorAbsent();
    assertEquals(NodeMirrorResets.NONE, plane.applied(), "no record: generation 0");
    plane.converge(NodeMirror.OFF, new NodeMirrorResets(4));

    NodeMirrorPlane restarted = plane();
    assertEquals(new NodeMirrorResets(4), restarted.applied());
    int before = docker.calls().size();
    restarted.converge(NodeMirror.OFF, new NodeMirrorResets(4));
    assertFalse(
        docker.calls().subList(before, docker.calls().size()).stream()
            .anyMatch(c -> c.contains("volume") && c.contains("rm")),
        "a restart does not reset again");

    Files.writeString(resetsFile(), "not json");
    assertEquals(NodeMirrorResets.NONE, plane().applied());
  }

  @Test
  void noResetAskedTouchesNoVolume() throws Exception {
    docker.volume(STATE, Map.of("qits.system.runner.mirror", "state"));
    mirrorAbsent();

    plane.converge(NodeMirror.OFF, null);
    plane.converge(NodeMirror.OFF, NodeMirrorResets.NONE);

    assertTrue(docker.volumes().containsKey(STATE));
    assertFalse(Files.exists(resetsFile()));
  }

  // --- the routing file ---------------------------------------------------------------------------

  @Test
  void aHealthyMirrorRoutesTheLeasesGitReadsThroughItAndPushesToGithost() throws Exception {
    mirrorIs(plane.desired(ON, GATEWAY).stamp(), "running", "healthy");

    plane.converge(ON);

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
    String stamp = plane.desired(ON, GATEWAY).stamp();
    for (String[] state :
        List.of(
            new String[] {"running", "starting"},
            new String[] {"running", "unhealthy"},
            new String[] {"running", ""},
            new String[] {"restarting", "healthy"})) {
      mirrorIs(stamp, state[0], state[1]);
      plane.converge(ON);
      assertEquals("", plane.written(), String.join("/", state));
    }
    assertEquals(1, writes().size(), "written once, then only when it would change");
  }

  @Test
  void aMirrorThatTurnsUnhealthySendsTheLeasesBackToGithostAtTheNextLook() throws Exception {
    String stamp = plane.desired(ON, GATEWAY).stamp();
    mirrorIs(stamp, "running", "healthy");
    plane.converge(ON);
    assertEquals(ROUTING, lastWritten());

    plane.converge(ON);
    assertEquals(1, writes().size(), "unchanged: not written again");

    assertEquals(1, probes().size(), "reached once for this stamp and gateway");

    mirrorIs(stamp, "running", "unhealthy");
    plane.converge(ON);
    assertEquals("", lastWritten());
    assertEquals(2, writes().size());

    mirrorIs(stamp, "running", "healthy");
    plane.converge(ON);
    assertEquals(ROUTING, lastWritten());
    assertEquals(3, writes().size());
    assertEquals(2, probes().size(), "probed again after it was unhealthy");
  }

  // --- the reachability probe (contract amendment 1) ----------------------------------------------

  @Test
  void theProbeIsAWgetOfReadyFromTheLeaseNetworkInTheRunnersOwnImage() throws Exception {
    mirrorIs(plane.desired(ON, GATEWAY).stamp(), "running", "healthy");

    plane.converge(ON);

    assertEquals(
        List.of(
            "run",
            "--rm",
            "--name",
            PROBER,
            "--network",
            LEASE_NET,
            "--entrypoint",
            "wget",
            RUNNER_IMAGE,
            "-q",
            "-O",
            "/dev/null",
            "-T",
            "5",
            READY),
        FakeDocker.withoutConfig(probes().getFirst()));
  }

  @Test
  void aHealthyMirrorTheLeaseNetworkCannotReachRoutesNothingAndIsReportedUnreachable()
      throws Exception {
    String stamp = plane.desired(ON, GATEWAY).stamp();
    mirrorIs(stamp, "running", "healthy");
    docker.answerFor("run", READY, 1, "", "wget: download timed out");

    plane.converge(ON);
    assertEquals("", plane.written());
    assertEquals("unreachable", TargetHealthChecks.nodeMirror(plane, ON).data().get("routing"));

    plane.converge(ON);
    assertEquals(2, probes().size(), "a failed probe is asked again at the next look");

    docker.answerFor("run", READY, 0, "", "");
    plane.converge(ON);
    assertEquals(ROUTING, plane.written());
    assertEquals("mirror", TargetHealthChecks.nodeMirror(plane, ON).data().get("routing"));
  }

  @Test
  void aReplacedMirrorIsProbedAgainBeforeItIsRouted() throws Exception {
    String stamp = plane.desired(ON, GATEWAY).stamp();
    mirrorIs(stamp, "running", "healthy");
    plane.converge(ON);
    assertEquals(1, probes().size());

    // the gateway moved: a new stamp, the mirror replaced, routing withdrawn until reached again
    docker.answerFor("network-inspect", LEASE_NET, 0, "172.31.0.1 \n", "");
    plane.converge(ON);
    assertEquals(1, docker.calls("create").size(), docker.calls()::toString);
    assertEquals("", plane.written(), "the old stamp is not the configured one");

    mirrorIs(plane.desired(ON, "172.31.0.1").stamp(), "running", "healthy");
    docker.answerFor("run", "http://172.31.0.1:47380/ready", 0, "", "");
    plane.converge(ON);
    assertEquals(1, probesOf("http://172.31.0.1:47380/ready"), "the new gateway, probed");
    assertTrue(plane.written().contains("http://172.31.0.1:47380/git/"), plane.written());
  }

  @Test
  void aRestartedRunnerWritesTheRoutingOnceEvenWhenItIsUnchanged() throws Exception {
    mirrorAbsent();
    plane.converge(NodeMirror.OFF);
    plane.converge(NodeMirror.OFF);
    assertEquals(1, writes().size());

    plane().converge(NodeMirror.OFF);
    assertEquals(2, writes().size(), "a new process does not know what is in the file");
  }

  @Test
  void aWriteThatFailsIsTriedAgainAtTheNextLook() throws Exception {
    mirrorAbsent();
    docker.answerFor("run", NodeMirrorPlane.WRITER_ARG0, 1, "", "Error: boom");
    plane.converge(NodeMirror.OFF);
    assertNull(plane.written());

    docker.answerFor("run", NodeMirrorPlane.WRITER_ARG0, 0, "", "");
    plane.converge(NodeMirror.OFF);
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
    mirrorIs(plane.desired(ON, GATEWAY).stamp(), "running", "healthy");

    plane.converge(hostile);

    assertTrue(docker.calls("create").isEmpty());
    assertEquals("", plane.written());
    assertTrue(NodeMirrorPlane.refusal(ON).isEmpty());
    assertTrue(NodeMirrorPlane.refusal(hostile).isPresent());
    assertEquals(
        ROUTING, NodeMirrorPlane.routing(GATEWAY, GITHOST + "/"), "a trailing slash is not doubled");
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
            new TeardownItem(TeardownItem.Type.CONTAINER, WRITER),
            new TeardownItem(TeardownItem.Type.CONTAINER, PROBER)),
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

    mirrorIs(plane.desired(ON, GATEWAY).stamp(), "running", "unhealthy");
    var unhealthy = TargetHealthChecks.nodeMirror(plane, ON);
    assertTrue(unhealthy.ok(), "a mirror that is down never quarantines the target");
    assertEquals("unhealthy", unhealthy.data().get("state"));
    assertEquals("unwritten", unhealthy.data().get("routing"));

    mirrorIs(plane.desired(ON, GATEWAY).stamp(), "running", "healthy");
    plane.converge(ON);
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

  private List<List<String>> probes() {
    return docker.calls("run").stream().filter(c -> c.contains("wget")).toList();
  }

  private long probesOf(String url) {
    return probes().stream().filter(c -> c.contains(url)).count();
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
