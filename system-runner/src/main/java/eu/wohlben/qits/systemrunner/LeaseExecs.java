package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.containers.driver.docker.ExecArgv;
import eu.wohlben.qits.runner.toolkit.DockerCommand;
import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import eu.wohlben.qits.systemrunner.protocol.DesiredState;
import eu.wohlben.qits.systemrunner.protocol.DockerStatus;
import eu.wohlben.qits.systemrunner.protocol.Exec;
import eu.wohlben.qits.systemrunner.protocol.ExecReport;
import eu.wohlben.qits.systemrunner.protocol.ExecResult;
import eu.wohlben.qits.systemrunner.protocol.ExecState;
import eu.wohlben.qits.systemrunner.protocol.LeaseEntry;
import eu.wohlben.qits.systemrunner.protocol.SecretKeys;
import eu.wohlben.qits.systemrunner.protocol.SlotType;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerProtocol;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;

/**
 * Commands in a running RELEASE lease (qits-3601): the {@code exec} frame. qits-release runs the
 * steps of one request one after another in one long-lived container, so each step is a command
 * started in it, read and maybe cancelled here.
 *
 * <p><b>How a command runs.</b> A {@code START} is one {@code docker exec} of {@link #START}:
 * it exports the command's environment, makes {@code <base>/<execId>/} (mode 0700), and starts the
 * command in the background in its own process group, through a second shell whose command line
 * holds no environment value. That shell writes the command's stdout and stderr to {@code log},
 * then its exit code and the lease's OOM kill count to {@code exit}. The {@code docker exec} ends at
 * once; the command lives on under the container's init. Nothing of the environment is written
 * anywhere: the values live in the command's own process environment, and in this class's memory
 * only to redact them from its log.
 *
 * <p><b>States</b> come from the files: {@code exit} is EXITED; else a {@code cancelled} marker is
 * CANCELLED; else a live pid is RUNNING; else FAILED (its shell died without an exit record). A
 * container that was recreated has an empty {@code /tmp}, so its old commands are simply not
 * reported, and qits-system reads that as FAILED.
 *
 * <p><b>Only into a lease of the estate</b> that is RELEASE and RUNNING, by the name the runner
 * derives from the lease id: a frame names a lease, never a container.
 *
 * <p>Plain and synchronous: the domain runs {@link #answer} off the socket's thread. Nothing here
 * throws — an exception is a {@code FAILED} answer naming it.
 */
final class LeaseExecs {

  private static final Logger LOG = Logger.getLogger(LeaseExecs.class);

  /** Where each command's files live in the container: {@code <this>/<execId>/}. */
  static final String BASE = "/tmp/qits-exec";

  /** A log page's cap, in bytes. */
  static final int PAGE_BYTES = 256 * 1024;

  /** How long a cancel waits after TERM before it sends KILL. */
  static final int CANCEL_GRACE_SECONDS = 10;

  /** An exec id: a word that can be a directory name. */
  static final Pattern EXEC_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");

  /** An environment key a shell can export. */
  static final Pattern ENV_KEY = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,127}");

  /**
   * The inner shell: {@code sh -c INNER qits-exec-run <dir> <workdir> <command…>}. Its command line
   * carries no environment value. It runs the command in {@code workdir}, stdout and stderr to the
   * log, then writes {@code <exit code> <oom kills>} to {@code exit} through a rename, so a reader
   * never sees half a record.
   */
  static final String INNER =
      """
      d=$1; wd=$2; shift 2
      oom() {
        v=0
        if [ -r /sys/fs/cgroup/memory.events ]; then
          while read -r k c; do [ "$k" = oom_kill ] && v=$c; done < /sys/fs/cgroup/memory.events
        fi
        echo "$v"
      }
      if cd "$wd" 2>>"$d/log"; then
        "$@" </dev/null >>"$d/log" 2>&1
        rc=$?
      else
        echo "qits: cannot enter $wd" >>"$d/log"
        rc=126
      fi
      printf '%s %s\\n' "$rc" "$(oom)" > "$d/exit.tmp" && mv "$d/exit.tmp" "$d/exit"
      """;

  /**
   * {@code sh -c START qits-exec <inner> <base> <execId> <workdir> <n> <K=V>… <command…>}: export
   * the n variables, make the command's directory, note the OOM kill count, and start {@link
   * #INNER} in the background as its own process group: {@code setsid} where the image has it,
   * else the shell's job control ({@code set -m}), which busybox refuses without a terminal. Exit
   * 71 when the id is taken.
   */
  static final String START =
      """
      inner=$1; base=$2; id=$3; wd=$4; n=$5; shift 5
      while [ "$n" -gt 0 ]; do export "$1"; shift; n=$((n-1)); done
      umask 077
      mkdir -p "$base" || exit 70
      d=$base/$id
      mkdir "$d" || exit 71
      v=0
      if [ -r /sys/fs/cgroup/memory.events ]; then
        while read -r k c; do [ "$k" = oom_kill ] && v=$c; done < /sys/fs/cgroup/memory.events
      fi
      echo "$v" > "$d/oom0"
      : > "$d/log"
      if command -v setsid >/dev/null 2>&1; then
        setsid sh -c "$inner" qits-exec-run "$d" "$wd" "$@" </dev/null >/dev/null 2>&1 &
      else
        set -m 2>/dev/null
        sh -c "$inner" qits-exec-run "$d" "$wd" "$@" </dev/null >/dev/null 2>&1 &
      fi
      echo $! > "$d/pid"
      """;

  /**
   * {@code sh -c STATES qits-exec <base>}: one line per command, {@code <id> EXITED <rc> <oom
   * before> <oom after>}, {@code <id> CANCELLED}, {@code <id> RUNNING} or {@code <id> FAILED}.
   */
  static final String STATES =
      """
      cd "$1" 2>/dev/null || exit 0
      for d in *; do
        [ -d "$d" ] || continue
        if [ -f "$d/exit" ]; then
          read -r rc o1 < "$d/exit"
          o0=$(cat "$d/oom0" 2>/dev/null)
          echo "$d EXITED $rc ${o0:-0} ${o1:-0}"
        elif [ -f "$d/cancelled" ]; then
          echo "$d CANCELLED"
        elif [ ! -f "$d/pid" ]; then
          echo "$d RUNNING"
        elif kill -0 "$(cat "$d/pid")" 2>/dev/null; then
          echo "$d RUNNING"
        else
          echo "$d FAILED"
        fi
      done
      """;

  /**
   * {@code sh -c PAGE qits-exec <base> <execId> <offset> <bytes>}: the log's size on the first line,
   * then at most {@code bytes} of it from {@code offset}. Exit 3 when there is no such command.
   */
  static final String PAGE =
      """
      f=$1/$2/log
      [ -f "$f" ] || exit 3
      wc -c < "$f"
      tail -c +$(($3 + 1)) "$f" | head -c "$4"
      """;

  /**
   * {@code sh -c CANCEL qits-exec <base> <execId> <grace>}: mark it cancelled, TERM its process
   * group, wait up to {@code grace} seconds, then KILL. Nothing when it already ended. Exit 3 when
   * there is no such command.
   */
  static final String CANCEL =
      """
      d=$1/$2
      [ -d "$d" ] || exit 3
      [ -f "$d/exit" ] && exit 0
      [ -f "$d/pid" ] || exit 0
      pid=$(cat "$d/pid")
      : > "$d/cancelled"
      kill -s TERM -- "-$pid" 2>/dev/null
      i=0
      while kill -0 -- "-$pid" 2>/dev/null && [ "$i" -lt "$3" ]; do sleep 1; i=$((i+1)); done
      kill -s KILL -- "-$pid" 2>/dev/null
      kill -s KILL "$pid" 2>/dev/null
      exit 0
      """;

  private final DockerCommand docker;
  private final TargetNames names;
  private final LeaseContainers containers;
  private final Function<String, Optional<LeaseEntry>> estate;
  private final String base;

  /** Each running command's secrets, by lease and exec id: the values of its secret variables. */
  private final Map<String, List<String>> secrets = new ConcurrentHashMap<>();

  /**
   * @param estate the latest estate's entry for a lease id
   * @param base where the commands' files live in the container; {@link #BASE} but in a suite
   */
  LeaseExecs(
      DockerCommand docker,
      TargetNames names,
      LeaseContainers containers,
      Function<String, Optional<LeaseEntry>> estate,
      String base) {
    this.docker = docker;
    this.names = names;
    this.containers = containers;
    this.estate = estate;
    this.base = base;
  }

  /** The one answer to {@code request}; never throws. */
  ExecResult answer(Exec request) {
    try {
      Optional<ExecResult> refused = refusal(request);
      if (refused.isPresent()) {
        return refused.get();
      }
      LeaseEntry entry = estate.apply(request.leaseId()).orElseThrow();
      String container = names.container(request.leaseId());
      Optional<LeaseContainers.Seen> seen = containers.inspect(container);
      if (seen.isEmpty() || !seen.get().running()) {
        return ExecResult.of(
            request.requestId(),
            DockerStatus.NOT_FOUND,
            "lease " + request.leaseId() + " has no running container on this target");
      }
      return switch (request.op()) {
        case START -> start(request, entry, container);
        case STATES -> states(request, container);
        case LOG_PAGE -> page(request, entry, container);
        case CANCEL -> cancel(request, container);
      };
    } catch (RuntimeException e) {
      LOG.warnf(
          "system-runner's exec %s in lease %s failed: %s", request.op(), request.leaseId(), e);
      return ExecResult.of(
          request.requestId(), DockerStatus.FAILED, "exec " + request.op() + " failed: " + e);
    }
  }

  /** Why the frame is not answered: an id, a lease or a key it may not name. */
  private Optional<ExecResult> refusal(Exec request) {
    if (request.execId() != null && !EXEC_ID.matcher(request.execId()).matches()) {
      return refused(request, "not an exec id: " + request.execId());
    }
    Optional<LeaseEntry> entry = estate.apply(request.leaseId());
    if (entry.isEmpty()
        || entry.get().desired() != DesiredState.RUNNING
        || entry.get().slotType() != SlotType.RELEASE) {
      return Optional.of(
          ExecResult.of(
              request.requestId(),
              DockerStatus.NOT_FOUND,
              "no running RELEASE lease " + request.leaseId() + " on this target"));
    }
    for (String key : request.env().keySet()) {
      if (!ENV_KEY.matcher(key).matches()) {
        return refused(request, "not an environment key: " + key);
      }
    }
    if (request.workdir() != null && !request.workdir().startsWith("/")) {
      return refused(request, "the workdir is not absolute: " + request.workdir());
    }
    if (request.argv() != null
        && request.argv().stream().anyMatch(a -> a == null || a.indexOf('\0') >= 0)) {
      return refused(request, "the command holds a null or a NUL");
    }
    return Optional.empty();
  }

  private ExecResult start(Exec request, LeaseEntry entry, String container) {
    String workdir =
        request.workdir() != null
            ? request.workdir()
            : entry.preparer() ? SystemRunnerProtocol.PREPARER_WORK_DIR : SlotPolicy.WORKSPACE_TARGET;
    List<String> command = new ArrayList<>(List.of("sh", "-c", START, "qits-exec", INNER, base));
    command.add(request.execId());
    command.add(workdir);
    command.add(Integer.toString(request.env().size()));
    request.env().forEach((key, value) -> command.add(key + "=" + value));
    command.addAll(request.argv());
    RunnerDocker.Result ran =
        docker.run(ExecArgv.exec(docker.binary(), container, command), docker.deadline());
    if (ran.exitCode() == 71) {
      return refused(request, "exec " + request.execId() + " exists already").orElseThrow();
    }
    if (!ran.ok()) {
      return failed(request, "the command did not start: " + ran.detail());
    }
    List<String> own = secretsOf(request.env());
    if (!own.isEmpty()) {
      secrets.put(key(request), own);
    }
    LOG.infof(
        "system-runner started exec %s in lease %s", request.execId(), request.leaseId());
    return new ExecResult(
        request.requestId(),
        DockerStatus.OK,
        null,
        "",
        null,
        false,
        List.of(new ExecReport(request.execId(), ExecState.RUNNING, null, null, null)));
  }

  private ExecResult states(Exec request, String container) {
    RunnerDocker.Result ran =
        docker.run(
            ExecArgv.exec(docker.binary(), container, List.of("sh", "-c", STATES, "qits-exec", base)),
            docker.deadline());
    if (!ran.ok()) {
      return failed(request, "the states were not read: " + ran.detail());
    }
    return new ExecResult(
        request.requestId(), DockerStatus.OK, null, "", null, false, parseStates(ran.stdout()));
  }

  /** {@link #STATES}' lines; a line it cannot read is skipped. */
  static List<ExecReport> parseStates(String output) {
    List<ExecReport> reports = new ArrayList<>();
    for (String line : (output == null ? "" : output).split("\n")) {
      String[] f = line.strip().split("\\s+");
      if (f.length < 2 || !EXEC_ID.matcher(f[0]).matches()) {
        continue;
      }
      switch (f[1]) {
        case "RUNNING" -> reports.add(new ExecReport(f[0], ExecState.RUNNING, null, null, null));
        case "CANCELLED" ->
            reports.add(new ExecReport(f[0], ExecState.CANCELLED, null, null, "cancelled"));
        case "FAILED" ->
            reports.add(
                new ExecReport(
                    f[0], ExecState.FAILED, null, null, "its shell ended without an exit code"));
        case "EXITED" -> {
          Integer rc = f.length > 2 ? number(f[2]) : null;
          Long before = f.length > 3 ? longNumber(f[3]) : null;
          Long after = f.length > 4 ? longNumber(f[4]) : null;
          boolean oom =
              rc != null && rc == 137 && before != null && after != null && after > before;
          reports.add(
              new ExecReport(
                  f[0],
                  ExecState.EXITED,
                  rc,
                  oom,
                  oom ? "the kernel's OOM killer ended it: the lease's memory was too small" : null));
        }
        default -> {
          // not a line of STATES
        }
      }
    }
    reports.sort(Comparator.comparing(ExecReport::execId));
    return reports;
  }

  private ExecResult page(Exec request, LeaseEntry entry, String container) {
    long offset = request.offset() == null ? 0 : request.offset();
    RunnerDocker.Result ran =
        docker.run(
            ExecArgv.exec(
                docker.binary(),
                container,
                List.of(
                    "sh",
                    "-c",
                    PAGE,
                    "qits-exec",
                    base,
                    request.execId(),
                    Long.toString(offset),
                    Integer.toString(PAGE_BYTES))),
            docker.deadline());
    if (ran.exitCode() == 3) {
      return noSuchExec(request);
    }
    if (!ran.ok()) {
      return failed(request, "the log was not read: " + ran.detail());
    }
    String out = ran.stdout();
    int newline = out.indexOf('\n');
    long size;
    try {
      size = Long.parseLong(out.substring(0, Math.max(newline, 0)).strip());
    } catch (NumberFormatException unreadable) {
      return failed(request, "the log's size was not readable");
    }
    String text = out.substring(newline + 1);
    long read = text.getBytes(StandardCharsets.UTF_8).length;
    boolean more = offset + read < size;
    String kept = more ? DockerOperations.wholeLines(text) : text;
    if (!kept.endsWith("\n")) {
      // a page cut inside a character: the broken tail comes again with the next page
      int end = kept.length();
      while (end > 0 && kept.charAt(end - 1) == '�') {
        end--;
      }
      kept = kept.substring(0, end);
    }
    long next = offset + kept.getBytes(StandardCharsets.UTF_8).length;
    List<String> hide = new ArrayList<>(secretsOf(entry.spec().env()));
    hide.addAll(secrets.getOrDefault(key(request), List.of()));
    hide.sort(Comparator.comparingInt(String::length).reversed());
    return new ExecResult(
        request.requestId(),
        DockerStatus.OK,
        null,
        DockerOperations.redact(kept, hide),
        next,
        next < size,
        List.of());
  }

  private ExecResult cancel(Exec request, String container) {
    RunnerDocker.Result ran =
        docker.run(
            ExecArgv.exec(
                docker.binary(),
                container,
                List.of(
                    "sh",
                    "-c",
                    CANCEL,
                    "qits-exec",
                    base,
                    request.execId(),
                    Integer.toString(CANCEL_GRACE_SECONDS))),
            docker.deadline().plusSeconds(CANCEL_GRACE_SECONDS));
    if (ran.exitCode() == 3) {
      return noSuchExec(request);
    }
    if (!ran.ok()) {
      return failed(request, "the command was not cancelled: " + ran.detail());
    }
    LOG.infof("system-runner cancelled exec %s in lease %s", request.execId(), request.leaseId());
    ExecResult states = states(request, container);
    List<ExecReport> own =
        states.execs().stream().filter(r -> r.execId().equals(request.execId())).toList();
    return new ExecResult(request.requestId(), states.status(), states.detail(), "", null, false, own);
  }

  /** The values of {@code env}'s secret variables that are long enough to redact. */
  static List<String> secretsOf(Map<String, String> env) {
    List<String> values = new ArrayList<>();
    env.forEach(
        (key, value) -> {
          if (value != null
              && value.length() >= DockerOperations.MIN_SECRET
              && SecretKeys.isSecret(key)) {
            values.add(value);
          }
        });
    return values;
  }

  /**
   * Keep the secrets of the leases in {@code running} alone: a command's log is redacted as long as
   * its lease runs, and its secrets are forgotten when the lease ends.
   */
  void retain(Set<String> running) {
    secrets.keySet().removeIf(k -> !running.contains(k.substring(0, k.indexOf('/'))));
  }

  /** How many commands' secrets are held, for a suite. */
  int held() {
    return secrets.size();
  }

  private static String key(Exec request) {
    return request.leaseId() + "/" + request.execId();
  }

  private ExecResult noSuchExec(Exec request) {
    return ExecResult.of(
        request.requestId(),
        DockerStatus.NOT_FOUND,
        "no exec " + request.execId() + " in lease " + request.leaseId());
  }

  private static Optional<ExecResult> refused(Exec request, String why) {
    return Optional.of(ExecResult.of(request.requestId(), DockerStatus.REFUSED, why));
  }

  private static ExecResult failed(Exec request, String why) {
    return ExecResult.of(request.requestId(), DockerStatus.FAILED, LeaseLauncher.brief(why));
  }

  private static Integer number(String s) {
    try {
      return Integer.parseInt(s);
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static Long longNumber(String s) {
    try {
      return Long.parseLong(s);
    } catch (NumberFormatException e) {
      return null;
    }
  }
}
