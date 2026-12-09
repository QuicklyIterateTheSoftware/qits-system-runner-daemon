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

  private String base;
  private Path calls;
  private Path sweeps;
  private Path failStates;
  private Path failSweep;
  private final Map<String, Integer> uids = new HashMap<>();
  private Path work;
  private Path inspect;
  private Path fail;
  private final Map<String, LeaseEntry> estate = new HashMap<>();
  private LeaseExecs execs;

  @BeforeEach
  void setUp() throws Exception {
    base = dir.resolve("x.").toString();
    work = Files.createDirectories(dir.resolve("work"));
    inspect = dir.resolve("inspect");
    fail = dir.resolve("fail");
    calls = dir.resolve("calls");
    sweeps = dir.resolve("sweeps");
    failStates = dir.resolve("fail-states");
    failSweep = dir.resolve("fail-sweep");
    Path docker = dir.resolve("docker");
    // docker exec [-i] [-u user] <container> <command…>, run here as this user; every argv is
    // logged, so a suite sees that no value of the environment is on a command line. The sweep is
    // logged and never run: here it would kill this user's every process.
    Files.writeString(
        docker,
        """
        #!/bin/sh
        if [ -f "%1$s" ]; then echo "docker broke" >&2; exit 1; fi
        case "$1" in
          exec)
            shift
            u=default
            while :; do
              case "$1" in
                -i) shift ;;
                -u) u=$2; shift 2 ;;
                *) break ;;
              esac
            done
            shift
            printf '%%s %%s\n' "$u" "$*" >> "%3$s"
            for a in "$@"; do
              if [ "$a" = qits-exec-sweep ]; then
                echo "$u" >> "%4$s"
                [ -f "%6$s" ] && { echo "sweep broke" >&2; exit 1; }
                exit 0
              fi
            done
            case "$*" in *"for id in"*) [ -f "%5$s" ] && { echo "states broke" >&2; exit 1; } ;; esac
            exec "$@" ;;
          inspect) cat "%2$s" 2>/dev/null; exit 0 ;;
        esac
        exit 0
        """
            .formatted(fail, inspect, calls, sweeps, failStates, failSweep));
    Files.setPosixFilePermissions(docker, PosixFilePermissions.fromString("rwx------"));
    running(L1);
    uids.put("rel-me", me());
    RunnerDocker runner = new RunnerDocker(IDENTITY, docker.toString(), Duration.ofSeconds(20));
    estate.put(L1, release(L1, null));
    execs =
        new LeaseExecs(
            runner,
            new TargetNames(IDENTITY, TARGET),
            new LeaseContainers(IDENTITY, TARGET, runner),
            id -> Optional.ofNullable(estate.get(id)),
            key -> Optional.ofNullable(uids.get(key)),
            base);
  }

  private static int me() throws Exception {
    return Integer.parseInt(
        new String(new ProcessBuilder("id", "-u").start().getInputStream().readAllBytes()).strip());
  }

  private Path ed(String execId) {
    return Path.of(base + execId);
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
    return ask(op, execId, argv, env, workdir, offset, null, op == ExecOp.LOG_PAGE ? false : null);
  }

  private ExecResult ask(ExecOp op, String execId, List<String> argv, Map<String, String> env,
      String workdir, Long offset, String workKey, Boolean secretEnv) {
    return execs.answer(
        new Exec(UUID.randomUUID(), op, L1, execId, argv, env, workdir, offset, workKey, secretEnv));
  }

  private ExecResult states(String... ids) {
    return execs.answer(
        new Exec(
            UUID.randomUUID(), ExecOp.STATES, L1, null, null, null, null, null, null, null,
            List.of(ids)));
  }

  private void preparer() {
    estate.put(L1, release(L1, SystemRunnerProtocol.ROLE_PREPARER));
  }

  /** In the preparer, a command for request rel-me, whose user is this one. */
  private ExecResult start(String execId, Map<String, String> env, String... argv) {
    String key = SystemRunnerProtocol.ROLE_PREPARER.equals(estate.get(L1).role()) ? "rel-me" : null;
    return ask(ExecOp.START, execId, List.of(argv), env, work.toString(), null, key, null);
  }

  private ExecReport state(String execId) {
    return states(execId).execs().stream()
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
    preparer();
    Map<String, String> env = new LinkedHashMap<>();
    env.put("QITS_STEP_TOKEN", "step-token-abcdef");
    env.put("PLAIN", "plain value with spaces");
    env.put("UNICODE", "grün");
    ExecResult started =
        start("e1", env, "sh", "-c", "pwd; echo $PLAIN; echo $UNICODE; echo $QITS_STEP_TOKEN;"
            + " echo $QITS_TOKEN; echo oops >&2; exit 3");
    assertEquals(DockerStatus.OK, started.status(), started::toString);
    assertEquals(
        List.of(new ExecReport("e1", ExecState.RUNNING, null, null, null)), started.execs());
    assertEquals(1, execs.held(), "the step token is held, to redact it");

    ExecReport done = awaitEnd("e1");
    assertEquals(new ExecReport("e1", ExecState.EXITED, 3, false, null), done);

    ExecResult page = ask(ExecOp.LOG_PAGE, "e1", null, null, null, 0L, null, true);
    assertEquals(DockerStatus.OK, page.status());
    assertEquals(work + "\nplain value with spaces\ngrün\n***\n\noops\n", page.text(),
        "the step's secret redacted, stderr joined; the lease's own token is not in its env");
    assertFalse(page.more());
    assertEquals(
        (long) (work + "\nplain value with spaces\ngrün\nstep-token-abcdef\n\noops\n")
            .getBytes(StandardCharsets.UTF_8).length,
        page.offset(),
        "the cursor counts the log's bytes, not the redacted text's");
    ExecResult after = ask(ExecOp.LOG_PAGE, "e1", null, null, null, page.offset(), null, true);
    assertEquals("", after.text());
    assertEquals(page.offset(), after.offset());
    assertFalse(Files.readString(ed("e1").resolve("log")).contains("***"), "the file is the log");
    for (Path f : List.of(ed("e1").resolve("oom0"), ed("e1").resolve("exit"), ed("e1").resolve("pid"))) {
      assertFalse(Files.readString(f).contains("step-token"), f.toString());
    }
    String argv = Files.readString(calls);
    assertFalse(argv.contains("step-token-abcdef"), "no value on a docker command line");
    assertFalse(argv.contains("plain value"), "no value on a docker command line");
    assertEquals("rwx--x--x", perms(ed("e1")), "others enter it and read its states");
    assertEquals("rw-------", perms(ed("e1").resolve("log")), "only its user reads its log");
    assertEquals("rw-r--r--", perms(ed("e1").resolve("exit")));
  }

  private static String perms(Path path) throws Exception {
    return PosixFilePermissions.toString(Files.getPosixFilePermissions(path));
  }

  @Test
  void aRequestsContainerTakesNoSecret() throws Exception {
    ExecResult refused = start("s1", Map.of("QITS_STEP_TOKEN", "step-token-abcdef"), "true");
    assertEquals(DockerStatus.REFUSED, refused.status());
    assertTrue(refused.detail().contains("QITS_STEP_TOKEN"), refused.detail());
    assertFalse(Files.exists(ed("s1")));
    assertEquals(DockerStatus.OK, start("s2", Map.of("PLAIN", "x"), "true").status());
    assertFalse(Files.readString(calls).contains("-u"), "as the container's own user");
    assertFalse(Files.exists(sweeps), "no sweep in a request's container");
  }

  @Test
  void aPreparerCommandForARequestRunsAsItsUserOneAtATimeAfterASweep() throws Exception {
    preparer();
    int me = Integer.parseInt(
        new String(new ProcessBuilder("id", "-u").start().getInputStream().readAllBytes()).strip());
    uids.put("rel-a", me);
    uids.put("rel-b", 200002);
    ExecResult first =
        ask(ExecOp.START, "p1", List.of("sleep", "60"), Map.of(), work.toString(), null, "rel-a", null);
    assertEquals(DockerStatus.OK, first.status(), first::toString);
    assertEquals(me + ":" + me + "\n", Files.readString(sweeps), "swept as rel-a's user first");
    awaitTrue(() -> Files.exists(ed("p1").resolve("pid")));

    ExecResult second =
        ask(ExecOp.START, "p2", List.of("true"), Map.of(), work.toString(), null, "rel-a", null);
    assertEquals(DockerStatus.REFUSED, second.status());
    assertTrue(second.detail().contains("p1 for rel-a is still running"), second.detail());

    ExecResult other =
        ask(ExecOp.START, "p3", List.of("true"), Map.of(), work.toString(), null, "rel-b", null);
    assertEquals(DockerStatus.OK, other.status(), "another request's runs beside it");
    assertTrue(Files.readString(calls).contains("200002:200002 sh -c"), "as rel-b's user");

    ExecResult none =
        ask(ExecOp.START, "p4", List.of("pwd"), Map.of(), null, null, null, null);
    assertEquals(DockerStatus.OK, none.status());
    assertTrue(Files.readString(sweeps).contains("200000:200000"), "the task user for no request");
    awaitEnd("p4");
    assertEquals("/tmp\n", ask(ExecOp.LOG_PAGE, "p4", null, null, null, 0L).text());

    ExecResult own =
        ask(ExecOp.START, "p5", List.of("pwd"), Map.of(), null, null, "rel-b", null);
    awaitEnd("p5");
    assertTrue(
        ask(ExecOp.LOG_PAGE, "p5", null, null, null, 0L).text().contains("cannot enter /work/rel-b"),
        "a request's command runs in its directory");
    assertEquals(DockerStatus.OK, own.status());
    assertEquals(DockerStatus.OK, ask(ExecOp.CANCEL, "p1", null, null, null, null).status());
  }

  @Test
  void aPreparerCommandForARequestThatIsNotBoundIsRefused() throws Exception {
    preparer();
    uids.put("rel-same", 1001);
    for (String key : List.of("rel-missing", "ws-1", "rel-same")) {
      ExecResult r =
          ask(ExecOp.START, "u1", List.of("true"), Map.of(), null, null, key, null);
      assertEquals(DockerStatus.REFUSED, r.status(), key);
      assertTrue(r.detail().contains("is not bound"), r.detail());
    }
  }

  @Test
  void aSweepOrAStatesReadThatFailsStopsThePreparersStart() throws Exception {
    preparer();
    Files.writeString(failSweep, "");
    ExecResult swept = ask(ExecOp.START, "f1", List.of("true"), Map.of(), null, null, null, null);
    assertEquals(DockerStatus.FAILED, swept.status());
    assertTrue(swept.detail().contains("sweep broke"), swept.detail());
    Files.delete(failSweep);
    assertEquals(
        DockerStatus.OK,
        ask(ExecOp.START, "f0", List.of("true"), Map.of(), null, null, null, null).status(),
        "nothing of this user known yet: no states to read");
    Files.writeString(failStates, "");
    ExecResult states = ask(ExecOp.START, "f2", List.of("true"), Map.of(), null, null, null, null);
    assertEquals(DockerStatus.FAILED, states.status());
    assertTrue(states.detail().contains("states were not read"), states.detail());
    assertFalse(Files.exists(ed("f1")));
    assertFalse(Files.exists(ed("f2")));
  }

  @Test
  void aLogStartedWithASecretTheRunnerNoLongerHoldsIsWithheld() throws Exception {
    preparer();
    start("w1", Map.of("QITS_STEP_TOKEN", "step-token-abcdef"), "sh", "-c", "echo $QITS_STEP_TOKEN");
    awaitEnd("w1");
    LeaseExecs restarted =
        new LeaseExecs(
            new RunnerDocker(IDENTITY, dir.resolve("docker").toString(), Duration.ofSeconds(20)),
            new TargetNames(IDENTITY, TARGET),
            new LeaseContainers(
                IDENTITY,
                TARGET,
                new RunnerDocker(IDENTITY, dir.resolve("docker").toString(), Duration.ofSeconds(20))),
            id -> Optional.ofNullable(estate.get(id)),
            key -> Optional.empty(),
            base);
    for (Boolean secretEnv : java.util.Arrays.asList(true, null)) {
      ExecResult withheld =
          restarted.answer(
              new Exec(UUID.randomUUID(), ExecOp.LOG_PAGE, L1, "w1", null, null, null, 0L, null,
                  secretEnv));
      assertEquals(DockerStatus.REFUSED, withheld.status(), String.valueOf(secretEnv));
      assertTrue(withheld.detail().contains("withheld"), withheld.detail());
    }
    ExecResult plain =
        restarted.answer(
            new Exec(UUID.randomUUID(), ExecOp.LOG_PAGE, L1, "w1", null, null, null, 0L, null,
                false));
    assertEquals(DockerStatus.OK, plain.status(), "a command without a secret is served");
    assertEquals(DockerStatus.OK, ask(ExecOp.LOG_PAGE, "w1", null, null, null, 0L, null, true)
        .status(), "the runner that started it still holds it");
  }

  @Test
  void aSecretIsRedactedAcrossPageBoundariesAndFromAnyOffset() {
    byte[] secret = "page-boundary-secret".getBytes(StandardCharsets.UTF_8);
    byte[] log = new byte[LeaseExecs.PAGE_BYTES + 100];
    java.util.Arrays.fill(log, (byte) 'a');
    int at = LeaseExecs.PAGE_BYTES - 5;
    System.arraycopy(secret, 0, log, at, secret.length);

    LeaseExecs.Page first = LeaseExecs.cut(log, 0, 0, log.length, List.of(secret));
    assertTrue(first.text().endsWith("***"), "not cut inside the secret");
    assertFalse(first.text().contains("page-"));
    assertEquals(at + secret.length, first.next(), "the page takes the whole secret");
    assertTrue(first.more());

    int offset = at + 7;
    int from = offset - (secret.length - 1);
    LeaseExecs.Page inside =
        LeaseExecs.cut(
            java.util.Arrays.copyOfRange(log, from, log.length),
            offset - from,
            from,
            log.length,
            List.of(secret));
    assertTrue(inside.text().startsWith("***"), "a page that starts inside a secret hides its tail");
    assertFalse(inside.text().contains("secret"), inside.text().substring(0, 30));

    byte[] lines = "one\ntwo page-boundary-secret\nthree\n".getBytes(StandardCharsets.UTF_8);
    LeaseExecs.Page whole = LeaseExecs.cut(lines, 0, 0, lines.length, List.of(secret, new byte[0]));
    assertEquals("one\ntwo ***\nthree\n", whole.text());
    assertFalse(whole.more());
    LeaseExecs.Page past = LeaseExecs.cut(lines, lines.length, 0, lines.length, List.of(secret));
    assertEquals("", past.text());
    assertEquals(lines.length, past.next());
  }

  @Test
  void aLongLineIsCutBetweenCharactersNeverInsideOne() {
    byte[] log = new byte[LeaseExecs.PAGE_BYTES + 10];
    java.util.Arrays.fill(log, (byte) 'a');
    byte[] umlaut = "ü".getBytes(StandardCharsets.UTF_8);
    System.arraycopy(umlaut, 0, log, LeaseExecs.PAGE_BYTES - 1, 2);
    LeaseExecs.Page page = LeaseExecs.cut(log, 0, 0, log.length, List.of());
    assertEquals(LeaseExecs.PAGE_BYTES - 1, page.next(), "the ü comes whole with the next page");
    assertTrue(page.more());
    byte[] tail = java.util.Arrays.copyOfRange(log, (int) page.next(), log.length);
    assertTrue(
        LeaseExecs.cut(tail, 0, page.next(), log.length, List.of()).text().startsWith("ü"));
    byte[] continuation = new byte[LeaseExecs.PAGE_BYTES + 4];
    java.util.Arrays.fill(continuation, (byte) 0x80);
    assertEquals(
        LeaseExecs.PAGE_BYTES,
        LeaseExecs.cut(continuation, 0, 0, continuation.length, List.of()).next(),
        "a page of no whole character still moves on");
  }

  @Test
  void theEnvironmentGoesOnStdinAsBase64Lines() {
    Map<String, String> env = new LinkedHashMap<>();
    env.put("A", "x y");
    env.put("B", "");
    assertEquals("A=eCB5\nB=\n", LeaseExecs.stdinOf(env));
    assertEquals("1001", LeaseExecs.numericUser(" 1001:1001 "));
    assertEquals("1001", LeaseExecs.numericUser("1001"));
    assertNull(LeaseExecs.numericUser(null));
  }

  @Test
  void theLeasesOwnSecretIsRedactedTooAndALongLogComesInWholeLinePages() throws Exception {
    start("e2", Map.of(), "sh", "-c", "echo " + SECRET + "; i=0; while [ $i -lt 40000 ]; do"
        + " echo line-$i; i=$((i+1)); done");
    awaitEnd("e2");
    long size = Files.size(ed("e2").resolve("log"));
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
    awaitTrue(() -> Files.exists(ed("e3").resolve("pid")));
    assertEquals(ExecState.RUNNING, state("e3").state());

    ExecResult cancelled = ask(ExecOp.CANCEL, "e3", null, null, null, null);
    assertEquals(DockerStatus.OK, cancelled.status(), cancelled::toString);
    assertEquals(
        List.of(new ExecReport("e3", ExecState.CANCELLED, null, null, "cancelled")),
        cancelled.execs());
    String pid = Files.readString(ed("e3").resolve("pid")).strip();
    awaitTrue(() -> !Files.exists(Path.of("/proc/" + pid)));
    assertFalse(Files.readString(ed("e3").resolve("log")).contains("never"));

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
  void theDefaultWorkdirOfARequestsContainerIsTheWorkspace() throws Exception {
    ask(ExecOp.START, "e7", List.of("pwd"), Map.of(), null, null);
    awaitEnd("e7");
    String seven = ask(ExecOp.LOG_PAGE, "e7", null, null, null, 0L).text();
    assertTrue(
        seven.equals("/workspace\n") || seven.contains("cannot enter /workspace\n"),
        "it ran in /workspace, or said it could not: " + seven);
  }

  @Test
  void aShellThatDiedWithoutAnExitRecordIsFailed() throws Exception {
    start("e9", Map.of(), "sleep", "60");
    awaitTrue(() -> Files.exists(ed("e9").resolve("pid")));
    String pid = Files.readString(ed("e9").resolve("pid")).strip();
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
    assertEquals(List.of(), ask(ExecOp.STATES, null, null, null, null, null).execs(), "none asked");
    assertEquals(List.of(), states("e1").execs(), "none yet");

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
            states("e11"),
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
            key -> Optional.empty(),
            base);
    for (ExecOp op : ExecOp.values()) {
      ExecResult r =
          broken.answer(
              new Exec(
                  UUID.randomUUID(), op, L1, "e1", List.of("true"), Map.of(), null, 0L, null,
                  false, List.of("e1")));
      assertEquals(DockerStatus.FAILED, r.status(), op + ": " + r);
      assertTrue(r.detail().contains("exec broke"), r.detail());
    }
  }

  @Test
  void anUnreadableLogSizeIsAFailedAnswer() throws Exception {
    Files.createDirectories(ed("bad"));
    Path docker = dir.resolve("docker3");
    Files.writeString(
        docker,
        """
        #!/bin/sh
        case "$1" in
          inspect) cat "%s"; exit 0 ;;
          exec) case "$*" in *"for id in"*) echo "bad 1000 RUNNING" ;; *) echo "not a number" ;; esac
            exit 0 ;;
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
            key -> Optional.empty(),
            base);
    ExecResult r =
        odd.answer(
            new Exec(
                UUID.randomUUID(), ExecOp.LOG_PAGE, L1, "bad", null, null, null, 0L, null, false));
    assertEquals(DockerStatus.FAILED, r.status());
  }

  @Test
  void whatACommandWritesIsItsUsersAloneAndOnlyTheStateFilesAreReadable() throws Exception {
    preparer();
    start("m1", Map.of(), "sh", "-c", "echo t > own-file; mkdir own-dir");
    awaitEnd("m1");
    assertEquals("rw-------", perms(work.resolve("own-file")), "the command's umask is 077");
    assertEquals("rwx------", perms(work.resolve("own-dir")));
    for (String f : List.of("oom0", "pid", "exit")) {
      assertEquals("rw-r--r--", perms(ed("m1").resolve(f)), f);
    }
  }

  @Test
  void onlyTheCommandsQitsSystemNamesAreReportedAndAStateFileAddsNoLine() throws Exception {
    // a directory another user made beside the commands, and one whose state file tries to add
    // a line for another command
    Path forged = Files.createDirectories(ed("forged"));
    Files.writeString(forged.resolve("exit"), "0 0\n");
    start("n1", Map.of(), "true");
    awaitEnd("n1");
    Files.writeString(ed("n1").resolve("oom0"), "0\nforged 1000 EXITED 0 0 0\n");
    assertEquals(List.of("n1"), states("n1").execs().stream().map(ExecReport::execId).toList());
    assertEquals(
        new ExecReport("n1", ExecState.EXITED, 0, false, null), states("n1", "nope").execs().get(0));
    assertEquals(1, states("n1", "nope").execs().size(), "an id without a directory is not there");
    ExecResult bad = states("n1", "../x");
    assertEquals(DockerStatus.REFUSED, bad.status(), "an id it cannot be is refused");
  }

  @Test
  void aCommandWhoseDirectoryIsNotItsUsersReadsAsFailed() throws Exception {
    preparer();
    uids.put("rel-b", 200002);
    ExecResult started =
        ask(ExecOp.START, "o1", List.of("sleep", "30"), Map.of(), work.toString(), null, "rel-b",
            null);
    assertEquals(DockerStatus.OK, started.status());
    // here every directory is this user's, not 200002's: what a forger would make
    ExecReport report = state("o1");
    assertEquals(ExecState.FAILED, report.state());
    assertEquals("its directory is not its own user's", report.detail());
    ask(ExecOp.CANCEL, "o1", null, null, null, null);
  }

  @Test
  void theStatesAreReadLineByLineAndAnOomKillIsAnExitWith137AndARisenCount() {
    List<ExecReport> reports =
        LeaseExecs.parseStates(
            "b 1 EXITED 137 2 3\n"
                + "a 1 EXITED 137 2 2\n"
                + "c 1 EXITED x y z\n"
                + "d 1 CANCELLED\n"
                + "e 1 FAILED\n"
                + "f 1 RUNNING\n"
                + "g 1 LOST\n"
                + "../h 1 RUNNING\n"
                + "j x RUNNING\n"
                + "lonely 1\n"
                + "\n"
                + "i 1 EXITED\n");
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

    preparer();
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
            key -> Optional.empty(),
            base);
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
