package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.containers.driver.docker.ContainerProcess;
import eu.wohlben.qits.containers.driver.docker.DockerArgv;
import eu.wohlben.qits.runner.toolkit.NodeRecord;
import eu.wohlben.qits.runner.toolkit.NodeRecords;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;

/**
 * The node's container events, shipped to the target's own bucket in qits-observability (qits-3206)
 * — so a lease killed for memory, a container that died with 137, or one that docker restarted
 * can be read afterwards without a shell on the node: {@code start}, {@code die}, {@code oom},
 * {@code kill} and {@code restart} of <b>every</b> container on the node, not only the leases,
 * since a builder or a neighbour dying is often the explanation of a lease's trouble.
 *
 * <p><b>One open {@code docker events} at a time, held for {@link #HOLD} and then started again</b>
 * on a daemon thread of its own: the driver's {@link ContainerProcess#stream} has a mandatory
 * deadline, and a stream that is renewed hourly also recovers from a docker daemon that restarted
 * under it. Each new stream asks {@code --since} the last event seen — or the start of the first
 * stream, while none was — and drops every event at or before that time, so the overlap a resume
 * needs never ships one twice. Between streams it backs off from {@link #FIRST_BACKOFF} doubling to
 * {@link #MAX_BACKOFF}, reset by a stream that delivered or lived {@link #HEALTHY}; a stream that
 * ends at once with nothing — an unscripted fake, a docker that is gone — costs one short fork per
 * backoff and nothing else.
 *
 * <p><b>The place is kept in the state directory</b> ({@value #CURSOR}: the last event's {@code
 * TimeNano}), so a restarted runner, every self-update included, resumes from it and ships what
 * happened while it was down. A place older than {@link #STALE} is not resumed from: docker keeps
 * only a short buffer of past events, and a runner that was down for longer starts from now.
 *
 * <p><b>No JSON</b>: the runner is a static native image without a parser, so docker prints each
 * event through {@link #FORMAT}, a Go template of {@code |}-separated fields after a marker — none
 * of the fields (a time, an action, a hex id, a container name, an image reference, two numbers)
 * can hold a {@code |}. A line without the marker is docker's own words (the driver merges stderr),
 * kept as the reason a failing stream is logged with; one with it that does not parse is counted
 * and skipped.
 *
 * <p>Nothing throws out of the thread: a failing stream is one WARN when it starts failing and one
 * INFO when it is back, never one per attempt.
 */
final class ContainerEvents {

  private static final Logger LOG = Logger.getLogger(ContainerEvents.class);

  /** The actions shipped; every other one (exec, health status, attach) never crosses the pipe. */
  static final List<String> ACTIONS = List.of("start", "die", "oom", "kill", "restart");

  /** The first field of every event line, so docker's own words are never read as an event. */
  static final String MARK = "qits-event";

  /** One line per event: the marker, time, action, id, name, image, exit code and signal. */
  static final String FORMAT =
      MARK
          + "|{{.TimeNano}}|{{.Action}}|{{.Actor.ID}}"
          + "|{{index .Actor.Attributes \"name\"}}"
          + "|{{index .Actor.Attributes \"image\"}}"
          + "|{{index .Actor.Attributes \"exitCode\"}}"
          + "|{{index .Actor.Attributes \"signal\"}}";

  /** The state directory's file holding the last event's {@code TimeNano}. */
  static final String CURSOR = "docker-events.cursor";

  /** How long one stream is held before the next is started. */
  static final Duration HOLD = Duration.ofHours(1);

  /** A kept place older than this is not resumed from. */
  static final Duration STALE = Duration.ofHours(1);

  static final Duration FIRST_BACKOFF = Duration.ofSeconds(1);
  static final Duration MAX_BACKOFF = Duration.ofSeconds(30);

  /** A stream that lived this long was a working one, whatever it delivered. */
  static final Duration HEALTHY = Duration.ofMinutes(1);

  /** The attribute every node record carries, naming its kind. */
  static final String RECORD_KIND = "qits.node.record";

  static final String KIND = "docker-event";

  private static final Pattern HEX_ID = Pattern.compile("[0-9a-f]{12,64}");
  private static final Pattern NUMBER = Pattern.compile("-?[0-9]{1,9}");
  private static final int WORDS_MAX = 300;

  /** The process seam: one stream under a deadline, each line handed over as it is read. */
  interface Stream {
    ContainerProcess.Result run(List<String> argv, Duration deadline, Consumer<String> line);
  }

  /** The driver's own: {@link ContainerProcess#stream}, no stdin, the runner's environment. */
  static final Stream FORKED =
      (argv, deadline, line) -> ContainerProcess.stream(null, argv, null, null, deadline, line);

  interface Sleeper {
    void sleep(Duration duration) throws InterruptedException;
  }

  /** One event as {@link #FORMAT} prints it; empty strings for what docker did not say. */
  record Event(
      long timeNano,
      String action,
      String id,
      String name,
      String image,
      String exitCode,
      String signal) {}

  private final String binary;
  private final TargetNames names;
  private final StateFile cursor;
  private final NodeRecords records;
  private final Stream stream;
  private final Clock clock;
  private final Sleeper sleeper;
  private final Duration hold;

  private volatile boolean closed;
  private Thread thread;

  // Guarded by `this`: the reader thread's lines may come in late, on another thread.
  private long lastSeen = -1;
  private long delivered;
  private long unparsed;
  private String lastWords;
  private boolean failing;
  private boolean cursorFailing;

  ContainerEvents(
      String binary,
      TargetNames names,
      Path stateDir,
      NodeRecords records,
      Stream stream,
      Clock clock,
      Sleeper sleeper,
      Duration hold) {
    this.binary = binary;
    this.names = names;
    this.cursor = new StateFile(stateDir.resolve(CURSOR));
    this.records = records;
    this.stream = stream;
    this.clock = clock;
    this.sleeper = sleeper;
    this.hold = hold;
  }

  /** Start the reader on a daemon thread of its own; a second call does nothing. */
  synchronized void start() {
    if (thread != null || closed) {
      return;
    }
    thread = new Thread(this::runSafely, "system-runner-docker-events");
    thread.setDaemon(true);
    thread.start();
  }

  /**
   * Stop the reader: the stream in flight is killed and reaped by the driver's interrupt handling,
   * and no other is started. Waits a moment for the thread, never longer.
   */
  void close() {
    closed = true;
    Thread t;
    synchronized (this) {
      t = thread;
    }
    if (t == null) {
      return;
    }
    t.interrupt();
    try {
      t.join(Duration.ofSeconds(10).toMillis());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private void runSafely() {
    try {
      run();
    } catch (InterruptedException e) {
      // closing
    } catch (RuntimeException | Error e) {
      LOG.warnf("system-runner stopped reading docker's container events: %s", e.toString());
    }
  }

  /** The loop: resume, stream, back off — until {@link #close}. */
  void run() throws InterruptedException {
    resumeFromCursor();
    long firstStart = -1;
    Duration backoff = FIRST_BACKOFF;
    while (!closed) {
      String since;
      synchronized (this) {
        long from = lastSeen >= 0 ? lastSeen : firstStart;
        since = from < 0 ? null : since(from);
        delivered = 0;
        lastWords = null;
      }
      if (firstStart < 0) {
        firstStart = nowNanos();
      }
      List<String> argv = DockerArgv.events(binary, ACTIONS, since, FORMAT);
      Instant started = clock.instant();
      ContainerProcess.Result result;
      try {
        result = stream.run(argv, hold, this::lineSafely);
      } catch (RuntimeException e) {
        result = new ContainerProcess.Result(-1, String.valueOf(e.getMessage()), false, false);
      }
      if (closed) {
        return;
      }
      boolean lived = Duration.between(started, clock.instant()).compareTo(HEALTHY) >= 0;
      boolean healthy;
      String reason;
      synchronized (this) {
        healthy = delivered > 0 || result.timedOut() || lived;
        reason = lastWords;
      }
      if (healthy) {
        backoff = FIRST_BACKOFF;
        recovered();
      } else if (result.exitCode() != 0) {
        failing(result, reason);
      }
      sleeper.sleep(backoff);
      if (!healthy) {
        Duration doubled = backoff.multipliedBy(2);
        backoff = doubled.compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : doubled;
      }
    }
  }

  private synchronized void failing(ContainerProcess.Result result, String reason) {
    if (failing) {
      return;
    }
    failing = true;
    String why =
        reason != null
            ? reason
            : result.output() != null && !result.output().isBlank()
                ? result.output().strip()
                : "exit " + result.exitCode();
    LOG.warnf(
        "system-runner cannot read docker's container events: %s; trying again, up to every %ds",
        why, MAX_BACKOFF.toSeconds());
  }

  private synchronized void recovered() {
    if (failing) {
      failing = false;
      LOG.infof("system-runner reads docker's container events again");
    }
  }

  /** The kept place, unless it is absent, unreadable or older than {@link #STALE}. */
  private void resumeFromCursor() {
    Optional<String> kept = cursor.read();
    if (kept.isEmpty() || kept.get().isEmpty()) {
      return;
    }
    long at;
    try {
      at = Long.parseLong(kept.get());
    } catch (NumberFormatException e) {
      LOG.infof("system-runner ignores %s: not a time", cursor.path());
      return;
    }
    if (at <= 0 || at < nowNanos() - STALE.toNanos()) {
      LOG.infof(
          "system-runner reads docker's container events from now: the place it kept is older than"
              + " %d minutes",
          STALE.toMinutes());
      return;
    }
    synchronized (this) {
      lastSeen = at;
    }
  }

  private void lineSafely(String raw) {
    try {
      line(raw);
    } catch (RuntimeException e) {
      synchronized (this) {
        unparsed++;
      }
    }
  }

  /** One line of the stream: an event shipped, docker's words kept, or a line skipped. */
  synchronized void line(String raw) {
    if (raw == null) {
      return;
    }
    if (!raw.startsWith(MARK + "|")) {
      String words = raw.strip();
      if (!words.isEmpty()) {
        lastWords = words.length() > WORDS_MAX ? words.substring(0, WORDS_MAX) : words;
      }
      return;
    }
    Optional<Event> parsed = parse(raw);
    if (parsed.isEmpty()) {
      if (unparsed++ == 0) {
        LOG.debugf("system-runner skipped a docker event line it could not read: %s", raw);
      }
      return;
    }
    Event event = parsed.get();
    if (event.timeNano() <= lastSeen) {
      return;
    }
    records.ship(record(event, names));
    lastSeen = event.timeNano();
    delivered++;
    if (failing) {
      failing = false;
      LOG.infof("system-runner reads docker's container events again");
    }
    Optional<String> failed = cursor.write(Long.toString(lastSeen));
    if (failed.isPresent() && !cursorFailing) {
      cursorFailing = true;
      LOG.warnf(
          "system-runner could not keep its place in docker's container events in %s: %s",
          cursor.path(), failed.get());
    } else if (failed.isEmpty()) {
      cursorFailing = false;
    }
  }

  /** {@link #FORMAT}'s line as an event, or empty when it is not one. */
  static Optional<Event> parse(String line) {
    String[] f = line.split("\\|", -1);
    if (f.length != 8 || !MARK.equals(f[0])) {
      return Optional.empty();
    }
    long time;
    try {
      time = Long.parseLong(f[1].strip());
    } catch (NumberFormatException e) {
      return Optional.empty();
    }
    String action = f[2].strip();
    String id = f[3].strip();
    String exitCode = f[6].strip();
    String signal = f[7].strip();
    if (time <= 0
        || !ACTIONS.contains(action)
        || !HEX_ID.matcher(id).matches()
        || (!exitCode.isEmpty() && !NUMBER.matcher(exitCode).matches())
        || (!signal.isEmpty() && !NUMBER.matcher(signal).matches())) {
      return Optional.empty();
    }
    return Optional.of(new Event(time, action, id, f[4].strip(), f[5].strip(), exitCode, signal));
  }

  /**
   * The record an event ships as: its own time, one readable line, the attributes below and no
   * other — never another attribute or label of the container's, which may carry anything its
   * owner set. WARN for an {@code oom} and a {@code die} with a non-zero exit code; INFO otherwise.
   */
  static NodeRecord record(Event event, TargetNames names) {
    String shown = event.name().isEmpty() ? event.id().substring(0, 12) : event.name();
    StringBuilder body = new StringBuilder(event.action()).append(' ').append(shown);
    Map<String, String> attributes = new LinkedHashMap<>();
    attributes.put(RECORD_KIND, KIND);
    attributes.put("docker.event", event.action());
    attributes.put("container.id", event.id());
    attributes.put("container.name", event.name());
    attributes.put("container.image", event.image());
    NodeRecord.Level level = NodeRecord.Level.INFO;
    switch (event.action()) {
      case "die" -> {
        if (!event.exitCode().isEmpty()) {
          body.append(" exit ").append(event.exitCode());
          attributes.put("exit.code", event.exitCode());
          if (Integer.parseInt(event.exitCode()) != 0) {
            level = NodeRecord.Level.WARN;
          }
        }
      }
      case "kill" -> {
        if (!event.signal().isEmpty()) {
          body.append(" signal ").append(event.signal());
          attributes.put("signal", event.signal());
        }
      }
      case "oom" -> level = NodeRecord.Level.WARN;
      default -> {}
    }
    names.leaseOf(event.name()).ifPresent(lease -> attributes.put("qits.lease.id", lease));
    return new NodeRecord(event.timeNano(), level, body.toString(), attributes);
  }

  /** {@code --since} for a {@code TimeNano}: unix seconds and the nine-digit fraction. */
  static String since(long timeNano) {
    return (timeNano / 1_000_000_000L) + "." + String.format("%09d", timeNano % 1_000_000_000L);
  }

  /** How many event lines were skipped as unreadable. */
  synchronized long unparsed() {
    return unparsed;
  }

  private long nowNanos() {
    Instant now = clock.instant();
    return now.getEpochSecond() * 1_000_000_000L + now.getNano();
  }
}
