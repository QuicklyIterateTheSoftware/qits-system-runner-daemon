package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import eu.wohlben.qits.runner.toolkit.RunnerIdentity;
import eu.wohlben.qits.systemrunner.protocol.DesiredState;
import eu.wohlben.qits.systemrunner.protocol.DockerStatus;
import eu.wohlben.qits.systemrunner.protocol.Exec;
import eu.wohlben.qits.systemrunner.protocol.ExecOp;
import eu.wohlben.qits.systemrunner.protocol.ExecReport;
import eu.wohlben.qits.systemrunner.protocol.ExecResult;
import eu.wohlben.qits.systemrunner.protocol.ExecState;
import eu.wohlben.qits.systemrunner.protocol.LeaseEntry;
import eu.wohlben.qits.systemrunner.protocol.LeaseSpec;
import eu.wohlben.qits.systemrunner.protocol.Limits;
import eu.wohlben.qits.systemrunner.protocol.SlotType;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerProtocol;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * Commands in a lease (qits-3601), with the real scripts: a "docker" that runs {@code docker exec
 * <container> <command…>} as the command itself on this machine, and answers the container's
 * inspect from a file. So START, STATES, PAGE and CANCEL run as they run in a container.
 */
@EnabledOnOs(OS.LINUX)
class LeaseExecsTest {

  private static final RunnerIdentity IDENTITY = SystemRunnerIdentity.IDENTITY;
  private static final String TARGET = "r1";
  private static final String L1 = "8273c743-e0bb-4d93-90d4-391aa10d9151";
  private static final String IMAGE = "registry.example/qits/build-images/ci-slot:1";
  private static final String SECRET = "lease-token-0123456789";

  @TempDir Path dir;

  private Path base;
  private Path work;
  private Path inspect;
  private Path fail;
  private final Map<String, LeaseEntry> estate = new HashMap<>();
  private LeaseExecs execs;

  @BeforeEach
  void setUp() throws Exception {
    base = dir.resolve("execs");
    work = Files.createDirectories(dir.resolve("work"));
    inspect = dir.resolve("inspect");
    fail = dir.resolve("fail");
    Path docker = dir.resolve("docker");
    Files.writeString(
        docker,
        """
        #!/bin/sh
        if [ -f "%s" ]; then echo "docker broke" >&2; exit 1; fi
        case "$1" in
          exec) shift 2; exec "$@" ;;
          inspect) cat "%s" 2>/dev/null; exit 0 ;;
        esac
        exit 0
        """
            .formatted(fail, inspect));
    Files.setPosixFilePermissions(docker, PosixFilePermissions.fromString("rwx------"));
    running(L1);
    RunnerDocker runner = new RunnerDocker(IDENTITY, docker.toString(), Duration.ofSeconds(20));
    estate.put(L1, release(L1, null));
    execs =
        new LeaseExecs(
            runner,
            new TargetNames(IDENTITY, TARGET),
            new LeaseContainers(IDENTITY, TARGET, runner),
            id -> Optional.ofNullable(estate.get(id)),
            base.toString());
  }

  private void running(String leaseId) throws Exception {
    Files.writeString(
        inspect, "c1|running|0|" + leaseId + "|RELEASE|h|m|false|null|0|net |1073741824\n");
  }

  private static LeaseEntry release(String leaseId, String role) {
    Map<String, String> env = new LinkedHashMap<>();
    env.put("QITS_TOKEN", SECRET);
    return new LeaseEntry(
        leaseId,
        SlotType.RELEASE,
        DesiredState.RUNNING,
        new LeaseSpec(IMAGE, env, "1001", new Limits("1g", null, null, null, null)),
        "h",
        "rel-r1",
        null,
        0,
        null,
        role);
  }

  private ExecResult ask(ExecOp op, String execId, List<String> argv, Map<String, String> env,
      String workdir, Long offset) {
    return execs.answer(new Exec(UUID.randomUUID(), op, L1, execId, argv, env, workdir, offset));
  }

  private ExecResult start(String execId, Map<String, String> env, String... argv) {
    return ask(ExecOp.START, execId, List.of(argv), env, work.toString(), null);
  }

  private ExecReport state(String execId) {
    return ask(ExecOp.STATES, null, null, null, null, null).execs().stream()
        .filter(r -> r.execId().equals(execId))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no " + execId));
  }

  private ExecReport awaitEnd(String execId) throws InterruptedException {
    awaitTrue(() -> state(execId).state() != ExecState.RUNNING);
    return state(execId);
  }

  @Test
  void aCommandRunsInItsWorkdirWithItsOwnEnvironmentAndEndsWithItsExitCode() throws Exception {
    Map<String, String> env = new LinkedHashMap<>();
    env.put("QITS_STEP_TOKEN", "step-token-abcdef");
    env.put("PLAIN", "plain-value");
    ExecResult started =
        start("e1", env, "sh", "-c", "pwd; echo $PLAIN; echo $QITS_STEP_TOKEN; echo $QITS_TOKEN"
            + "; echo oops >&2; exit 3");
    assertEquals(DockerStatus.OK, started.status(), started::toString);
    assertEquals(
        List.of(new ExecReport("e1", ExecState.RUNNING, null, null, null)), started.execs());
    assertEquals(1, execs.held(), "the step token is held, to redact it");

    ExecReport done = awaitEnd("e1");
    assertEquals(new ExecReport("e1", ExecState.EXITED, 3, false, null), done);

    ExecResult page = ask(ExecOp.LOG_PAGE, "e1", null, null, null, 0L);
    assertEquals(DockerStatus.OK, page.status());
    assertEquals(work + "\nplain-value\n***\n\noops\n", page.text(),
        "the step's secret redacted, stderr joined; the lease's own token is not in its env");
    assertFalse(page.more());
    assertEquals(
        (long) (work + "\nplain-value\nstep-token-abcdef\n\noops\n")
            .getBytes(StandardCharsets.UTF_8).length,
        page.offset(),
        "the cursor counts the log's bytes, not the redacted text's");
    ExecResult after = ask(ExecOp.LOG_PAGE, "e1", null, null, null, page.offset());
    assertEquals("", after.text());
    assertEquals(page.offset(), after.offset());
    assertFalse(Files.readString(base.resolve("e1/log")).contains("***"), "the file is the log");
    for (Path f : List.of(base.resolve("e1/oom0"), base.resolve("e1/exit"), base.resolve("e1/pid"))) {
      assertFalse(Files.readString(f).contains("step-token"), f.toString());
    }
  }

  @Test
  void theLeasesOwnSecretIsRedactedTooAndALongLogComesInWholeLinePages() throws Exception {
    start("e2", Map.of(), "sh", "-c", "echo " + SECRET + "; i=0; while [ $i -lt 40000 ]; do"
        + " echo line-$i; i=$((i+1)); done");
    awaitEnd("e2");
    long size = Files.size(base.resolve("e2/log"));
    assertTrue(size > LeaseExecs.PAGE_BYTES, "more than one page: " + size);

    ExecResult first = ask(ExecOp.LOG_PAGE, "e2", null, null, null, null);
    assertTrue(first.more());
    assertTrue(first.text().startsWith("***\nline-0\n"), first.text().substring(0, 30));
    assertTrue(first.text().endsWith("\n"), "whole lines");
    ExecResult second = ask(ExecOp.LOG_PAGE, "e2", null, null, null, first.offset());
    assertFalse(second.more());
    assertEquals(size, second.offset());
    assertTrue(second.text().endsWith("line-39999\n"));
    String whole = first.text() + second.text();
    assertEquals(40001, whole.split("\n").length, "nothing lost or doubled between pages");
  }

  @Test
  void aCancelEndsTheCommandAndEveryProcessItStarted() throws Exception {
    start("e3", Map.of(), "sh", "-c", "sleep 60 & sleep 60; echo never");
    awaitTrue(() -> Files.exists(base.resolve("e3/pid")));
    assertEquals(ExecState.RUNNING, state("e3").state());

    ExecResult cancelled = ask(ExecOp.CANCEL, "e3", null, null, null, null);
    assertEquals(DockerStatus.OK, cancelled.status(), cancelled::toString);
    assertEquals(
        List.of(new ExecReport("e3", ExecState.CANCELLED, null, null, "cancelled")),
        cancelled.execs());
    String pid = Files.readString(base.resolve("e3/pid")).strip();
    awaitTrue(() -> !Files.exists(Path.of("/proc/" + pid)));
    assertFalse(Files.readString(base.resolve("e3/log")).contains("never"));

    ExecResult again = ask(ExecOp.CANCEL, "e3", null, null, null, null);
    assertEquals(ExecState.CANCELLED, again.execs().getFirst().state(), "idempotent");
  }

  @Test
  void aCancelOfACommandThatEndedChangesNothing() throws Exception {
    start("e4", Map.of(), "true");
    awaitEnd("e4");
    ExecResult cancelled = ask(ExecOp.CANCEL, "e4", null, null, null, null);
    assertEquals(new ExecReport("e4", ExecState.EXITED, 0, false, null), cancelled.execs().getFirst());
  }

  @Test
  void anIdTakenIsRefusedAndAWorkdirThatIsNotThereEndsWith126() throws Exception {
    start("e5", Map.of(), "true");
    ExecResult twice = start("e5", Map.of(), "true");
    assertEquals(DockerStatus.REFUSED, twice.status());
    assertTrue(twice.detail().contains("exists already"), twice.detail());

    ask(ExecOp.START, "e6", List.of("true"), Map.of(), "/no/such/dir", null);
    assertEquals(126, awaitEnd("e6").exitCode());
    assertTrue(
        ask(ExecOp.LOG_PAGE, "e6", null, null, null, 0L).text().contains("cannot enter /no/such/dir"));
  }

  @Test
  void theDefaultWorkdirIsTheWorkspaceOrThePreparersWork() throws Exception {
    ask(ExecOp.START, "e7", List.of("pwd"), Map.of(), null, null);
    awaitEnd("e7");
    String seven = ask(ExecOp.LOG_PAGE, "e7", null, null, null, 0L).text();
    assertTrue(
        seven.equals("/workspace\n") || seven.contains("cannot enter /workspace\n"),
        "it ran in /workspace, or said it could not: " + seven);
    estate.put(L1, release(L1, SystemRunnerProtocol.ROLE_PREPARER));
    ask(ExecOp.START, "e8", List.of("true"), Map.of(), null, null);
    awaitEnd("e8");
    assertTrue(
        ask(ExecOp.LOG_PAGE, "e8", null, null, null, 0L).text().contains("cannot enter /work\n"));
  }

  @Test
  void aShellThatDiedWithoutAnExitRecordIsFailed() throws Exception {
    start("e9", Map.of(), "sleep", "60");
    awaitTrue(() -> Files.exists(base.resolve("e9/pid")));
    String pid = Files.readString(base.resolve("e9/pid")).strip();
    new ProcessBuilder("kill", "-KILL", "--", "-" + pid).start().waitFor();
    new ProcessBuilder("kill", "-KILL", pid).start().waitFor();
    ExecReport failed = awaitEnd("e9");
    assertEquals(ExecState.FAILED, failed.state());
    assertNull(failed.exitCode());
  }

  @Test
  void whatIsNotARunningReleaseLeaseOrAKnownCommandIsNotFound() throws Exception {
    assertEquals(
        DockerStatus.NOT_FOUND,
        execs.answer(new Exec(UUID.randomUUID(), ExecOp.STATES, "other", null, null, null, null, null))
            .status());
    estate.put("ended", new LeaseEntry("ended", SlotType.RELEASE, DesiredState.ENDED, null, null,
        null, null));
    assertEquals(
        DockerStatus.NOT_FOUND,
        execs.answer(new Exec(UUID.randomUUID(), ExecOp.STATES, "ended", null, null, null, null, null))
            .status());
    LeaseEntry ws = new LeaseEntry("ws", SlotType.WORKSPACE, DesiredState.RUNNING,
        new LeaseSpec(IMAGE, Map.of(), "1000", null), "h", "ws-1", null);
    estate.put("ws", ws);
    assertEquals(
        DockerStatus.NOT_FOUND,
        execs.answer(new Exec(UUID.randomUUID(), ExecOp.STATES, "ws", null, null, null, null, null))
            .status(),
        "commands run in RELEASE leases alone");
    assertEquals(DockerStatus.NOT_FOUND, ask(ExecOp.LOG_PAGE, "nope", null, null, null, 0L).status());
    assertEquals(DockerStatus.NOT_FOUND, ask(ExecOp.CANCEL, "nope", null, null, null, null).status());
    assertEquals(List.of(), ask(ExecOp.STATES, null, null, null, null, null).execs(), "none yet");

    Files.writeString(inspect, "c1|exited|0|" + L1 + "|RELEASE|h|m|false|null|0|net |0\n");
    ExecResult stopped = start("e10", Map.of(), "true");
    assertEquals(DockerStatus.NOT_FOUND, stopped.status());
    assertTrue(stopped.detail().contains("no running container"), stopped.detail());
    Files.writeString(inspect, "");
    assertEquals(DockerStatus.NOT_FOUND, start("e10", Map.of(), "true").status());
  }

  @Test
  void anIdAKeyAWorkdirOrACommandItCannotTakeIsRefused() {
    assertEquals(DockerStatus.REFUSED, start("../x", Map.of(), "true").status());
    assertEquals(DockerStatus.REFUSED, start("e1", Map.of("A-B", "x"), "true").status());
    assertEquals(
        DockerStatus.REFUSED,
        ask(ExecOp.START, "e1", List.of("true"), Map.of(), "relative", null).status());
    assertEquals(DockerStatus.REFUSED, start("e1", Map.of(), "echo", "a\0b").status());
  }

  @Test
  void dockerThatFailsIsAFailedAnswer() throws Exception {
    start("e11", Map.of(), "true");
    awaitEnd("e11");
    Files.writeString(fail, "");
    // the inspect fails first: a container docker cannot say anything about
    for (ExecResult r :
        List.of(
            start("e12", Map.of(), "true"),
            ask(ExecOp.STATES, null, null, null, null, null),
            ask(ExecOp.LOG_PAGE, "e11", null, null, null, 0L),
            ask(ExecOp.CANCEL, "e11", null, null, null, null))) {
      assertEquals(DockerStatus.FAILED, r.status(), r::toString);
    }
  }

  @Test
  void dockerExecThatFailsAfterTheInspectIsAFailedAnswer() throws Exception {
    Path docker = dir.resolve("docker2");
    Files.writeString(
        docker,
        """
        #!/bin/sh
        case "$1" in
          inspect) cat "%s"; exit 0 ;;
          exec) echo "exec broke" >&2; exit 1 ;;
        esac
        """
            .formatted(inspect));
    Files.setPosixFilePermissions(docker, PosixFilePermissions.fromString("rwx------"));
    RunnerDocker runner = new RunnerDocker(IDENTITY, docker.toString(), Duration.ofSeconds(20));
    LeaseExecs broken =
        new LeaseExecs(
            runner,
            new TargetNames(IDENTITY, TARGET),
            new LeaseContainers(IDENTITY, TARGET, runner),
            id -> Optional.ofNullable(estate.get(id)),
            base.toString());
    for (ExecOp op : ExecOp.values()) {
      ExecResult r =
          broken.answer(
              new Exec(UUID.randomUUID(), op, L1, "e1", List.of("true"), Map.of(), null, 0L));
      assertEquals(DockerStatus.FAILED, r.status(), op + ": " + r);
      assertTrue(r.detail().contains("exec broke"), r.detail());
    }
  }

  @Test
  void anUnreadableLogSizeIsAFailedAnswer() throws Exception {
    Files.createDirectories(base.resolve("bad"));
    Path docker = dir.resolve("docker3");
    Files.writeString(
        docker,
        """
        #!/bin/sh
        case "$1" in
          inspect) cat "%s"; exit 0 ;;
          exec) echo "not a number"; exit 0 ;;
        esac
        """
            .formatted(inspect));
    Files.setPosixFilePermissions(docker, PosixFilePermissions.fromString("rwx------"));
    RunnerDocker runner = new RunnerDocker(IDENTITY, docker.toString(), Duration.ofSeconds(20));
    LeaseExecs odd =
        new LeaseExecs(
            runner,
            new TargetNames(IDENTITY, TARGET),
            new LeaseContainers(IDENTITY, TARGET, runner),
            id -> Optional.ofNullable(estate.get(id)),
            base.toString());
    ExecResult r =
        odd.answer(new Exec(UUID.randomUUID(), ExecOp.LOG_PAGE, L1, "bad", null, null, null, 0L));
    assertEquals(DockerStatus.FAILED, r.status());
  }

  @Test
  void theStatesAreReadLineByLineAndAnOomKillIsAnExitWith137AndARisenCount() {
    List<ExecReport> reports =
        LeaseExecs.parseStates(
            "b EXITED 137 2 3\n"
                + "a EXITED 137 2 2\n"
                + "c EXITED x y z\n"
                + "d CANCELLED\n"
                + "e FAILED\n"
                + "f RUNNING\n"
                + "g LOST\n"
                + "../h RUNNING\n"
                + "lonely\n"
                + "\n"
                + "i EXITED\n");
    assertEquals(
        List.of(
            new ExecReport("a", ExecState.EXITED, 137, false, null),
            new ExecReport(
                "b",
                ExecState.EXITED,
                137,
                true,
                "the kernel's OOM killer ended it: the lease's memory was too small"),
            new ExecReport("c", ExecState.EXITED, null, false, null),
            new ExecReport("d", ExecState.CANCELLED, null, null, "cancelled"),
            new ExecReport(
                "e", ExecState.FAILED, null, null, "its shell ended without an exit code"),
            new ExecReport("f", ExecState.RUNNING, null, null, null),
            new ExecReport("i", ExecState.EXITED, null, false, null)),
        reports);
    assertEquals(List.of(), LeaseExecs.parseStates(null));
  }

  @Test
  void secretsAreTheLongValuesOfSecretKeysAndAreKeptWhileTheirLeaseRuns() {
    Map<String, String> env = new LinkedHashMap<>();
    env.put("QITS_TOKEN", "long-enough-token");
    env.put("API_TOKEN", "short");
    env.put("PLAIN", "not-a-secret-value");
    env.put("PASSWORD", null);
    assertEquals(List.of("long-enough-token"), LeaseExecs.secretsOf(env));

    start("e13", Map.of("QITS_TOKEN", "long-enough-token"), "true");
    assertEquals(1, execs.held());
    execs.retain(Set.of(L1));
    assertEquals(1, execs.held());
    execs.retain(Set.of());
    assertEquals(0, execs.held(), "forgotten when the lease ends");
  }

  @Test
  void anExceptionIsAFailedAnswerNamingIt() {
    LeaseExecs throwing =
        new LeaseExecs(
            null,
            new TargetNames(IDENTITY, TARGET),
            null,
            id -> {
              throw new IllegalStateException("estate unreadable");
            },
            base.toString());
    ExecResult r = throwing.answer(new Exec(UUID.randomUUID(), ExecOp.STATES, L1, null, null,
        null, null, null));
    assertEquals(DockerStatus.FAILED, r.status());
    assertTrue(r.detail().contains("estate unreadable"), r.detail());
  }

  private static void awaitTrue(BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
      Thread.sleep(50);
    }
    assertTrue(condition.getAsBoolean(), "not within 20 s");
  }
}
