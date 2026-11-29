package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import eu.wohlben.qits.runner.toolkit.RunnerIdentity;
import eu.wohlben.qits.runner.toolkit.RunnerSettings;
import eu.wohlben.qits.runner.toolkit.testing.FakeDocker;
import io.vertx.core.json.JsonObject;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import org.jboss.logmanager.ExtLogRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link ClaudeHandOver} against a node ({@link FakeDocker}) and a scripted qits-egress ({@link
 * FakeEgressDoor}): the guard — hooked image <em>and</em> trust anchor, for every running container
 * mounting the credential volume — adopt then rewrite, 409 rewriting too, a refused PUT leaving the
 * file alone, and no token ever in a log line or a written argv.
 */
@EnabledOnOs(OS.LINUX)
class ClaudeHandOverTest {

  private static final RunnerIdentity IDENTITY = SystemRunnerIdentity.IDENTITY;
  private static final String IMAGE = "registry.qits.example.eu/qits/workspace:2026.1126.1";
  private static final String DOT_CLAUDE = "qits-system-runner-dot-claude-r1";
  private static final String BOX = "qits-system-runner-claude-credential-r1";
  private static final String PS_FORMAT = "{{.ID}} {{.Names}}";
  private static final String LABEL_FORMAT =
      "{{index .Config.Labels \"eu.wohlben.qits.egress-hook\"}}";

  static final String ACCESS = "sk-ant-oat01-THE-REAL-ACCESS-TOKEN";
  static final String REFRESH = "sk-ant-ort01-THE-REAL-REFRESH-TOKEN";

  /** A real login as Claude Code writes it, with a key of its own beside {@code claudeAiOauth}. */
  static final String REAL =
      "{\"claudeAiOauth\":{\"accessToken\":\"" + ACCESS + "\",\"refreshToken\":\"" + REFRESH
          + "\",\"expiresAt\":1796126400000,\"refreshTokenExpiresAt\":1827662400000,"
          + "\"scopes\":[\"user:file_upload\",\"user:inference\",\"user:mcp_servers\","
          + "\"user:plugins\",\"user:profile\",\"user:sessions:claude_code\"],"
          + "\"subscriptionType\":\"max\",\"rateLimitTier\":\"default_claude_max_20x\"},"
          + "\"mcpOAuth\":{}}";

  /** The dossier's placeholder, for {@link #REAL}. */
  static final String PLACEHOLDER =
      "{\"claudeAiOauth\":{\"accessToken\":\"qits-egress-placeholder\","
          + "\"refreshToken\":\"qits-egress-placeholder\",\"expiresAt\":4102444800000,"
          + "\"refreshTokenExpiresAt\":4102444800000,"
          + "\"scopes\":[\"user:file_upload\",\"user:inference\",\"user:mcp_servers\","
          + "\"user:plugins\",\"user:profile\",\"user:sessions:claude_code\"],"
          + "\"subscriptionType\":\"max\",\"rateLimitTier\":\"default_claude_max_20x\"}}";

  @TempDir Path dir;
  private FakeDocker docker;
  private RunnerDocker runnerDocker;
  private final FakeEgressDoor egress = new FakeEgressDoor();
  private ClaudeHandOver handOver;
  private final List<String> logged = Collections.synchronizedList(new ArrayList<>());
  private final Handler capture =
      new Handler() {
        @Override
        public void publish(LogRecord record) {
          logged.add(
              record instanceof ExtLogRecord ext
                  ? ext.getFormattedMessage()
                  : String.valueOf(record.getMessage()));
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
      };

  @BeforeEach
  void setUp() throws Exception {
    docker = new FakeDocker(dir);
    runnerDocker = new RunnerDocker(IDENTITY, docker.binary(), Duration.ofSeconds(10));
    handOver =
        new ClaudeHandOver(
            runnerDocker,
            new TargetVolumes(IDENTITY, "r1", ExternalVolumes.NONE),
            new TargetNames(IDENTITY, "r1"),
            egress);
    java.util.logging.Logger.getLogger("").addHandler(capture);
  }

  @AfterEach
  void tearDown() {
    java.util.logging.Logger.getLogger("").removeHandler(capture);
  }

  // --- adopt, rewrite ----------------------------------------------------------------------------

  @Test
  void aRealLoginIsAdoptedThenTheFileIsRewrittenToThePlaceholder() throws Exception {
    fileHolds(REAL);

    assertEquals(ClaudeHandOver.Kind.PLACEHOLDER, handOver.handOver(runnerDocker.driver(), IMAGE));

    assertEquals(1, egress.puts.size());
    assertEquals("adopt", egress.puts.getFirst().mode());
    assertEquals(
        new JsonObject(REAL).getJsonObject("claudeAiOauth"),
        new JsonObject(egress.puts.getFirst().body()),
        "the body is the claudeAiOauth object, field for field");
    assertEquals(
        List.of(
            "run", "--rm", "--name", BOX, "--user", "1000", "--entrypoint", "bash", "-v",
            DOT_CLAUDE + ":/claude-home", "-e", "HOME=/claude-home", "-e",
            "CLAUDE_CONFIG_DIR=/claude-home/.claude", IMAGE, "-c", ClaudeHandOver.SCRIPT,
            "qits-claude-credential", "read"),
        docker.calls("run").getFirst(),
        "read through a throwaway container as the probe runs, user 1000");
    assertEquals(new JsonObject(PLACEHOLDER), new JsonObject(written()));
    assertTrue(
        docker.calls("run").getLast().contains(DOT_CLAUDE + ":/claude-home"),
        "the placeholder goes to the credential volume");
    assertNothingCarriesATokenButTheBody();
  }

  @Test
  void aConflictMeansQitsEgressHoldsOneAlreadyAndTheFileIsRewrittenAllTheSame() throws Exception {
    fileHolds(REAL);
    egress.putStatus = 409;

    assertEquals(ClaudeHandOver.Kind.PLACEHOLDER, handOver.handOver(runnerDocker.driver(), IMAGE));

    assertEquals(new JsonObject(PLACEHOLDER), new JsonObject(written()));
    assertNothingCarriesATokenButTheBody();
  }

  @Test
  void aServerErrorOrAnUnreachableEgressLeavesTheFileUntouched() throws Exception {
    fileHolds(REAL);
    egress.putStatus = 503;

    assertEquals(ClaudeHandOver.Kind.REAL, handOver.handOver(runnerDocker.driver(), IMAGE));
    assertEquals(List.of("read"), lastArgsOfRuns(), "no write");

    egress.putStatus = 400;
    assertEquals(ClaudeHandOver.Kind.REAL, handOver.handOver(runnerDocker.driver(), IMAGE));

    egress.putFails = new IOException("Connection refused");
    assertEquals(ClaudeHandOver.Kind.REAL, handOver.handOver(runnerDocker.driver(), IMAGE));
    assertEquals(List.of("read", "read", "read"), lastArgsOfRuns(), "never a write");
    assertEquals(3, egress.puts.size());
    assertNothingCarriesATokenButTheBody();
  }

  @Test
  void aPlaceholderThatCouldNotBeWrittenKeepsTheLoginOnTheVolume() throws Exception {
    fileHolds(REAL);
    docker.answerFor("run", "write", 1, "", "qits-claude-credential: could not write");

    assertEquals(ClaudeHandOver.Kind.REAL, handOver.handOver(runnerDocker.driver(), IMAGE));
  }

  // --- the guard ---------------------------------------------------------------------------------

  @Test
  void theGuardBlocksOnAContainerWhoseImageIsNotLabelledWithTheHook() throws Exception {
    fileHolds(REAL);
    running("c0ffee000001 qits-workspace-old");
    imageOf("c0ffee000001", "sha256:0ld", "");

    assertEquals(ClaudeHandOver.Kind.REAL, handOver.handOver(runnerDocker.driver(), IMAGE));

    assertTrue(egress.puts.isEmpty(), "nothing is handed over");
    assertEquals(List.of("read"), lastArgsOfRuns(), "the file is not touched");
    assertTrue(
        logged.stream()
            .anyMatch(
                l ->
                    l.contains("qits-workspace-old")
                        && l.contains("eu.wohlben.qits.egress-hook=1")
                        && l.contains("the next login probe asks again")),
        logged::toString);
  }

  @Test
  void theGuardBlocksOnAHookedContainerWithoutAPlatformTrustAnchor() throws Exception {
    fileHolds(REAL);
    running("c0ffee000002 qits-desk-unanchored");
    imageOf("c0ffee000002", "sha256:h00k", "1");
    docker.answerFor("exec", ClaudeHandOver.ANCHOR_CHECK, 1, "", "");

    assertEquals(ClaudeHandOver.Kind.REAL, handOver.handOver(runnerDocker.driver(), IMAGE));

    assertTrue(egress.puts.isEmpty(), "without an anchor the hook is off: nothing is handed over");
    assertEquals(List.of("read"), lastArgsOfRuns());
    assertEquals(
        List.of(
            List.of(
                "exec", "c0ffee000002", "sh", "-c",
                "test -s /etc/ssl/qits/anchors.pem && grep -q -F -e"
                    + " '-----BEGIN CERTIFICATE-----' /etc/ssl/qits/anchors.pem")),
        docker.calls("exec"));
    assertTrue(
        logged.stream()
            .anyMatch(
                l ->
                    l.contains("qits-desk-unanchored")
                        && l.contains("/etc/ssl/qits/anchors.pem")),
        logged::toString);
  }

  @Test
  void anExecThatCannotRunIsNoAnchorEither() throws Exception {
    fileHolds(REAL);
    running("c0ffee000003 qits-agent-noshell");
    imageOf("c0ffee000003", "sha256:h00k", "1");
    docker.answerFor("exec", ClaudeHandOver.ANCHOR_CHECK, 126, "", "OCI runtime exec failed");

    assertEquals(ClaudeHandOver.Kind.REAL, handOver.handOver(runnerDocker.driver(), IMAGE));
    assertTrue(egress.puts.isEmpty());
  }

  @Test
  void aHookedAnchoredContainerPassesAndItsImageIsReadByTheIdItRunsNotATag() throws Exception {
    fileHolds(REAL);
    running("c0ffee000004 qits-workspace-new");
    imageOf("c0ffee000004", "sha256:h00k", "1");

    assertEquals(ClaudeHandOver.Kind.PLACEHOLDER, handOver.handOver(runnerDocker.driver(), IMAGE));

    assertEquals(
        List.of("ps", "--filter", "volume=" + DOT_CLAUDE, "--format", PS_FORMAT),
        docker.calls("ps").getFirst(),
        "running containers only, every one mounting the credential volume");
    assertEquals(
        List.of("inspect", "--type", "container", "--format", "{{.Image}}", "c0ffee000004"),
        docker.calls("inspect").getFirst());
    assertTrue(
        docker.calls("image").contains(
            List.of("image", "inspect", "--format", LABEL_FORMAT, "sha256:h00k")),
        docker.calls("image")::toString);
    assertEquals(1, egress.puts.size());
  }

  @Test
  void aListingDockerWouldNotGiveHoldsTheHandOverBack() throws Exception {
    fileHolds(REAL);
    docker.answerFor("ps", PS_FORMAT, 1, "", "Cannot connect to the Docker daemon");

    assertEquals(ClaudeHandOver.Kind.REAL, handOver.handOver(runnerDocker.driver(), IMAGE));
    assertTrue(egress.puts.isEmpty());
  }

  // --- nothing to hand over ----------------------------------------------------------------------

  @Test
  void noFileAPlaceholderOrAnUnreadableFileHandsNothingOver() throws Exception {
    docker.answerFor("run", "read", 3, "", "");
    assertEquals(ClaudeHandOver.Kind.MISSING, handOver.handOver(runnerDocker.driver(), IMAGE));

    fileHolds(PLACEHOLDER);
    assertEquals(ClaudeHandOver.Kind.PLACEHOLDER, handOver.handOver(runnerDocker.driver(), IMAGE));

    fileHolds("{\"claudeAiOauth\": {\"accessToken\": \"sk-ant-");
    assertEquals(ClaudeHandOver.Kind.UNREADABLE, handOver.handOver(runnerDocker.driver(), IMAGE));

    docker.answerFor("run", "read", 125, "", "docker: Error response from daemon");
    assertEquals(ClaudeHandOver.Kind.UNREADABLE, handOver.handOver(runnerDocker.driver(), IMAGE));

    assertTrue(egress.puts.isEmpty());
    assertTrue(docker.calls("ps").isEmpty(), "no guard asked");
    assertFalse(lastArgsOfRuns().contains("write"), "nothing written");
    assertTrue(logged.stream().noneMatch(l -> l.contains("sk-ant-")), logged::toString);
  }

  @Test
  void aPlaceholderClaudeCodeBlankedIsPutBackWholeWithNoPut() throws Exception {
    fileHolds(
        "{\"claudeAiOauth\":{\"accessToken\":\"\",\"refreshToken\":\"qits-egress-placeholder\","
            + "\"expiresAt\":0,\"refreshTokenExpiresAt\":4102444800000,"
            + "\"scopes\":[\"user:file_upload\",\"user:inference\",\"user:mcp_servers\","
            + "\"user:plugins\",\"user:profile\",\"user:sessions:claude_code\"],"
            + "\"subscriptionType\":\"max\",\"rateLimitTier\":\"default_claude_max_20x\"}}");

    assertEquals(ClaudeHandOver.Kind.PLACEHOLDER, handOver.handOver(runnerDocker.driver(), IMAGE));

    assertTrue(egress.puts.isEmpty());
    assertEquals(new JsonObject(PLACEHOLDER), new JsonObject(written()));
  }

  // --- the kill switch ---------------------------------------------------------------------------

  @Test
  void theKillSwitchDefaultsToOnAndRefusesAnythingButTrueOrFalse() throws Exception {
    String name = "QITS_SYSTEM_RUNNER_CLAUDE_HANDOVER";
    assertTrue(ClaudeHandOver.enabled(IDENTITY, Map.<String, String>of()::get));
    assertTrue(ClaudeHandOver.enabled(IDENTITY, Map.of(name, " ")::get));
    assertTrue(ClaudeHandOver.enabled(IDENTITY, Map.of(name, "TRUE")::get));
    assertFalse(ClaudeHandOver.enabled(IDENTITY, Map.of(name, "false")::get));
    RunnerSettings.Invalid invalid =
        assertThrows(
            RunnerSettings.Invalid.class,
            () -> ClaudeHandOver.enabled(IDENTITY, Map.of(name, "no")::get));
    assertTrue(invalid.getMessage().contains(name), invalid.getMessage());
  }

  @Test
  void theEgressBaseDerivesFromTheServerUrlAsNetworkAccessDoes() {
    assertEquals(
        "https://egress.qits.example.eu/egress",
        NodeTunnelUpdate.applicationUrl("https://system.qits.example.eu", "egress"));
    assertEquals(null, NodeTunnelUpdate.applicationUrl("http://localhost:8080", "egress"));
    assertEquals(
        "https://network-access.qits.example.eu/network-access",
        NodeTunnelUpdate.networkAccessUrl("https://system.qits.example.eu"));
  }

  // --- fixtures ----------------------------------------------------------------------------------

  private void fileHolds(String json) throws Exception {
    docker.answerFor("run", "read", 0, json + "\n", "");
  }

  private void running(String... rows) throws Exception {
    docker.answerFor("ps", PS_FORMAT, 0, String.join("\n", rows) + "\n", "");
  }

  private void imageOf(String container, String imageId, String label) throws Exception {
    docker.answerFor("inspect", container, 0, imageId + "\n", "");
    docker.answerFor("image-inspect", imageId, 0, label + "\n", "");
  }

  private List<String> lastArgsOfRuns() {
    return docker.calls("run").stream().map(List::getLast).toList();
  }

  /** The content the last {@code write} run was handed. */
  private String written() {
    List<String> write = docker.calls("run").getLast();
    assertEquals("write", write.getLast(), docker.calls("run")::toString);
    String prefix = ClaudeHandOver.CONTENT_ENV + "=";
    return write.stream()
        .filter(a -> a.startsWith(prefix))
        .map(a -> a.substring(prefix.length()))
        .findFirst()
        .orElseThrow();
  }

  /** The tokens went to the PUT's body and nowhere else: no argv, no log line. */
  private void assertNothingCarriesATokenButTheBody() {
    for (List<String> call : docker.calls()) {
      for (String arg : call) {
        assertFalse(arg.contains(ACCESS) || arg.contains(REFRESH), "a token in " + call);
      }
    }
    for (String line : logged) {
      assertFalse(line.contains(ACCESS) || line.contains(REFRESH), "a token logged: " + line);
    }
  }
}
