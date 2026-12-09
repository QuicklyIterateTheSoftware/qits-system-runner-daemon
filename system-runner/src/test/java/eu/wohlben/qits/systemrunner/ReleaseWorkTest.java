package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.containers.driver.ContainersDriver;
import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import eu.wohlben.qits.runner.toolkit.RunnerIdentity;
import eu.wohlben.qits.runner.toolkit.testing.FakeDocker;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * The release work (qits-3601): a request's work volume bound to its directory in the target's
 * release work volume, made by two root helpers from the runner's own image, and its directory
 * removed after a purge.
 */
@EnabledOnOs(OS.LINUX)
class ReleaseWorkTest {

  private static final RunnerIdentity IDENTITY = SystemRunnerIdentity.IDENTITY;
  private static final String TARGET = "r1";
  private static final String ROOT = "qits-system-runner-release-work-r1";
  private static final String KEY = "rel-qrels-rr-1";
  private static final String WORK = "qits-system-runner-work-rel-qrels-rr-1-r1";
  private static final String SELF_IMAGE = "registry.example/qits/qits-system-runner:2026.1209.1";
  private static final String MOUNTPOINT = "/var/lib/docker/volumes/" + ROOT + "/_data";
  private static final Duration DEADLINE = Duration.ofSeconds(10);

  @TempDir Path dir;

  private FakeDocker docker;
  private RunnerDocker runner;
  private ContainersDriver driver;
  private final AtomicReference<Optional<String>> image =
      new AtomicReference<>(Optional.of(SELF_IMAGE));
  private ReleaseWork work;

  @BeforeEach
  void setUp() throws Exception {
    docker = new FakeDocker(dir);
    runner = new RunnerDocker(IDENTITY, docker.binary(), DEADLINE);
    driver = runner.driver();
    work =
        new ReleaseWork(
            IDENTITY,
            TARGET,
            runner,
            new TargetVolumes(IDENTITY, TARGET, ExternalVolumes.NONE),
            image::get);
  }

  private void absent(String volume) throws Exception {
    docker.answerFor("volume-inspect", volume, 1, "", "Error: No such volume: " + volume);
  }

  @Test
  void aRequestVolumeIsBoundToItsDirectoryWhichAHelperMakesFirst() throws Exception {
    absent(WORK);
    docker.answerFor("volume-inspect", ROOT, 0, MOUNTPOINT + "\n", "");
    assertEquals(ROOT, work.volume());
    assertFalse(work.active());
    work.active(true);
    assertTrue(work.active());
    docker.answerFor("run-rm", KEY, 0, "200001\n", "");

    assertEquals(Optional.empty(), work.ensure(driver, KEY, DEADLINE));

    assertEquals(Map.of("qits.system.runner", TARGET), docker.volumes().get(ROOT), "labelled");
    List<List<String>> runs = docker.calls("run");
    assertEquals(2, runs.size(), runs::toString);
    List<String> made = work.mkdirArgv(SELF_IMAGE, KEY);
    assertEquals(made.subList(1, made.size()), runs.get(0));
    List<String> mkdir = runs.get(0);
    assertTrue(mkdir.contains("--rm"), mkdir::toString);
    assertTrue(mkdir.contains(ROOT + ":/work"), mkdir::toString);
    assertEquals(List.of(SELF_IMAGE, "-c", ReleaseWork.MKDIR, "sh", KEY),
        mkdir.subList(mkdir.size() - 5, mkdir.size()));
    List<String> bind = runs.get(1);
    String mount = bind.get(bind.indexOf("--mount") + 1);
    assertEquals(
        "type=volume,source="
            + WORK
            + ",target=/v,volume-driver=local,volume-opt=type=none,volume-opt=o=bind,"
            + "volume-opt=device="
            + MOUNTPOINT
            + "/"
            + KEY
            + ",volume-label=qits.system.runner=r1,volume-label=qits.system.runner.work-key="
            + KEY
            + ",volume-label=qits.system.runner.release-uid=200001",
        mount);
    assertEquals("/bin/true", bind.get(bind.indexOf("--entrypoint") + 1));
  }

  @Test
  void aVolumeThatIsThereAlreadyIsKeptAsItIs() throws Exception {
    docker.answerFor("volume-inspect", WORK, 0, WORK + "\n", "");
    assertEquals(Optional.empty(), work.ensure(driver, KEY, DEADLINE));
    assertTrue(docker.calls("run").isEmpty());
  }

  @Test
  void eachStepThatFailsSaysWhy() throws Exception {
    assertTrue(work.ensure(driver, "Not_A_Key", DEADLINE).orElseThrow().contains("cannot be part"));

    docker.answerFor("volume-inspect", WORK, 1, "", "Cannot connect to the Docker daemon");
    assertTrue(
        work.ensure(driver, KEY, DEADLINE).orElseThrow().contains("could not say whether"));

    absent(WORK);
    image.set(Optional.empty());
    assertTrue(work.ensure(driver, KEY, DEADLINE).orElseThrow().contains("no image of its own"));
    image.set(Optional.of(SELF_IMAGE));

    docker.answerFor("volume-inspect", ROOT, 0, "not-a-path\n", "");
    assertTrue(work.ensure(driver, KEY, DEADLINE).orElseThrow().contains("did not say where"));

    docker.answerFor("volume-inspect", ROOT, 0, MOUNTPOINT + "\n", "");
    docker.answer("run-rm", 1, "", "/work/" + KEY + " is a symlink");
    assertTrue(
        work.ensure(driver, KEY, DEADLINE).orElseThrow().contains("is a symlink"),
        "the directory helper's own words");

    // the directory helper ends with the key, the bind helper with the image
    docker.answerFor("run-rm", KEY, 0, "1000\n", "");
    assertTrue(
        work.ensure(driver, KEY, DEADLINE).orElseThrow().contains("has no request user"),
        "a directory not owned by a request user is never bound");
    docker.answerFor("run-rm", KEY, 0, "200001\n", "");
    docker.answerFor("run-rm", SELF_IMAGE, 1, "", "invalid mount config");
    Optional<String> bound = work.ensure(driver, KEY, DEADLINE);
    assertTrue(bound.orElseThrow().contains("invalid mount config"), bound::toString);
  }

  @Test
  void aRequestsUserIsItsBoundVolumesLabel() throws Exception {
    String format = "{{index .Labels \"qits.system.runner.release-uid\"}}";
    docker.answerFor("volume-inspect", format, 0, "200007\n", "");
    assertEquals(Optional.of(200007), work.uidOf(KEY));
    docker.answerFor("volume-inspect", format, 0, "\n", "");
    assertEquals(Optional.empty(), work.uidOf(KEY), "a plain volume has none");
    docker.answerFor("volume-inspect", format, 1, "", "Error: No such volume");
    assertEquals(Optional.empty(), work.uidOf(KEY));
    assertEquals(Optional.empty(), work.uidOf("Not_A_Key"), "never throws");
    List<String> read = docker.calls("volume").getFirst();
    assertEquals(List.of("volume", "inspect", WORK, "--format", format), read);

    assertEquals(200001, ReleaseWork.uid("noise\n200001\n"));
    assertEquals(null, ReleaseWork.uid("200000"), "the task user is no request's");
    assertEquals(null, ReleaseWork.uid("x"));
    assertEquals(null, ReleaseWork.uid(" "));
    assertEquals(null, ReleaseWork.uid(null));
  }

  @Test
  void aRootVolumeDockerCannotMakeFailsTheRequestVolume() throws Exception {
    absent(WORK);
    docker.answer("volume-create", 1, "", "no space left on device");
    assertTrue(work.ensure(driver, KEY, DEADLINE).orElseThrow().contains("could not create"));
  }

  @Test
  void aPurgedRequestsDirectoryIsRemovedByAHelperWhenTheReleaseWorkVolumeExists() throws Exception {
    absent(ROOT);
    work.remove(KEY, DEADLINE);
    assertTrue(docker.calls("run").isEmpty(), "no release work volume: nothing to remove");

    docker.answerFor("volume-inspect", ROOT, 0, ROOT + "\n", "");
    work.remove(KEY, DEADLINE);
    List<String> rm = docker.calls("run").getLast();
    assertEquals(List.of(SELF_IMAGE, "-c", ReleaseWork.REMOVE, "sh", KEY),
        rm.subList(rm.size() - 5, rm.size()));
    assertTrue(rm.contains(ROOT + ":/work"));
    List<String> removal = work.removeArgv(SELF_IMAGE, KEY);
    assertEquals(removal.subList(1, removal.size()), rm);

    int before = docker.calls("run").size();
    work.remove("Not_A_Key", DEADLINE);
    image.set(Optional.empty());
    work.remove(KEY, DEADLINE);
    assertEquals(before, docker.calls("run").size(), "no helper for a bad key or without an image");

    image.set(Optional.of(SELF_IMAGE));
    docker.answer("run-rm", 1, "", "busy");
    work.remove(KEY, DEADLINE); // logged, never thrown
    docker.answerFor("volume-inspect", ROOT, 1, "", "Cannot connect to the Docker daemon");
    work.remove(KEY, DEADLINE); // logged, never thrown
  }
}
