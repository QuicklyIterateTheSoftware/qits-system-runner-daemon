package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.runner.toolkit.RunnerIdentity;
import java.nio.file.Path;
import java.util.Optional;
import java.util.function.Function;

/**
 * Where {@link KernelLog} reads the node's kernel log from (qits-3206), parsed by {@link Main}
 * beside {@link CgroupSettings} from the same environment:
 *
 * <ul>
 *   <li>{@code QITS_SYSTEM_RUNNER_KMSG}: the device, {@value #DEFAULT_DEVICE} when unset — where
 *       the toolkit hands it to the runner's container ({@code --device /dev/kmsg:/dev/kmsg:r}) on
 *       a node that has it. Set and empty switches the reader off;
 *   <li>{@code uptime} and {@code bootId}: the kernel's uptime and this boot's id, {@value
 *       #DEFAULT_UPTIME} and {@value #DEFAULT_BOOT_ID}, with no variable of their own — another
 *       pair only for a suite.
 * </ul>
 *
 * <p>Nothing is validated: a device that is not there is one INFO line from the reader and the
 * runner without kernel records, never a refusal to start.
 */
record KernelLogSettings(Optional<Path> device, Path uptime, Path bootId) {

  static final String KMSG = "KMSG";

  static final String DEFAULT_DEVICE = "/dev/kmsg";
  static final String DEFAULT_UPTIME = "/proc/uptime";
  static final String DEFAULT_BOOT_ID = "/proc/sys/kernel/random/boot_id";

  static final KernelLogSettings DEFAULTS =
      new KernelLogSettings(
          Optional.of(Path.of(DEFAULT_DEVICE)), Path.of(DEFAULT_UPTIME), Path.of(DEFAULT_BOOT_ID));

  /** No kernel log: what every constructor but {@link Main}'s hands the domain. */
  static final KernelLogSettings OFF =
      new KernelLogSettings(Optional.empty(), Path.of(DEFAULT_UPTIME), Path.of(DEFAULT_BOOT_ID));

  /** {@code …_KMSG} out of {@code env}: unset is the default, set and blank is off. */
  static KernelLogSettings parse(RunnerIdentity identity, Function<String, String> env) {
    String raw = env.apply(identity.env(KMSG));
    if (raw == null) {
      return DEFAULTS;
    }
    return raw.isBlank()
        ? OFF
        : new KernelLogSettings(
            Optional.of(Path.of(raw.strip())), Path.of(DEFAULT_UPTIME), Path.of(DEFAULT_BOOT_ID));
  }
}
