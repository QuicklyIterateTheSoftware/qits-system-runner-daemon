package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.containers.driver.ContainersDriver;
import eu.wohlben.qits.containers.driver.docker.DockerArgv;
import eu.wohlben.qits.containers.driver.docker.HostRunArgv;
import eu.wohlben.qits.containers.driver.spec.HostRunSpec;
import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import eu.wohlben.qits.runner.toolkit.RunnerIdentity;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerProtocol;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.jboss.logging.Logger;

/**
 * The target's release work (qits-3601): where the standing preparer reaches every request's
 * checkout, while a request's own lease reaches its own alone.
 *
 * <p><b>The shape.</b> One volume per target, {@code qits-system-runner-release-work-<id8>}, holds
 * one directory per request, {@code <work key>/}. The preparer mounts it whole at {@code /work}.
 * A request's work volume, {@code qits-system-runner-work-<work key>-<id8>}, is then not a volume
 * of its own data but a local volume bound to that directory ({@code type=none,o=bind,device=
 * <mountpoint>/<work key>}): a request's lease mounts it at {@code /workspace} as before, and the
 * kernel shows it that directory and nothing above it. Repository code runs in a request's lease,
 * so it must never see another request's files; the preparer runs the platform's own code.
 *
 * <p><b>Why not the alternatives.</b> A volume subpath mount ({@code volume-subpath}) needs Docker
 * 26 on every target and is not in the driver yet. Mounting docker's volume directory into the
 * preparer would show it every volume on the host. A bound volume works on every Docker version,
 * needs nothing new of the driver, and leaves a request's container spec as it was.
 *
 * <p><b>Each request has its own user</b> (the security review of qits-3601). The preparer serves
 * every request, and a request's own lease runs repository code that can plant a symlink in its
 * directory pointing at another request's. So no request directory is shared by two users: the
 * helper that makes {@code <work key>/} gives it a user id of its own, from {@link
 * #REQUEST_UID_BASE} up and never used twice on the target, owner of the directory with mode
 * 0700. {@code /work} itself is root's, 0711: nobody lists it. The request's lease runs as that
 * user ({@link LeaseLauncher}), and so does every preparer command for that request ({@link
 * LeaseExecs}). Leases drop every capability, so a link into another request's directory ends in
 * "permission denied": the kernel enforces the boundary, not the scripts that follow links. The id
 * is a label of the bound volume, {@link #UID_LABEL_SUFFIX}.
 *
 * <p><b>Made by two short helpers</b> from the runner's own image, root and {@code --rm}: one makes
 * the directory (refusing a symlink there) and answers its user; the second mounts the bound
 * volume once, which makes it, labelled as any work volume and with that user. A purge removes the
 * volume as before, then the directory with a third helper.
 *
 * <p>Only while the estate has a preparer: without one a work volume is a plain volume, as before.
 * A plain one made earlier stays plain and is not seen by the preparer.
 */
final class ReleaseWork {

  private static final Logger LOG = Logger.getLogger(ReleaseWork.class);

  /** The node volume's purpose: {@code qits-system-runner-release-work-<id8>}. */
  static final String PURPOSE = "release-work";

  /** Where a helper mounts the release work volume. */
  static final String ROOT = SystemRunnerProtocol.PREPARER_WORK_DIR;

  /**
   * The user of a preparer command for no request (qits-3601): it owns no request directory, so it
   * sees none.
   */
  static final int TASK_UID = 200000;

  /** The first user id a request directory is given; each later one the next. */
  static final int REQUEST_UID_BASE = 200001;

  /** The label suffix that holds a bound work volume's user id. */
  static final String UID_LABEL_SUFFIX = "release-uid";

  /** The start of the format that reads it; the format comes last, after the volume's name. */
  static final String UID_FORMAT_PREFIX = "{{index .Labels \"";

  /**
   * {@code sh -c MKDIR sh <key>}: the request's directory, never through a symlink, owned by its
   * own user with mode 0700; prints that user. A new directory takes the next id of {@code
   * /work/.next-uid}, under a lock directory, and never one a directory holds: an id is never used
   * twice, so a process left behind by a purged request can never reach a later one. A directory
   * owned by an id below {@link #REQUEST_UID_BASE} is refused: it was made before this rule.
   */
  static final String MKDIR =
      """
      set -e
      r=%1$s
      chown 0:0 "$r"
      chmod 0711 "$r"
      d=$r/$1
      if [ -L "$d" ]; then echo "$d is a symlink" >&2; exit 1; fi
      if [ -d "$d" ]; then
        u=$(stat -c %%u "$d")
        if [ "$u" -lt %2$d ]; then echo "$d is owned by $u, not a request user" >&2; exit 1; fi
      else
        i=0
        until mkdir "$r/.lock" 2>/dev/null; do
          i=$((i+1))
          if [ "$i" -ge 30 ]; then rmdir "$r/.lock" 2>/dev/null || true; i=0; fi
          sleep 1
        done
        trap 'rmdir "$r/.lock" 2>/dev/null' EXIT
        u=$(cat "$r/.next-uid" 2>/dev/null || echo %2$d)
        case "$u" in ''|*[!0-9]*) u=%2$d ;; esac
        [ "$u" -ge %2$d ] || u=%2$d
        for o in $(stat -c %%u "$r"/*/ 2>/dev/null); do
          [ "$o" -ge "$u" ] && u=$((o+1))
        done
        mkdir "$d"
        echo $((u+1)) > "$r/.next-uid"
      fi
      chown -h "$u:$u" "$d"
      chmod 0700 "$d"
      echo "$u"
      """
          .formatted(ROOT, REQUEST_UID_BASE);

  /** {@code sh -c REMOVE sh <key>}: the request's directory, gone. */
  static final String REMOVE = "rm -rf -- \"" + ROOT + "/$1\"\n";

  private final RunnerIdentity identity;
  private final String targetId;
  private final RunnerDocker docker;
  private final TargetVolumes volumes;
  private final Supplier<Optional<String>> ownImage;
  private volatile boolean active;

  ReleaseWork(
      RunnerIdentity identity,
      String targetId,
      RunnerDocker docker,
      TargetVolumes volumes,
      Supplier<Optional<String>> ownImage) {
    this.identity = identity;
    this.targetId = targetId;
    this.docker = docker;
    this.volumes = volumes;
    this.ownImage = ownImage;
  }

  /** Whether the latest estate has a running preparer: request volumes are made bound then. */
  boolean active() {
    return active;
  }

  /** Set by each estate: whether it has a running preparer. */
  void active(boolean active) {
    this.active = active;
  }

  /** {@code qits-system-runner-release-work-<id8>}. */
  String volume() {
    return identity.nodeVolume(targetId, PURPOSE);
  }

  /** The release work volume, labelled with the runner's ownership label; idempotent. */
  ContainersDriver.OpResult ensureRoot(ContainersDriver driver, Duration deadline) {
    return volumes.ensureNode(driver, volume(), deadline);
  }

  /**
   * The work volume of {@code workKey}, bound to its directory in the release work volume. Nothing
   * when it exists already, bound or plain. Empty when it is there, else why not.
   */
  Optional<String> ensure(ContainersDriver driver, String workKey, Duration deadline) {
    String name;
    try {
      name = volumes.work(workKey);
      if (TargetVolumes.exists(docker, name)) {
        return Optional.empty();
      }
    } catch (RuntimeException e) {
      return Optional.of(e.getMessage());
    }
    ContainersDriver.OpResult root = ensureRoot(driver, deadline);
    if (!root.ok()) {
      return Optional.of(
          "docker could not create the volume " + volume() + ": " + LeaseLauncher.brief(root.detail()));
    }
    Optional<String> image = ownImage.get();
    if (image.isEmpty()) {
      return Optional.of(
          "system-runner knows no image of its own to make the release work directory with");
    }
    RunnerDocker.Result where =
        docker.run(DockerArgv.volumeInspect(docker.binary(), volume(), "{{.Mountpoint}}"));
    String mountpoint = where.stdout() == null ? "" : where.stdout().strip();
    if (!where.ok() || !mountpoint.startsWith("/")) {
      return Optional.of(
          "docker did not say where " + volume() + " is: " + LeaseLauncher.brief(where.detail()));
    }
    RunnerDocker.Result made = docker.run(mkdirArgv(image.get(), workKey), deadline);
    if (!made.ok()) {
      return Optional.of(
          "could not make the release work directory " + workKey + ": "
              + LeaseLauncher.brief(made.detail()));
    }
    Integer uid = uid(made.stdout());
    if (uid == null) {
      return Optional.of(
          "the release work directory " + workKey + " has no request user: " + made.stdout());
    }
    RunnerDocker.Result bound =
        docker.run(
            bindArgv(image.get(), name, mountpoint + "/" + workKey, workKey, uid), deadline);
    if (!bound.ok()) {
      return Optional.of(
          "docker could not create the volume " + name + ": " + LeaseLauncher.brief(bound.detail()));
    }
    LOG.infof("system-runner made the work volume %s, bound to %s/%s", name, volume(), workKey);
    return Optional.empty();
  }

  /**
   * The directory of {@code workKey} removed, after its purge removed its volume. Nothing when
   * there is no release work volume. Never throws; a failure is logged.
   */
  void remove(String workKey, Duration deadline) {
    try {
      if (!TargetVolumes.exists(docker, volume())) {
        return;
      }
      volumes.work(workKey); // the key must be one a name can hold
      Optional<String> image = ownImage.get();
      if (image.isEmpty()) {
        LOG.warnf("system-runner kept the release work directory %s: no image of its own", workKey);
        return;
      }
      RunnerDocker.Result gone = docker.run(removeArgv(image.get(), workKey), deadline);
      if (!gone.ok()) {
        LOG.warnf(
            "system-runner could not remove the release work directory %s: %s",
            workKey, gone.detail());
      }
    } catch (RuntimeException e) {
      LOG.warnf("system-runner could not remove the release work directory %s: %s", workKey, e);
    }
  }

  /**
   * The request user of {@code workKey}'s work volume: its {@link #UID_LABEL_SUFFIX} label. Empty
   * for a plain volume, one that is not there, or a label that is not an id of {@link
   * #REQUEST_UID_BASE} or more; never throws.
   */
  Optional<Integer> uidOf(String workKey) {
    try {
      RunnerDocker.Result read =
          docker.run(
              List.of(
                  docker.binary(),
                  "volume",
                  "inspect",
                  volumes.work(workKey),
                  "--format",
                  UID_FORMAT_PREFIX + identity.driverNamespace() + UID_LABEL_SUFFIX + "\"}}"));
      return read.ok() ? Optional.ofNullable(uid(read.stdout())) : Optional.empty();
    } catch (RuntimeException e) {
      return Optional.empty();
    }
  }

  /** The last line of {@code text} as a request user id; null when it is none. */
  static Integer uid(String text) {
    if (text == null || text.isBlank()) {
      return null;
    }
    String[] lines = text.strip().split("\n");
    try {
      int uid = Integer.parseInt(lines[lines.length - 1].strip());
      return uid >= REQUEST_UID_BASE ? uid : null;
    } catch (NumberFormatException e) {
      return null;
    }
  }

  /** The helper that makes the directory: root, the release work volume at {@link #ROOT}. */
  List<String> mkdirArgv(String image, String workKey) {
    return HostRunArgv.render(
        docker.binary(),
        helper(image)
            .volume(volume() + ":" + ROOT)
            .entrypoint("/bin/sh")
            .args("-c", MKDIR, "sh", workKey)
            .build());
  }

  /** The helper that removes the directory. */
  List<String> removeArgv(String image, String workKey) {
    return HostRunArgv.render(
        docker.binary(),
        helper(image)
            .volume(volume() + ":" + ROOT)
            .entrypoint("/bin/sh")
            .args("-c", REMOVE, "sh", workKey)
            .build());
  }

  /**
   * The helper whose one mount makes the bound work volume: docker creates a named volume a mount
   * names with its driver options when it does not exist, labelled as {@link
   * TargetVolumes#ensureWork} labels one.
   */
  List<String> bindArgv(String image, String name, String device, String workKey, int uid) {
    String mount =
        "type=volume,source="
            + name
            + ",target=/v,volume-driver=local,volume-opt=type=none,volume-opt=o=bind,"
            + "volume-opt=device="
            + device
            + ",volume-label="
            + identity.ownerLabel()
            + "="
            + targetId
            + ",volume-label="
            + identity.driverNamespace()
            + TargetVolumes.WORK_KEY_LABEL_SUFFIX
            + "="
            + workKey
            + ",volume-label="
            + identity.driverNamespace()
            + UID_LABEL_SUFFIX
            + "="
            + uid;
    return HostRunArgv.render(
        docker.binary(), helper(image).mount(mount).entrypoint("/bin/true").build());
  }

  private HostRunSpec.Builder helper(String image) {
    return HostRunSpec.removed(image).label(identity.ownerLabel(), targetId);
  }
}
