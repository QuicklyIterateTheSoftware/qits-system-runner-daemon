package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import eu.wohlben.qits.runner.toolkit.testing.FakeDocker;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OneWriteRecordsTest {

  @TempDir Path dir;

  /** A many-line argument, as the first-run script is, made at once with short calls. */
  @Test
  void concurrentCallsWithManyLineArgumentsAreReadBackAsTheCallsMade() throws Exception {
    FakeDocker docker = OneWriteRecords.of(new FakeDocker(dir));
    String script =
        IntStream.range(0, 80).mapToObj(i -> "line " + i + " of a script").collect(Collectors.joining("\n"));
    int each = 60;
    ExecutorService pool = Executors.newFixedThreadPool(3);
    try {
      List<Future<?>> calls = new ArrayList<>();
      calls.add(pool.submit(() -> call(docker, each, "run", "--rm", "-c", script)));
      calls.add(pool.submit(() -> call(docker, each, "inspect", "--type", "container", "c1")));
      calls.add(pool.submit(() -> call(docker, each, "ps", "-a")));
      for (Future<?> f : calls) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }

    List<List<String>> seen = docker.calls();
    assertEquals(3 * each, seen.size(), "every call is one record");
    for (List<String> call : seen) {
      switch (call.getFirst()) {
        case "run" -> assertEquals(List.of("run", "--rm", "-c", script), call);
        case "inspect" -> assertEquals(List.of("inspect", "--type", "container", "c1"), call);
        default -> assertEquals(List.of("ps", "-a"), call);
      }
    }
  }

  @Test
  void aFakeThatNoLongerAppendsSoIsRefused() throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    Files.writeString(Path.of(docker.binary()), "#!/bin/sh\n", StandardCharsets.UTF_8);
    assertThrows(IllegalStateException.class, () -> OneWriteRecords.of(docker));
  }

  private static Void call(FakeDocker docker, int times, String... args) throws Exception {
    List<String> argv = new ArrayList<>(List.of(docker.binary()));
    argv.addAll(List.of(args));
    for (int i = 0; i < times; i++) {
      Process p = new ProcessBuilder(argv).redirectErrorStream(true).start();
      p.getInputStream().readAllBytes();
      assertEquals(0, p.waitFor());
    }
    return null;
  }
}
