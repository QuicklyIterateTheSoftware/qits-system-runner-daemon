package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.containers.driver.docker.ContainerProcess;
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
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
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
 * steps of one request one after another in one long-lived container, and the work every request
 * shares in the target's preparer; each is a command started, read and maybe cancelled here.
 *
 * <p><b>How a command runs.</b> A {@code START} is one {@code docker exec -i} of {@link #START}.
 * The command's environment reaches it on stdin, one {@code KEY=<base64 value>} line each: never on
 * a command line (the host's process list) and never in a file. The script exports it, makes
 * {@code <prefix><execId>/} and starts the command in the background in its own process group.
 * That shell writes the command's stdout and stderr to {@code log} (mode 0600), then its exit code
 * and the lease's OOM kill count to {@code exit}. The {@code docker exec} ends at once; the command
 * lives on under the container's init. The values live in the command's own process environment,
 * and in this class's memory only to redact them from its log.
 *
 * <p><b>Who a command runs as</b> (the security review of qits-3601). Every lease drops every
 * capability, so a user id is a hard wall: a process can read another's environment, log or files
 * only under the same id.
 *
 * <ul>
 *   <li>In a request's own lease, as the container's user. Repository code runs there, so it takes
 *       no secret: a START with a variable {@link SecretKeys} names secret is refused.
 *   <li>In the preparer, a command for a request ({@code workKey}) runs as that request's own user
 *       ({@link ReleaseWork}), in {@code /work/<work key>}; one for no request as {@link
 *       ReleaseWork#TASK_UID}, in {@code /tmp}. So a command for request A can reach neither the
 *       files nor the environment of a command for request B, even through a link A's repository
 *       planted. One command at a time for each user, and before each the runner kills every
 *       process left under that user ({@link #SWEEP}): nothing an earlier command left behind, a
 *       git hook for one, outlives it to read the next command's environment.
 * </ul>
 *
 * <p><b>Files</b>: the command itself runs under umask 077, so what it writes is its user's alone;
 * only the state files ({@code oom0}, {@code pid}, {@code exit}) are made 0644 on purpose.
 *
 * <p><b>States</b> are read for the commands qits-system names, never by listing {@code /tmp}, and
 * a directory not owned by the user this runner started the command as reads FAILED. They come
 * from the files: {@code exit} is EXITED; else a {@code cancelled} marker is
 * CANCELLED; else a live pid is RUNNING; else FAILED (its shell died without an exit record). A
 * container that was recreated has an empty {@code /tmp}, so its old commands are simply not
 * reported, and qits-system reads that as FAILED.
 *
 * <p><b>A log page is redacted, and fails closed.</b> Every value of a secret variable is replaced
 * with {@code ***}, across page boundaries too: a page is read with the longest secret's length
 * before and after it, and a page never ends inside a secret. A command started with a secret
 * whose values this runner no longer holds (it restarted) has its log withheld.
 *
 * <p><b>Only into a lease of the estate</b> that is RELEASE and RUNNING, by the name the runner
 * derives from the lease id: a frame names a lease, never a container.
 *
 * <p>Plain and synchronous: the domain runs {@link #answer} off the socket's thread. Nothing here
 * throws — an exception is a {@code FAILED} answer naming it.
 */
final class LeaseExecs {

  private static final Logger LOG = Logger.getLogger(LeaseExecs.class);

  /** Where each command's files live in the container: {@code <this><execId>/}, in {@code /tmp}. */
  static final String BASE = "/tmp/qits-exec.";

  /** A log page's cap, in bytes. */
  static final int PAGE_BYTES = 256 * 1024;

  /** How long a cancel waits after TERM before it sends KILL. */
  static final int CANCEL_GRACE_SECONDS = 10;

  /** An exec id: a word that can be a directory name. */
  static final Pattern EXEC_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");

  /** An environment key a shell can export. */
  static final Pattern ENV_KEY = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,127}");

  /** What a redacted secret reads as. */
  static final String REDACTED = DockerOperations.REDACTED;

  /**
   * The inner shell: {@code sh -c INNER qits-exec-run <dir> <workdir> <command…>}. Its command line
   * carries no environment value. It runs the command in {@code workdir}, stdout and stderr to the
   * log, then writes {@code <exit code> <oom kills>} to {@code exit} through a rename, so a reader
   * never sees half a record.
   */
  static final String INNER =
      """
      d=$1; wd=$2; shift 2
      umask 077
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
      printf '%s %s\\n' "$rc" "$(oom)" > "$d/exit.tmp" && chmod 0644 "$d/exit.tmp" \\
        && mv "$d/exit.tmp" "$d/exit"
      """;

  /**
   * {@code sh -c START qits-exec <inner> <dir> <workdir> <command…>}, the environment on stdin as
   * {@code KEY=<base64 value>} lines: export it, make the command's directory (0711; its log 0600,
   * the state files 0644, so the container's user reads the states of every command and only its
   * own user the log), note the OOM kill count, and start {@link #INNER} in the background as its
   * own process group: {@code setsid} where the image has it, else the shell's job control ({@code
   * set -m}), which busybox refuses without a terminal. Exit 71 when the id is taken, 72 when a
   * value is not base64.
   */
  static final String START =
      """
      inner=$1; d=$2; wd=$3; shift 3
      umask 077
      while IFS= read -r line; do
        k=${line%%=*}
        v=$(printf '%s' "${line#*=}" | base64 -d) || exit 72
        export "$k=$v"
      done
      mkdir "$d" || exit 71
      chmod 0711 "$d"
      v=0
      if [ -r /sys/fs/cgroup/memory.events ]; then
        while read -r k c; do [ "$k" = oom_kill ] && v=$c; done < /sys/fs/cgroup/memory.events
      fi
      echo "$v" > "$d/oom0" && chmod 0644 "$d/oom0"
      : > "$d/log"
      if command -v setsid >/dev/null 2>&1; then
        setsid sh -c "$inner" qits-exec-run "$d" "$wd" "$@" </dev/null >/dev/null 2>&1 &
      else
        set -m 2>/dev/null
        sh -c "$inner" qits-exec-run "$d" "$wd" "$@" </dev/null >/dev/null 2>&1 &
      fi
      echo $! > "$d/pid" && chmod 0644 "$d/pid"
      """;

  /**
   * {@code sh -c STATES qits-exec <prefix> <execId>…}: one line per named command that has a
   * directory, {@code <id> <uid> EXITED <rc> <oom before> <oom after>}, {@code <id> <uid>
   * CANCELLED}, {@code <id> <uid> RUNNING} or {@code <id> <uid> FAILED}; {@code uid} is the user it
   * runs as, its directory's owner. The ids come from qits-system, checked against {@link #EXEC_ID}
   * before they are passed: the script never lists {@code /tmp}, where any user can make a
   * directory. Each state file is read one line at a time and never through a link, so what a
   * command writes there can never add a line for another.
   */
  static final String STATES =
      """
      p=$1; shift
      for id in "$@"; do
        d=$p$id
        [ -d "$d" ] && [ ! -L "$d" ] || continue
        set -- $(ls -ldn "$d")
        u=$3
        if [ -f "$d/exit" ] && [ ! -L "$d/exit" ]; then
          read -r rc o1 _ < "$d/exit"
          o0=0
          [ -f "$d/oom0" ] && [ ! -L "$d/oom0" ] && read -r o0 _ < "$d/oom0"
          echo "$id $u EXITED $rc ${o0:-0} ${o1:-0}"
        elif [ -f "$d/cancelled" ]; then
          echo "$id $u CANCELLED"
        elif [ ! -f "$d/pid" ] || [ -L "$d/pid" ]; then
          echo "$id $u RUNNING"
        else
          read -r pid _ < "$d/pid"
          case "$pid" in
            ''|*[!0-9]*) echo "$id $u FAILED" ;;
            *) if [ -d "/proc/$pid" ]; then echo "$id $u RUNNING"; else echo "$id $u FAILED"; fi ;;
          esac
        fi
      done
      """;

  /**
   * {@code sh -c PAGE qits-exec <dir> <from> <bytes>}, as the command's user: the log's size on the
   * first line, then at most {@code bytes} of it from {@code from}, in base64. Exit 3 when there is
   * no such command.
   */
  static final String PAGE =
      """
      f=$1/log
      [ -f "$f" ] || exit 3
      wc -c < "$f"
      tail -c +$(($2 + 1)) "$f" | head -c "$3" | base64
      """;

  /**
   * {@code sh -c CANCEL qits-exec <dir> <grace>}, as the command's user: mark it cancelled, TERM its
   * process group, wait up to {@code grace} seconds, then KILL. Nothing when it already ended. Exit
   * 3 when there is no such command.
   */
  static final String CANCEL =
      """
      d=$1
      [ -d "$d" ] || exit 3
      [ -f "$d/exit" ] && exit 0
      [ -f "$d/pid" ] || exit 0
      pid=$(cat "$d/pid")
      : > "$d/cancelled"
      kill -s TERM -- "-$pid" 2>/dev/null
      i=0
      while kill -0 -- "-$pid" 2>/dev/null && [ "$i" -lt "$2" ]; do sleep 1; i=$((i+1)); done
      kill -s KILL -- "-$pid" 2>/dev/null
      kill -s KILL "$pid" 2>/dev/null
      exit 0
      """;

  /**
   * {@code sh -c SWEEP qits-exec-sweep}, in the preparer as a task user: kill every process of that
   * user but this shell. Without capabilities a user signals only its own processes, so this never
   * touches the preparer's own or another request's. Exit 64 below the task users: never as the
   * container's own user, whose processes keep the container.
   */
  static final String SWEEP =
      """
      [ "$(id -u)" -ge %d ] || exit 64
      kill -s KILL -1 2>/dev/null
      exit 0
      """
          .formatted(ReleaseWork.TASK_UID);

  /** How the commands of one lease are run: as whom, and with which stdin. */
  @FunctionalInterface
  interface StdinRunner {
    RunnerDocker.Result run(List<String> argv, String stdin, Duration deadline);
  }

  private final DockerCommand docker;
  private final TargetNames names;
  private final LeaseContainers containers;
  private final Function<String, Optional<LeaseEntry>> estate;
  private final Function<String, Optional<Integer>> requestUid;
  private final String base;
  private final StdinRunner stdinRunner;

  /**
   * Each command this runner started, by lease and exec id: the values of its secret variables
   * (empty when it had a secret variable too short to redact). A command missing here that was
   * started with a secret has its log withheld.
   */
  private final Map<String, List<String>> secrets = new ConcurrentHashMap<>();

  /** Each known command's user, by lease and exec id. */
  private final Map<String, String> owners = new ConcurrentHashMap<>();

  /**
   * @param estate the latest estate's entry for a lease id
   * @param requestUid a request's user, from its work key ({@link ReleaseWork#uidOf})
   * @param base the prefix of the commands' directories in the container; {@link #BASE} but in a
   *     suite
   */
  LeaseExecs(
      DockerCommand docker,
      TargetNames names,
      LeaseContainers containers,
      Function<String, Optional<LeaseEntry>> estate,
      Function<String, Optional<Integer>> requestUid,
      String base) {
    this(docker, names, containers, estate, requestUid, base, LeaseExecs::forked);
  }

  LeaseExecs(
      DockerCommand docker,
      TargetNames names,
      LeaseContainers containers,
      Function<String, Optional<LeaseEntry>> estate,
      Function<String, Optional<Integer>> requestUid,
      String base,
      StdinRunner stdinRunner) {
    this.docker = docker;
    this.names = names;
    this.containers = containers;
    this.estate = estate;
    this.requestUid = requestUid;
    this.base = base;
    this.stdinRunner = stdinRunner;
  }

  /** The docker CLI forked with {@code stdin} fed to it: the only way a value reaches a START. */
  static RunnerDocker.Result forked(List<String> argv, String stdin, Duration deadline) {
    ContainerProcess.Separated ran =
        ContainerProcess.runSeparate(argv, null, stdin, deadline, ContainerProcess.STDOUT_CAP);
    if (ran.timedOut()) {
      return new RunnerDocker.Result(
          -1, ran.stdout(), "docker exec did not answer within " + deadline.toSeconds() + "s", true,
          ran.stdoutTruncated());
    }
    return new RunnerDocker.Result(
        ran.exitCode(), ran.stdout(), ran.stderrTail(), false, ran.stdoutTruncated());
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
    for (String id : request.execIds()) {
      if (id == null || !EXEC_ID.matcher(id).matches()) {
        return refused(request, "not an exec id: " + id);
      }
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
    if (request.env().values().stream().anyMatch(v -> v == null || v.indexOf('\0') >= 0)) {
      return refused(request, "an environment value is null or holds a NUL");
    }
    return Optional.empty();
  }

  /** Who a START runs as, and where. */
  private record Runs(String user, String workdir, String who) {}

  private ExecResult start(Exec request, LeaseEntry entry, String container) {
    Runs runs;
    if (!entry.preparer()) {
      Optional<String> secret =
          request.env().keySet().stream().filter(SecretKeys::isSecret).findFirst();
      if (secret.isPresent()) {
        return refused(
                request,
                "a request's container runs repository code and takes no secret: "
                    + secret.get()
                    + " is one; run that command in the preparer")
            .orElseThrow();
      }
      runs =
          new Runs(
              null,
              request.workdir() != null ? request.workdir() : SlotPolicy.WORKSPACE_TARGET,
              null);
    } else {
      Optional<Runs> preparer = preparerRuns(request, entry);
      if (preparer.isEmpty()) {
        return refused(
                request,
                "the work volume of "
                    + request.workKey()
                    + " is not bound to the release work volume on this target")
            .orElseThrow();
      }
      runs = preparer.get();
      Optional<ExecResult> busy = sweep(request, container, runs);
      if (busy.isPresent()) {
        return busy.get();
      }
    }
    List<String> command =
        new ArrayList<>(List.of("sh", "-c", START, "qits-exec", INNER, dir(request.execId())));
    command.add(runs.workdir());
    command.addAll(request.argv());
    RunnerDocker.Result ran =
        stdinRunner.run(
            execArgv(container, runs.user(), true, command), stdinOf(request.env()), docker.deadline());
    if (ran.exitCode() == 71) {
      return refused(request, "exec " + request.execId() + " exists already").orElseThrow();
    }
    if (!ran.ok()) {
      return failed(request, "the command did not start: " + ran.detail());
    }
    if (request.env().keySet().stream().anyMatch(SecretKeys::isSecret)) {
      secrets.put(key(request), secretsOf(request.env()));
    }
    if (runs.user() != null) {
      owners.put(key(request), runs.user());
    }
    LOG.infof(
        "system-runner started exec %s in lease %s%s",
        request.execId(), request.leaseId(), runs.who() == null ? "" : " for " + runs.who());
    return new ExecResult(
        request.requestId(),
        DockerStatus.OK,
        null,
        "",
        null,
        false,
        List.of(new ExecReport(request.execId(), ExecState.RUNNING, null, null, null)));
  }

  /** A preparer command's user and workdir: its request's, or the task user's; empty: unbound. */
  private Optional<Runs> preparerRuns(Exec request, LeaseEntry entry) {
    if (request.workKey() == null) {
      int uid = ReleaseWork.TASK_UID;
      return Optional.of(
          new Runs(
              uid + ":" + uid, request.workdir() != null ? request.workdir() : "/tmp", "no request"));
    }
    if (!request.workKey().startsWith(SystemRunnerProtocol.RELEASE_WORK_KEY_PREFIX)) {
      return Optional.empty();
    }
    Optional<Integer> uid = requestUid.apply(request.workKey());
    if (uid.isEmpty() || uid.get().toString().equals(numericUser(entry.spec().user()))) {
      return Optional.empty();
    }
    return Optional.of(
        new Runs(
            uid.get() + ":" + uid.get(),
            request.workdir() != null
                ? request.workdir()
                : SystemRunnerProtocol.PREPARER_WORK_DIR + "/" + request.workKey(),
            request.workKey()));
  }

  /**
   * Before a preparer command: refused while another command of the same user runs, else every
   * process left under that user killed. Empty when the command may start.
   */
  private Optional<ExecResult> sweep(Exec request, String container, Runs runs) {
    String prefix = request.leaseId() + "/";
    List<String> same =
        owners.entrySet().stream()
            .filter(e -> e.getKey().startsWith(prefix) && e.getValue().equals(runs.user()))
            .map(e -> e.getKey().substring(prefix.length()))
            .sorted()
            .toList();
    Optional<List<Line>> lines = readStates(request.leaseId(), container, same);
    if (lines.isEmpty()) {
      return Optional.of(failed(request, "the states were not read before the start"));
    }
    String uid = runs.user().substring(0, runs.user().indexOf(':'));
    for (Line line : lines.get()) {
      if (line.uid().equals(uid) && line.report().state() == ExecState.RUNNING) {
        return refused(
            request,
            "exec "
                + line.report().execId()
                + " for "
                + runs.who()
                + " is still running; the preparer runs one command at a time for each request");
      }
    }
    RunnerDocker.Result swept =
        docker.run(
            execArgv(container, runs.user(), false, List.of("sh", "-c", SWEEP, "qits-exec-sweep")),
            docker.deadline());
    if (!swept.ok()) {
      return Optional.of(
          failed(request, "what an earlier command left was not cleared: " + swept.detail()));
    }
    return Optional.empty();
  }

  private ExecResult states(Exec request, String container) {
    return states(request, container, request.execIds());
  }

  private ExecResult states(Exec request, String container, List<String> ids) {
    List<Line> lines;
    try {
      lines = statesOf(request.leaseId(), container, ids);
    } catch (IllegalStateException unread) {
      return failed(request, unread.getMessage());
    }
    return new ExecResult(
        request.requestId(),
        DockerStatus.OK,
        null,
        "",
        null,
        false,
        lines.stream().map(Line::report).toList());
  }

  /** One line of {@link #STATES}: a command's report and its user. */
  record Line(ExecReport report, String uid) {}

  /** {@link #STATES} read as the container's user; empty when it could not be. */
  private Optional<List<Line>> readStates(String leaseId, String container, List<String> ids) {
    try {
      return Optional.of(statesOf(leaseId, container, ids));
    } catch (IllegalStateException unread) {
      LOG.warnf("system-runner could not read the exec states in %s: %s", container, unread);
      return Optional.empty();
    }
  }

  /**
   * {@link #STATES} of {@code ids}, read as the container's user; throws, naming docker's answer,
   * when not. A line for an id not asked for, a second line for one, and a command whose directory
   * is not owned by the user this runner started it as, read as FAILED: none of them is a state the
   * command itself wrote.
   */
  private List<Line> statesOf(String leaseId, String container, List<String> ids) {
    if (ids.isEmpty()) {
      return List.of();
    }
    List<String> command = new ArrayList<>(List.of("sh", "-c", STATES, "qits-exec", base));
    command.addAll(ids);
    RunnerDocker.Result ran = docker.run(execArgv(container, null, false, command), docker.deadline());
    if (!ran.ok()) {
      throw new IllegalStateException("the states were not read: " + ran.detail());
    }
    Set<String> asked = Set.copyOf(ids);
    Map<String, Line> seen = new java.util.TreeMap<>();
    for (Line line : parseLines(ran.stdout())) {
      String id = line.report().execId();
      if (!asked.contains(id) || seen.containsKey(id)) {
        continue;
      }
      String owner = owners.get(leaseId + "/" + id);
      if (owner != null && !owner.equals(line.uid() + ":" + line.uid())) {
        line =
            new Line(
                new ExecReport(
                    id, ExecState.FAILED, null, null, "its directory is not its own user's"),
                line.uid());
      }
      seen.put(id, line);
    }
    return List.copyOf(seen.values());
  }

  /** {@link #STATES}' reports alone. */
  static List<ExecReport> parseStates(String output) {
    return parseLines(output).stream().map(Line::report).toList();
  }

  /** {@link #STATES}' lines; a line it cannot read is skipped. */
  static List<Line> parseLines(String output) {
    List<Line> lines = new ArrayList<>();
    for (String text : (output == null ? "" : output).split("\n")) {
      String[] f = text.strip().split("\\s+");
      if (f.length < 3 || !EXEC_ID.matcher(f[0]).matches() || number(f[1]) == null) {
        continue;
      }
      ExecReport report =
          switch (f[2]) {
            case "RUNNING" -> new ExecReport(f[0], ExecState.RUNNING, null, null, null);
            case "CANCELLED" -> new ExecReport(f[0], ExecState.CANCELLED, null, null, "cancelled");
            case "FAILED" ->
                new ExecReport(
                    f[0], ExecState.FAILED, null, null, "its shell ended without an exit code");
            case "EXITED" -> {
              Integer rc = f.length > 3 ? number(f[3]) : null;
              Long before = f.length > 4 ? longNumber(f[4]) : null;
              Long after = f.length > 5 ? longNumber(f[5]) : null;
              boolean oom =
                  rc != null && rc == 137 && before != null && after != null && after > before;
              yield new ExecReport(
                  f[0],
                  ExecState.EXITED,
                  rc,
                  oom,
                  oom ? "the kernel's OOM killer ended it: the lease's memory was too small" : null);
            }
            default -> null;
          };
      if (report != null) {
        lines.add(new Line(report, f[1]));
      }
    }
    lines.sort(Comparator.comparing(l -> l.report().execId()));
    return lines;
  }

  /** The user a command runs as: the one it started with here, else its directory's owner. */
  private Optional<String> ownerOf(Exec request, String container) {
    String known = owners.get(key(request));
    if (known != null) {
      return Optional.of(known);
    }
    return statesOf(request.leaseId(), container, List.of(request.execId())).stream()
        .map(l -> l.uid() + ":" + l.uid())
        .findFirst();
  }

  private ExecResult page(Exec request, LeaseEntry entry, String container) {
    List<String> own = secrets.get(key(request));
    if (own == null && !Boolean.FALSE.equals(request.secretEnv())) {
      return refused(
              request,
              "the log of exec "
                  + request.execId()
                  + " is withheld: it was started with a secret this runner no longer holds"
                  + " (it restarted), so it cannot be redacted")
          .orElseThrow();
    }
    Optional<String> owner = ownerOf(request, container);
    if (owner.isEmpty()) {
      return noSuchExec(request);
    }
    List<byte[]> hide = new ArrayList<>();
    for (String secret : secretsOf(entry.spec().env())) {
      hide.add(secret.getBytes(StandardCharsets.UTF_8));
    }
    for (String secret : own == null ? List.<String>of() : own) {
      hide.add(secret.getBytes(StandardCharsets.UTF_8));
    }
    int reach = hide.stream().mapToInt(s -> s.length - 1).max().orElse(0);
    long offset = request.offset() == null ? 0 : request.offset();
    long from = Math.max(0, offset - reach);
    long count = (offset - from) + PAGE_BYTES + reach;
    RunnerDocker.Result ran =
        docker.run(
            execArgv(
                container,
                owner.get(),
                false,
                List.of(
                    "sh",
                    "-c",
                    PAGE,
                    "qits-exec",
                    dir(request.execId()),
                    Long.toString(from),
                    Long.toString(count))),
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
    byte[] window;
    try {
      size = Long.parseLong(out.substring(0, Math.max(newline, 0)).strip());
      window = Base64.getMimeDecoder().decode(out.substring(newline + 1).strip());
    } catch (IllegalArgumentException unreadable) {
      return failed(request, "the log page was not readable");
    }
    Page page = cut(window, (int) Math.min(offset - from, window.length), from, size, hide);
    return new ExecResult(
        request.requestId(), DockerStatus.OK, null, page.text(), page.next(), page.more(), List.of());
  }

  /** One page of a log: its redacted text, the offset after it, and whether more follows. */
  record Page(String text, long next, boolean more) {}

  /**
   * The page of {@code window} — the log's bytes from {@code from}, of {@code size} in all — that
   * starts {@code start} bytes in: at most {@link #PAGE_BYTES}, ending after its last whole line
   * when more follows (else after its last whole character), never inside a secret, and with every
   * secret in {@code hide} found anywhere in the window replaced by {@link #REDACTED}, one that
   * began before the page or ends after it included.
   */
  static Page cut(byte[] window, int start, long from, long size, List<byte[]> hide) {
    boolean[] masked = new boolean[window.length];
    for (byte[] secret : hide) {
      if (secret.length == 0) {
        continue;
      }
      for (int i = 0; i + secret.length <= window.length; i++) {
        if (matches(window, i, secret)) {
          for (int j = i; j < i + secret.length; j++) {
            masked[j] = true;
          }
        }
      }
    }
    int max = Math.min(window.length, start + PAGE_BYTES);
    boolean more = from + max < size;
    int end = max;
    if (more) {
      int line = -1;
      for (int i = max - 1; i >= start; i--) {
        if (window[i] == '\n') {
          line = i;
          break;
        }
      }
      if (line >= 0) {
        end = line + 1;
      } else {
        while (end > start && end < window.length && (window[end] & 0xC0) == 0x80) {
          end--;
        }
        if (end == start) {
          end = max;
        }
      }
    }
    while (end > start && end < window.length && masked[end - 1] && masked[end]) {
      end++;
    }
    StringBuilder text = new StringBuilder();
    ByteArrayOutputStream plain = new ByteArrayOutputStream();
    boolean inSecret = false;
    for (int i = start; i < end; i++) {
      if (masked[i]) {
        if (!inSecret) {
          text.append(plain.toString(StandardCharsets.UTF_8));
          plain.reset();
          text.append(REDACTED);
          inSecret = true;
        }
      } else {
        inSecret = false;
        plain.write(window[i]);
      }
    }
    text.append(plain.toString(StandardCharsets.UTF_8));
    long next = from + end;
    return new Page(text.toString(), next, next < size);
  }

  private static boolean matches(byte[] window, int at, byte[] secret) {
    for (int k = 0; k < secret.length; k++) {
      if (window[at + k] != secret[k]) {
        return false;
      }
    }
    return true;
  }

  private ExecResult cancel(Exec request, String container) {
    Optional<String> owner = ownerOf(request, container);
    if (owner.isEmpty()) {
      return noSuchExec(request);
    }
    RunnerDocker.Result ran =
        docker.run(
            execArgv(
                container,
                owner.get(),
                false,
                List.of(
                    "sh",
                    "-c",
                    CANCEL,
                    "qits-exec",
                    dir(request.execId()),
                    Integer.toString(CANCEL_GRACE_SECONDS))),
            docker.deadline().plusSeconds(CANCEL_GRACE_SECONDS));
    if (ran.exitCode() == 3) {
      return noSuchExec(request);
    }
    if (!ran.ok()) {
      return failed(request, "the command was not cancelled: " + ran.detail());
    }
    LOG.infof("system-runner cancelled exec %s in lease %s", request.execId(), request.leaseId());
    ExecResult states = states(request, container, List.of(request.execId()));
    return new ExecResult(
        request.requestId(), states.status(), states.detail(), "", null, false, states.execs());
  }

  /**
   * {@code docker exec [-i] [-u <user>] <container> <command…>}: {@code -i} only for a START,
   * whose environment comes on stdin; no {@code -t}, and no value of the environment.
   */
  private List<String> execArgv(
      String container, String user, boolean stdin, List<String> command) {
    List<String> argv = new ArrayList<>(List.of(docker.binary(), "exec"));
    if (stdin) {
      argv.add("-i");
    }
    if (user != null) {
      argv.add("-u");
      argv.add(user);
    }
    argv.add(container);
    argv.addAll(command);
    return argv;
  }

  /** The environment as START reads it: {@code KEY=<base64 of the UTF-8 value>} lines. */
  static String stdinOf(Map<String, String> env) {
    StringBuilder lines = new StringBuilder();
    env.forEach(
        (key, value) ->
            lines
                .append(key)
                .append('=')
                .append(
                    Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)))
                .append('\n'));
    return lines.toString();
  }

  /** The numeric user of a spec's {@code user[:group]}, or null when it names none. */
  static String numericUser(String user) {
    if (user == null) {
      return null;
    }
    String uid = user.strip();
    int colon = uid.indexOf(':');
    return colon < 0 ? uid : uid.substring(0, colon);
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
   * Keep what is known of the commands of the leases in {@code running} alone: a command's log is
   * redacted as long as its lease runs, and its secrets are forgotten when the lease ends.
   */
  void retain(Set<String> running) {
    secrets.keySet().removeIf(k -> !running.contains(k.substring(0, k.indexOf('/'))));
    owners.keySet().removeIf(k -> !running.contains(k.substring(0, k.indexOf('/'))));
  }

  /** How many commands' secrets are held, for a suite. */
  int held() {
    return secrets.size();
  }

  private String dir(String execId) {
    return base + execId;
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
