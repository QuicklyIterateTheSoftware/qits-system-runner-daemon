package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

/**
 * The preparer's isolation (the security review of qits-3601), against a real docker: the release
 * work volume made by {@link ReleaseWork#MKDIR}, a preparer as the runner starts one (every
 * capability dropped, no new privileges, {@code --init}, a non-root user), and commands started in
 * it through {@link LeaseExecs}. A request's repository plants links to another request's
 * directory; the preparer's command for it cannot follow them, cannot read the other command's
 * environment, and leaves nothing behind for the next command. Runs where docker and {@code
 * alpine:3} are on the machine.
 */
@EnabledOnOs(OS.LINUX)
@EnabledIf("dockerWithAlpine")
class ReleaseIsolationDockerTest {

  private static final RunnerIdentity IDENTITY = SystemRunnerIdentity.IDENTITY;
  private static final String IMAGE = "alpine:3";
  private static final String TOKEN_B = "token-of-b-0123456789";
  private static final String FILE_B = "file-of-b-9876543210";

  private final String suffix = UUID.randomUUID().toString().substring(0, 8);
  private final String target = "iso" + suffix;
  private final String volume = "qits-test-release-work-" + suffix;
  private final String lease = UUID.randomUUID().toString();
  private final Map<String, Integer> uids = new HashMap<>();
  private String container;
  private LeaseExecs execs;

  static boolean dockerWithAlpine() {
    try {
      return run(List.of("docker", "image", "inspect", IMAGE)).exitCode() == 0;
    } catch (RuntimeException e) {
      return false;
    }
  }

  @BeforeEach
  void setUp() {
    TargetNames names = new TargetNames(IDENTITY, target);
    container = names.container(lease);
    RunnerDocker docker = new RunnerDocker(IDENTITY, "docker", Duration.ofSeconds(60));
    LeaseEntry preparer =
        new LeaseEntry(
            lease,
            SlotType.RELEASE,
            DesiredState.RUNNING,
            new LeaseSpec(IMAGE, Map.of(), "1001", new Limits("256m", null, null, null, null)),
            "h",
            null,
            null,
            0,
            null,
            SystemRunnerProtocol.ROLE_PREPARER);
    execs =
        new LeaseExecs(
            docker,
            names,
            new LeaseContainers(IDENTITY, target, docker),
            id -> id.equals(lease) ? Optional.of(preparer) : Optional.empty(),
            key -> Optional.ofNullable(uids.get(key)),
            LeaseExecs.BASE);
  }

  @AfterEach
  void tearDown() {
    run(List.of("docker", "rm", "-f", container));
    run(List.of("docker", "volume", "rm", "-f", volume));
  }

  @Test
  void aRequestsCommandReachesNeitherAnotherRequestsFilesNorItsEnvironment() throws Exception {
    int a = mkdir("rel-a");
    int b = mkdir("rel-b");
    assertTrue(a >= ReleaseWork.REQUEST_UID_BASE, "a request user: " + a);
    assertEquals(a + 1, b, "the next id");
    assertEquals(a, mkdir("rel-a"), "a directory keeps its user");
    assertEquals(
        "711 0\n700 " + a + "\n700 " + b + "\n",
        helper("stat -c '%a %u' /work /work/rel-a /work/rel-b"),
        "nobody lists /work; each directory its own user's alone");
    uids.put("rel-a", a);
    uids.put("rel-b", b);

    // request B's data, and request A's repository planting links out of its directory
    asUser(b, "echo " + FILE_B + " > /work/rel-b/f");
    asUser(a, "ln -s /work/rel-b /work/rel-a/other && ln -s /work /work/rel-a/all");
    assertTrue(
        run(List.of(
                "docker", "run", "-d", "--name", container, "--label",
                IDENTITY.workLabel() + "=" + lease, "--init", "--cap-drop", "ALL",
                "--security-opt", "no-new-privileges", "-u", "1001:1001", "-v", volume + ":/work",
                IMAGE, "tail", "-f", "/dev/null"))
            .exitCode() == 0,
        "the preparer is up");

    ExecResult b1 =
        start("b1", "rel-b", Map.of("QITS_TOKEN", TOKEN_B), "echo $QITS_TOKEN; cat f; sleep 120");
    assertEquals(DockerStatus.OK, b1.status(), b1::toString);
    awaitTrue(() -> log("b1", true).contains("***"));
    String bLog = log("b1", true);
    assertFalse(bLog.contains(TOKEN_B), "redacted: " + bLog);
    assertTrue(bLog.contains(FILE_B), "B reads its own: " + bLog);

    ExecResult a1 =
        start(
            "a1",
            "rel-a",
            Map.of(),
            "pwd; cat other/f; ls all/; cat /work/rel-b/f;"
                + " for p in /proc/[0-9]*; do tr '\\0' '\\n' < $p/environ 2>/dev/null; done"
                + " | grep -c QITS_TOKEN; cat " + LeaseExecs.BASE + "b1/log; echo done");
    assertEquals(DockerStatus.OK, a1.status(), a1::toString);
    assertEquals(ExecState.EXITED, awaitEnd("a1").state());
    String aLog = log("a1", false);
    assertTrue(aLog.startsWith("/work/rel-a\n"), aLog);
    assertFalse(aLog.contains(FILE_B), "the planted link leads nowhere: " + aLog);
    assertFalse(aLog.contains(TOKEN_B), "B's environment is not A's to read: " + aLog);
    assertTrue(aLog.contains("Permission denied"), aLog);
    assertTrue(aLog.contains("\n0\n"), "no environment with QITS_TOKEN in reach: " + aLog);
    assertTrue(aLog.endsWith("done\n"), aLog);

    ExecResult b2 = start("b2", "rel-b", Map.of(), "true");
    assertEquals(DockerStatus.REFUSED, b2.status(), "one command at a time for a request");

    // a command of A leaves a process behind; the next command of A starts without it
    start("a2", "rel-a", Map.of(), "sleep 300 >/dev/null 2>&1 & echo left");
    assertEquals(ExecState.EXITED, awaitEnd("a2").state());
    assertTrue(processes().contains(a + " sleep 300"), processes());
    assertEquals(DockerStatus.OK, start("a3", "rel-a", Map.of(), "true").status());
    awaitTrue(() -> !processes().contains(a + " sleep 300"));
    assertTrue(processes().contains(b + " sleep 120"), "B's command is not A's to end");
    assertEquals(ExecState.RUNNING, state("b1").state());
    assertEquals(DockerStatus.OK, ask(ExecOp.CANCEL, "b1", null).status());
    assertEquals(ExecState.CANCELLED, state("b1").state());
  }

  private ExecResult start(String id, String workKey, Map<String, String> env, String script) {
    return execs.answer(
        new Exec(
            UUID.randomUUID(), ExecOp.START, lease, id, List.of("sh", "-c", script), env, null,
            null, workKey, null));
  }

  private ExecResult ask(ExecOp op, String id, Boolean secretEnv) {
    return execs.answer(
        new Exec(UUID.randomUUID(), op, lease, id, null, null, null, 0L, null, secretEnv));
  }

  private String log(String id, boolean secretEnv) {
    ExecResult page = ask(ExecOp.LOG_PAGE, id, secretEnv);
    assertEquals(DockerStatus.OK, page.status(), page::toString);
    return page.text();
  }

  private ExecReport state(String id) {
    return execs
        .answer(
            new Exec(
                UUID.randomUUID(), ExecOp.STATES, lease, null, null, null, null, null, null, null,
                List.of(id)))
        .execs()
        .stream()
        .filter(r -> r.execId().equals(id))
        .findFirst()
        .orElseThrow();
  }

  private ExecReport awaitEnd(String id) throws InterruptedException {
    awaitTrue(() -> state(id).state() != ExecState.RUNNING);
    return state(id);
  }

  /** Every process in the preparer as {@code <uid> <command line>}. */
  private String processes() {
    return run(List.of(
            "docker", "exec", container, "sh", "-c",
            "for p in /proc/[0-9]*; do u=$(sed -n 's/^Uid:[[:space:]]*\\([0-9]*\\).*/\\1/p'"
                + " $p/status 2>/dev/null); c=$(tr '\\0' ' ' < $p/cmdline 2>/dev/null);"
                + " echo \"$u $c\"; done"))
        .stdout();
  }

  private int mkdir(String key) {
    Result made =
        run(List.of(
            "docker", "run", "--rm", "-v", volume + ":/work", "--entrypoint", "/bin/sh", IMAGE,
            "-c", ReleaseWork.MKDIR, "sh", key));
    assertEquals(0, made.exitCode(), made.stderr());
    return ReleaseWork.uid(made.stdout());
  }

  private String helper(String script) {
    return run(List.of(
            "docker", "run", "--rm", "-v", volume + ":/work", IMAGE, "sh", "-c", script))
        .stdout();
  }

  private void asUser(int uid, String script) {
    Result ran =
        run(List.of(
            "docker", "run", "--rm", "--cap-drop", "ALL", "-u", uid + ":" + uid, "-v",
            volume + ":/work", IMAGE, "sh", "-c", script));
    assertEquals(0, ran.exitCode(), ran.stderr());
  }

  private record Result(int exitCode, String stdout, String stderr) {}

  private static Result run(List<String> argv) {
    try {
      Process p = new ProcessBuilder(new ArrayList<>(argv)).start();
      p.getOutputStream().close();
      byte[] out = p.getInputStream().readAllBytes();
      byte[] err = p.getErrorStream().readAllBytes();
      if (!p.waitFor(120, TimeUnit.SECONDS)) {
        p.destroyForcibly();
        return new Result(-1, "", "timed out");
      }
      return new Result(p.exitValue(), new String(out), new String(err));
    } catch (java.io.IOException e) {
      return new Result(-1, "", e.toString());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return new Result(-1, "", e.toString());
    }
  }

  private static void awaitTrue(BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
      Thread.sleep(200);
    }
    assertTrue(condition.getAsBoolean(), "not within 30 s");
  }
}
