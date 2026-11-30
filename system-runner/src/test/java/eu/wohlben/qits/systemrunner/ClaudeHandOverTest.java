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
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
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
  private static final String PS_FORMAT = ClaudeHandOver.PS_FORMAT;
  private static final Instant NOW = Instant.parse("2026-11-29T20:00:00Z");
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
            egress,
            Clock.fixed(NOW, ZoneOffset.UTC));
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
  void aConflictWhileQitsEgressHoldsALoginItCannotUseLeavesTheLiveLoginAlone() throws Exception {
    fileHolds(REAL);
    egress.putStatus = 409;
    egress.getBody =
        FakeEgressDoor.held(null).replace("{\"held\":true,", "{\"held\":true,\"usable\":false,");

    assertEquals(ClaudeHandOver.Kind.REAL, handOver.handOver(runnerDocker.driver(), IMAGE));

    assertEquals(1, egress.gets, "the status door is asked after the 409");
    assertEquals(List.of("read"), lastArgsOfRuns(), "never a write");
    assertTrue(
        logged.stream()
            .anyMatch(
                l ->
                    l.contains("qits-egress holds a login it cannot use; the live login on "
                        + DOT_CLAUDE + " stays")),
        logged::toString);
    assertNothingCarriesATokenButTheBody();
  }

  @Test
  void aConflictWhileQitsEgressHoldsAUsableLoginRewritesTheFile() throws Exception {
    fileHolds(REAL);
    egress.putStatus = 409;
    egress.getBody =
        FakeEgressDoor.held(null).replace("{\"held\":true,", "{\"held\":true,\"usable\":true,");

    assertEquals(ClaudeHandOver.Kind.PLACEHOLDER, handOver.handOver(runnerDocker.driver(), IMAGE));

    assertEquals(1, egress.gets);
    assertEquals(new JsonObject(PLACEHOLDER), new JsonObject(written()));
  }

  @Test
  void aConflictWhoseStatusSaysNothingOfUsableCountsAsUsable() throws Exception {
    fileHolds(REAL);
    egress.putStatus = 409;
    egress.getBody = FakeEgressDoor.held(null);

    assertEquals(ClaudeHandOver.Kind.PLACEHOLDER, handOver.handOver(runnerDocker.driver(), IMAGE));
    assertEquals(new JsonObject(PLACEHOLDER), new JsonObject(written()));
  }

  @Test
  void anAdoptionStoredWith204NeverAsksTheStatusDoor() throws Exception {
    fileHolds(REAL);

    assertEquals(ClaudeHandOver.Kind.PLACEHOLDER, handOver.handOver(runnerDocker.driver(), IMAGE));
    assertEquals(0, egress.gets);
  }

  @Test
  void aReplaceAnswered422LeavesTheFileAlone() throws Exception {
    fileHolds(REAL);
    String refreshed =
        REAL.replace(ACCESS, "sk-ant-oat01-REFRESHED-ACCESS")
            .replace(REFRESH, "sk-ant-ort01-REFRESHED-REFRESH");
    egress.onPut =
        () -> {
          if (egress.puts.size() == 1) {
            fileHolds(refreshed);
          } else {
            egress.putStatus = 422;
          }
        };

    assertEquals(ClaudeHandOver.Kind.REAL, handOver.handOver(runnerDocker.driver(), IMAGE));

    assertEquals(
        List.of("adopt", "replace"), egress.puts.stream().map(FakeEgressDoor.Put::mode).toList());
    assertFalse(lastArgsOfRuns().contains("write"), "never renamed: " + lastArgsOfRuns());
    assertTrue(
        logged.stream().anyMatch(l -> l.contains("(replace): it answered 422")),
        logged::toString);
    assertTrue(
        logged.stream().noneMatch(l -> l.contains("REFRESHED")), "no token logged: " + logged);
  }

  @Test
  void aServerErrorOrAnUnreachableEgressLeavesTheFileUntouched() throws Exception {
    fileHolds(REAL);
    egress.putStatus = 503;

    assertEquals(ClaudeHandOver.Kind.REAL, handOver.handOver(runnerDocker.driver(), IMAGE));
    assertEquals(List.of("read"), lastArgsOfRuns(), "no write, no re-read");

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
    running("c0ffee000001 running qits-workspace-old");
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
    running("c0ffee000002 running qits-desk-unanchored");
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
    running("c0ffee000003 running qits-agent-noshell");
    imageOf("c0ffee000003", "sha256:h00k", "1");
    docker.answerFor("exec", ClaudeHandOver.ANCHOR_CHECK, 126, "", "OCI runtime exec failed");

    assertEquals(ClaudeHandOver.Kind.REAL, handOver.handOver(runnerDocker.driver(), IMAGE));
    assertTrue(egress.puts.isEmpty());
  }

  @Test
  void aHookedAnchoredContainerPassesAndItsImageIsReadByTheIdItRunsNotATag() throws Exception {
    fileHolds(REAL);
    running("c0ffee000004 running qits-workspace-new");
    imageOf("c0ffee000004", "sha256:h00k", "1");

    assertEquals(ClaudeHandOver.Kind.PLACEHOLDER, handOver.handOver(runnerDocker.driver(), IMAGE));

    assertEquals(
        List.of("ps", "-a", "--filter", "volume=" + DOT_CLAUDE, "--format", PS_FORMAT),
        docker.calls("ps").getFirst(),
        "every container mounting the credential volume, running or stopped");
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
  void aStoppedContainerOnAnUnhookedImageBlocks() throws Exception {
    fileHolds(REAL);
    running("c0ffee000005 exited qits-workspace-stopped-old");
    imageOf("c0ffee000005", "sha256:0ld", "");

    assertEquals(ClaudeHandOver.Kind.REAL, handOver.handOver(runnerDocker.driver(), IMAGE));

    assertTrue(egress.puts.isEmpty());
    assertEquals(List.of("read"), lastArgsOfRuns());
    assertTrue(
        logged.stream()
            .anyMatch(
                l ->
                    l.contains("qits-workspace-stopped-old (exited)")
                        && l.contains("eu.wohlben.qits.egress-hook=1")),
        logged::toString);
  }

  @Test
  void aStoppedContainerOnAHookedImageBlocksTooForItsAnchorCannotBeChecked() throws Exception {
    fileHolds(REAL);
    running(
        "c0ffee000006 running qits-workspace-new",
        "c0ffee000007 exited qits-desk-stopped",
        "c0ffee000008 created qits-agent-created");
    imageOf("c0ffee000006", "sha256:h00k", "1");
    imageOf("c0ffee000007", "sha256:h00k", "1");
    imageOf("c0ffee000008", "sha256:h00k", "1");

    assertEquals(ClaudeHandOver.Kind.REAL, handOver.handOver(runnerDocker.driver(), IMAGE));

    assertTrue(egress.puts.isEmpty(), "nothing is handed over");
    assertEquals(List.of("read"), lastArgsOfRuns());
    assertEquals(
        List.of(List.of("exec", "c0ffee000006", "sh", "-c", ClaudeHandOver.ANCHOR_CHECK)),
        docker.calls("exec"),
        "only a running container is exec'd into");
    assertTrue(
        logged.stream()
            .anyMatch(
                l ->
                    l.contains("qits-desk-stopped (exited)")
                        && l.contains("qits-agent-created (created)")
                        && l.contains("start or remove them")
                        && !l.contains("qits-workspace-new")),
        logged::toString);
  }

  // --- the refresh race --------------------------------------------------------------------------

  @Test
  void aLoginExpiringWithinTwoHoursWaitsForTheNextTick() throws Exception {
    long soon = NOW.plus(Duration.ofMinutes(119)).toEpochMilli();
    fileHolds(REAL.replace("\"expiresAt\":1796126400000", "\"expiresAt\":" + soon));

    assertEquals(ClaudeHandOver.Kind.REAL, handOver.handOver(runnerDocker.driver(), IMAGE));

    assertTrue(egress.puts.isEmpty());
    assertTrue(docker.calls("ps").isEmpty(), "not even the guard is asked");
    assertEquals(List.of("read"), lastArgsOfRuns());
    assertTrue(logged.stream().anyMatch(l -> l.contains("expires within 2 h")), logged::toString);
  }

  @Test
  void anAlreadyExpiredLoginProceedsToTheHandOverAllTheSame() throws Exception {
    long past = NOW.minus(Duration.ofMinutes(1)).toEpochMilli();
    fileHolds(REAL.replace("\"expiresAt\":1796126400000", "\"expiresAt\":" + past));

    assertEquals(ClaudeHandOver.Kind.PLACEHOLDER, handOver.handOver(runnerDocker.driver(), IMAGE));

    assertEquals(1, egress.puts.size());
    assertEquals("adopt", egress.puts.getFirst().mode());
    assertEquals(new JsonObject(PLACEHOLDER), new JsonObject(written()));
    assertFalse(
        logged.stream().anyMatch(l -> l.contains("expires within 2 h")), logged::toString);
  }

  @Test
  void aFileRefreshedBetweenThePutAndTheRenameIsReplacedThenRenamed() throws Exception {
    fileHolds(REAL);
    String refreshed =
        REAL.replace(ACCESS, "sk-ant-oat01-REFRESHED-ACCESS")
            .replace(REFRESH, "sk-ant-ort01-REFRESHED-REFRESH");
    egress.onPut =
        () -> {
          if (egress.puts.size() == 1) {
            fileHolds(refreshed);
          }
        };

    assertEquals(ClaudeHandOver.Kind.PLACEHOLDER, handOver.handOver(runnerDocker.driver(), IMAGE));

    assertEquals(
        List.of("adopt", "replace"), egress.puts.stream().map(FakeEgressDoor.Put::mode).toList());
    assertEquals(
        "sk-ant-ort01-REFRESHED-REFRESH",
        new JsonObject(egress.puts.getLast().body()).getString("refreshToken"),
        "the refreshed login is what qits-egress ends up holding");
    assertEquals(List.of("read", "read", "read", "write"), lastArgsOfRuns());
    String expected = read(refreshed).substring(0, 64);
    assertTrue(
        docker.calls("run").getLast().contains(ClaudeHandOver.EXPECT_ENV + "=" + expected),
        "the rename is conditional on the file still being the one egress holds");
    assertTrue(
        logged.stream().noneMatch(l -> l.contains("REFRESHED")), "no token logged: " + logged);
  }

  @Test
  void aFileThatChangesInEveryRoundIsNeverRenamed() throws Exception {
    fileHolds(REAL);
    int[] version = {0};
    egress.onPut =
        () -> {
          version[0]++;
          fileHolds(
              REAL.replace(REFRESH, "sk-ant-ort01-ROUND-" + version[0])
                  .replace(ACCESS, "sk-ant-oat01-ROUND-" + version[0]));
        };

    assertEquals(ClaudeHandOver.Kind.REAL, handOver.handOver(runnerDocker.driver(), IMAGE));

    assertEquals(
        List.of("adopt", "replace", "replace", "replace"),
        egress.puts.stream().map(FakeEgressDoor.Put::mode).toList(),
        "the adoption, then one replace per round");
    assertFalse(lastArgsOfRuns().contains("write"), "never renamed: " + lastArgsOfRuns());
    assertTrue(
        logged.stream().anyMatch(l -> l.contains("changed in each of 3 rounds")),
        logged::toString);
  }

  @Test
  void aRenameTheScriptRefusesBecauseTheFileChangedIsReadAgainNotTakenForDone() throws Exception {
    fileHolds(REAL);
    docker.answerFor("run", "write", ClaudeHandOver.CHANGED_EXIT, "", "changed since it was read");

    assertEquals(ClaudeHandOver.Kind.REAL, handOver.handOver(runnerDocker.driver(), IMAGE));
    assertEquals(
        List.of("read", "read", "write", "read", "write", "read", "write"), lastArgsOfRuns());
  }

  @Test
  void theScriptReadsWithADigestAndRenamesOnlyWhileTheFileIsUnchanged() throws Exception {
    Path config = dir.resolve("home").resolve(".claude");
    assertEquals(3, script(config, "read", null, null).exitCode, "no file yet");

    assertEquals(0, script(config, "write", REAL, null).exitCode, "an unconditional write");
    Path file = config.resolve(".credentials.json");
    assertEquals(
        "rw-------",
        java.nio.file.attribute.PosixFilePermissions.toString(
            java.nio.file.Files.getPosixFilePermissions(file)),
        "chmod 600");
    Run read = script(config, "read", null, null);
    assertEquals(0, read.exitCode);
    assertEquals(read(REAL), read.stdout, "the digest of the file, then the file");

    String digest = read.stdout.substring(0, 64);
    java.nio.file.Files.writeString(file, "{\"changed\":true}\n");
    assertEquals(4, script(config, "write", PLACEHOLDER, digest).exitCode, "changed: no rename");
    assertEquals("{\"changed\":true}\n", java.nio.file.Files.readString(file));
    try (var left = java.nio.file.Files.list(config)) {
      assertEquals(1, left.count(), "no temp file left behind");
    }

    String now = script(config, "read", null, null).stdout.substring(0, 64);
    assertEquals(0, script(config, "write", PLACEHOLDER, now).exitCode);
    assertEquals(PLACEHOLDER + "\n", java.nio.file.Files.readString(file));
  }

  private record Run(int exitCode, String stdout) {}

  /** {@link ClaudeHandOver#SCRIPT} under a real bash, as the container runs it. */
  private static Run script(Path config, String mode, String content, String expect)
      throws Exception {
    ProcessBuilder run =
        new ProcessBuilder("bash", "-c", ClaudeHandOver.SCRIPT, ClaudeHandOver.SCRIPT_NAME, mode);
    run.environment().put("CLAUDE_CONFIG_DIR", config.toString());
    if (content != null) {
      run.environment().put(ClaudeHandOver.CONTENT_ENV, content);
    }
    if (expect != null) {
      run.environment().put(ClaudeHandOver.EXPECT_ENV, expect);
    }
    run.redirectError(ProcessBuilder.Redirect.DISCARD);
    Process process = run.start();
    String out = new String(process.getInputStream().readAllBytes());
    return new Run(process.waitFor(), out);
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
    docker.answerFor("run", "read", 0, read(json), "");
  }

  /** What the {@code read} mode prints for a file holding {@code json}: its SHA-256, then it. */
  static String read(String json) {
    String file = json + "\n";
    return NodeTunnelUpdate.sha256(file.getBytes(java.nio.charset.StandardCharsets.UTF_8))
        + "\n"
        + file;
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
