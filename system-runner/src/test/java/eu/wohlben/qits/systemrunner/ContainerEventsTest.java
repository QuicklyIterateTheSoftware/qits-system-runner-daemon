package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.containers.driver.docker.ContainerProcess;
import eu.wohlben.qits.runner.toolkit.NodeRecord;
import eu.wohlben.qits.runner.toolkit.NodeRecord.Level;
import eu.wohlben.qits.runner.toolkit.testing.FakeDocker;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * The node's docker events as node records (qits-3206): every action's record, exactly its
 * attributes and level; the resume with {@code --since} and no duplicate on the overlap; the place
 * kept across a restart; a failing stream logged once; and one real stream through {@link
 * FakeDocker}, the argv it was asked with recorded.
 */
class ContainerEventsTest {

  private static final String TARGET = "1a2b3c4d-0000-4000-8000-000000000001";
  private static final String LEASE = "8273c743-e0bb-4d93-90d4-391aa10d9151";
  private static final String LEASE_NAME = "qits-system-runner-lease-" + LEASE + "-1a2b3c4d";
  private static final String ID =
      "4f6c1e0b2a9d4f6c1e0b2a9d4f6c1e0b2a9d4f6c1e0b2a9d4f6c1e0b2a9d0001";
  private static final String IMAGE = "registry.qits.example.eu/qits/workspace:2026.1207.1";
  private static final TargetNames NAMES =
      new TargetNames(SystemRunnerIdentity.IDENTITY, TARGET);

  /** 2026-12-07T09:00:00Z, and its nanos. */
  private static final Instant NOW = Instant.parse("2026-12-07T09:00:00Z");

  private static final long NOW_NANOS = NOW.getEpochSecond() * 1_000_000_000L;

  @TempDir Path state;

  private final List<NodeRecord> shipped = Collections.synchronizedList(new ArrayList<>());
  private final MovingClock clock = new MovingClock(NOW);
  private final List<Duration> slept = new ArrayList<>();

  // ---- one event, one record -------------------------------------------------------------------

  @Test
  void aLeaseDyingWithANonZeroExitIsAWarnNamingItsLease() {
    NodeRecord record = recordOf(line(NOW_NANOS, "die", ID, LEASE_NAME, IMAGE, "137", ""));

    assertEquals(NOW_NANOS, record.epochNanos(), "the event's own time");
    assertEquals(Level.WARN, record.level());
    assertEquals("die " + LEASE_NAME + " exit 137", record.body());
    assertEquals(
        attributes(
            "qits.node.record", "docker-event",
            "docker.event", "die",
            "container.id", ID,
            "container.name", LEASE_NAME,
            "container.image", IMAGE,
            "exit.code", "137",
            "qits.lease.id", LEASE),
        record.attributes());
  }

  @Test
  void aCleanExitAndADieWithoutAnExitCodeAreInfo() {
    NodeRecord clean = recordOf(line(NOW_NANOS, "die", ID, "postgres", "postgres:17", "0", ""));
    assertEquals(Level.INFO, clean.level());
    assertEquals("die postgres exit 0", clean.body());
    assertEquals("0", clean.attributes().get("exit.code"));

    NodeRecord unsaid = recordOf(line(NOW_NANOS, "die", ID, "postgres", "postgres:17", "", ""));
    assertEquals(Level.INFO, unsaid.level());
    assertEquals("die postgres", unsaid.body());
    assertFalse(unsaid.attributes().containsKey("exit.code"), unsaid.attributes()::toString);
  }

  @Test
  void aKillCarriesItsSignalAndANonLeaseHasNoLeaseId() {
    NodeRecord record = recordOf(line(NOW_NANOS, "kill", ID, "postgres", "postgres:17", "", "15"));

    assertEquals(Level.INFO, record.level());
    assertEquals("kill postgres signal 15", record.body());
    assertEquals(
        attributes(
            "qits.node.record", "docker-event",
            "docker.event", "kill",
            "container.id", ID,
            "container.name", "postgres",
            "container.image", "postgres:17",
            "signal", "15"),
        record.attributes());
  }

  @Test
  void anOomIsAWarnAndStartAndRestartAreInfoWithNothingElse() {
    NodeRecord oom = recordOf(line(NOW_NANOS, "oom", ID, LEASE_NAME, IMAGE, "", ""));
    assertEquals(Level.WARN, oom.level());
    assertEquals("oom " + LEASE_NAME, oom.body());
    assertEquals(LEASE, oom.attributes().get("qits.lease.id"));

    for (String action : List.of("start", "restart")) {
      NodeRecord record = recordOf(line(NOW_NANOS, action, ID, "postgres", "postgres:17", "", ""));
      assertEquals(Level.INFO, record.level(), action);
      assertEquals(action + " postgres", record.body());
      assertEquals(
          attributes(
              "qits.node.record", "docker-event",
              "docker.event", action,
              "container.id", ID,
              "container.name", "postgres",
              "container.image", "postgres:17"),
          record.attributes());
    }
  }

  @Test
  void anotherTargetsLeaseContainerIsNoLeaseOfThisOne() {
    String other = "qits-system-runner-lease-" + LEASE + "-99999999";
    NodeRecord record = recordOf(line(NOW_NANOS, "die", ID, other, IMAGE, "1", ""));
    assertFalse(record.attributes().containsKey("qits.lease.id"), record.attributes()::toString);
  }

  @Test
  void aLineThatDoesNotParseIsSkippedAndCountedAndDockersOwnWordsAreNot() {
    ContainerEvents events = events(state);
    events.line("qits-event|not-a-time|die|" + ID + "|x|y||");
    events.line("qits-event|" + NOW_NANOS + "|exec_start|" + ID + "|x|y||");
    events.line("qits-event|" + NOW_NANOS + "|die|not-hex|x|y||");
    events.line("qits-event|" + NOW_NANOS + "|die|" + ID + "|x|y|");
    events.line("Error response from daemon: something");
    events.line(line(NOW_NANOS, "start", ID, "postgres", "postgres:17", "", ""));

    assertEquals(4, events.unparsed());
    assertEquals(1, shipped.size(), shipped::toString);
  }

  // ---- the stream: resume, cursor, failures ----------------------------------------------------

  @Test
  void eachStreamResumesSinceTheLastEventAndTheOverlapIsNeverShippedTwice() throws Exception {
    long first = NOW_NANOS + 1_000;
    long second = NOW_NANOS + 2_000_000_123L;
    long third = NOW_NANOS + 5_000_000_000L;
    Script script =
        new Script()
            .stream(
                0,
                line(first, "start", ID, "a", "i", "", ""),
                line(second, "die", ID, "a", "i", "0", ""))
            .stream(
                0,
                line(second, "die", ID, "a", "i", "0", ""),
                line(third, "start", ID, "b", "i", "", ""));
    ContainerEvents events = events(state, script);
    script.reader = events;

    events.run();

    assertEquals(
        List.of(first, second, third), shipped.stream().map(NodeRecord::epochNanos).toList());
    assertFalse(script.argvs.get(0).contains("--since"), "the first stream is from now on");
    assertEquals(
        ContainerEvents.since(second),
        sinceOf(script.argvs.get(1)),
        "the second resumes at the last");
    assertEquals(
        (NOW_NANOS / 1_000_000_000L + 2) + ".000000123", ContainerEvents.since(second));
    assertEquals(
        Long.toString(third),
        Files.readString(state.resolve(ContainerEvents.CURSOR)).strip(),
        "the place is kept");
  }

  @Test
  void aStreamThatDeliveredNothingResumesFromWhenTheFirstOneStarted() throws Exception {
    Script script = new Script().stream(0).stream(0);
    ContainerEvents events = events(state, script);
    script.reader = events;

    events.run();

    assertEquals(ContainerEvents.since(NOW_NANOS), sinceOf(script.argvs.get(1)));
  }

  @Test
  void aRestartedRunnerResumesFromTheKeptPlaceAndSkipsWhatItShippedBefore() throws Exception {
    long shippedBefore = NOW_NANOS - 60_000_000_000L;
    Script before = new Script().stream(0, line(shippedBefore, "die", ID, "a", "i", "1", ""));
    ContainerEvents first = events(state, before);
    before.reader = first;
    first.run();
    shipped.clear();

    long whileDown = NOW_NANOS - 30_000_000_000L;
    Script after =
        new Script()
            .stream(
                0,
                line(shippedBefore, "die", ID, "a", "i", "1", ""),
                line(whileDown, "oom", ID, "b", "i", "", ""));
    ContainerEvents restarted = events(state, after);
    after.reader = restarted;
    restarted.run();

    assertEquals(ContainerEvents.since(shippedBefore), sinceOf(after.argvs.get(0)));
    assertEquals(List.of(whileDown), shipped.stream().map(NodeRecord::epochNanos).toList());
  }

  @Test
  void aKeptPlaceOlderThanAnHourIsIgnored() throws Exception {
    Files.writeString(
        state.resolve(ContainerEvents.CURSOR),
        Long.toString(NOW_NANOS - Duration.ofMinutes(61).toNanos()) + "\n");
    Script script = new Script().stream(0);
    ContainerEvents events = events(state, script);
    script.reader = events;

    events.run();

    assertFalse(script.argvs.get(0).contains("--since"), script.argvs::toString);
  }

  @Test
  void aFailingStreamIsOneWarnAndItsReturnOneInfoWithTheBackoffDoublingAndReset()
      throws Exception {
    String reason =
        "Cannot connect to the Docker daemon at unix:///var/run/docker.sock. Is the docker daemon"
            + " running?";
    Script script =
        new Script()
            .stream(1, reason)
            .stream(1, reason)
            .stream(1, reason)
            .stream(0, line(NOW_NANOS, "start", ID, "a", "i", "", ""))
            .stream(1, reason)
            .stream(0);
    ContainerEvents events = events(state, script);
    script.reader = events;

    try (LogCapture log = LogCapture.start(ContainerEvents.class)) {
      events.run();
      List<String> lines = log.lines();
      assertEquals(
          List.of(
              "WARN system-runner cannot read docker's container events: "
                  + reason
                  + "; trying again, up to every 30s",
              "INFO system-runner reads docker's container events again",
              "WARN system-runner cannot read docker's container events: "
                  + reason
                  + "; trying again, up to every 30s"),
          lines);
    }
    assertEquals(
        List.of(1L, 2L, 4L, 1L, 1L), slept.stream().map(Duration::toSeconds).toList(), "backoff");
  }

  @Test
  void theBackoffIsCappedAtThirtySeconds() throws Exception {
    Script script = new Script();
    for (int i = 0; i < 8; i++) {
      script.stream(0);
    }
    ContainerEvents events = events(state, script);
    script.reader = events;

    events.run();

    assertEquals(
        List.of(1L, 2L, 4L, 8L, 16L, 30L, 30L), slept.stream().map(Duration::toSeconds).toList());
  }

  /**
   * One real stream through the driver's process seam against {@link FakeDocker}: it prints its
   * events and stays open, and the reader ships them while it is open, asked with the driver's
   * argv.
   */
  @Test
  @EnabledOnOs(OS.LINUX)
  void aRealStreamIsAskedWithTheDriversArgvAndShippedWhileItIsOpen(@TempDir Path dockerDir)
      throws Exception {
    FakeDocker docker = new FakeDocker(dockerDir);
    docker
        .answer(
            "events",
            0,
            line(NOW_NANOS, "start", ID, LEASE_NAME, IMAGE, "", "")
                + "\n"
                + line(NOW_NANOS + 1, "die", ID, LEASE_NAME, IMAGE, "137", "")
                + "\n",
            "")
        .holdOpen("events", 15);
    ContainerEvents events =
        new ContainerEvents(
            docker.binary(),
            NAMES,
            state,
            shipped::add,
            ContainerEvents.FORKED,
            Clock.systemUTC(),
            d -> Thread.sleep(d.toMillis()),
            Duration.ofSeconds(60));
    events.start();
    try {
      long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
      while (shipped.size() < 2 && System.nanoTime() < deadline) {
        Thread.sleep(20);
      }
      assertEquals(2, shipped.size(), shipped::toString);
      assertEquals("die " + LEASE_NAME + " exit 137", shipped.get(1).body());
      List<String> expected = new ArrayList<>(List.of("events", "--filter", "type=container"));
      for (String action : ContainerEvents.ACTIONS) {
        expected.add("--filter");
        expected.add("event=" + action);
      }
      expected.add("--format");
      expected.add(ContainerEvents.FORMAT);
      assertEquals(List.of(expected), docker.calls("events"), "one stream, still open");
    } finally {
      events.close();
    }
    assertTrue(docker.calls("events").size() <= 1, "no stream after the close");
  }

  @Test
  void theFormatPrintsEveryFieldTheParserReads() {
    assertEquals(
        "qits-event|{{.TimeNano}}|{{.Action}}|{{.Actor.ID}}|{{index .Actor.Attributes \"name\"}}"
            + "|{{index .Actor.Attributes \"image\"}}|{{index .Actor.Attributes \"exitCode\"}}"
            + "|{{index .Actor.Attributes \"signal\"}}",
        ContainerEvents.FORMAT);
  }

  // ---- helpers ---------------------------------------------------------------------------------

  private NodeRecord recordOf(String line) {
    return ContainerEvents.record(ContainerEvents.parse(line).orElseThrow(), NAMES);
  }

  private static String line(
      long time, String action, String id, String name, String image, String exit, String signal) {
    return String.join(
        "|", "qits-event", Long.toString(time), action, id, name, image, exit, signal);
  }

  private static Map<String, String> attributes(String... pairs) {
    Map<String, String> map = new LinkedHashMap<>();
    for (int i = 0; i < pairs.length; i += 2) {
      map.put(pairs[i], pairs[i + 1]);
    }
    return map;
  }

  private static String sinceOf(List<String> argv) {
    int at = argv.indexOf("--since");
    return at < 0 ? null : argv.get(at + 1);
  }

  private ContainerEvents events(Path stateDir) {
    return events(stateDir, new Script());
  }

  private ContainerEvents events(Path stateDir, ContainerEvents.Stream stream) {
    return new ContainerEvents(
        "docker",
        NAMES,
        stateDir,
        shipped::add,
        stream,
        clock,
        d -> {
          slept.add(d);
          clock.advance(d);
        },
        ContainerEvents.HOLD);
  }

  /** Streams played in order, each its lines and exit code; the reader is closed after the last. */
  private final class Script implements ContainerEvents.Stream {
    private final Deque<Object[]> streams = new ArrayDeque<>();
    final List<List<String>> argvs = new ArrayList<>();
    ContainerEvents reader;

    Script stream(int exit, String... lines) {
      streams.add(new Object[] {exit, List.of(lines)});
      return this;
    }

    @Override
    @SuppressWarnings("unchecked")
    public ContainerProcess.Result run(
        List<String> argv, Duration deadline, Consumer<String> line) {
      argvs.add(argv);
      Object[] next = streams.poll();
      if (next != null) {
        ((List<String>) next[1]).forEach(line);
      }
      if (streams.isEmpty() && reader != null) {
        reader.close();
      }
      return new ContainerProcess.Result(next == null ? 0 : (int) next[0], "", false, false);
    }
  }

  /** A clock the sleeper moves. */
  static final class MovingClock extends Clock {
    private volatile Instant now;

    MovingClock(Instant start) {
      this.now = start;
    }

    void advance(Duration d) {
      now = now.plus(d);
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }
}
