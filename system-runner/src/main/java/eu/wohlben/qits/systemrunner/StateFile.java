package eu.wohlben.qits.systemrunner;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Optional;

/**
 * One small text file in the runner's state directory that a node reader keeps its place in
 * (qits-3206: {@link ContainerEvents}'s last event time, {@link KernelLog}'s boot id and sequence
 * number), so a restarted runner — every self-update is one — resumes where it stopped rather than
 * shipping a record twice or losing what happened while it was down.
 *
 * <p>Written as {@link NodeVolumeRecord} and the mirror's resets are: a temp file beside it moved
 * over it, so a runner killed mid-write leaves the old file or the new one, never half of one.
 * Neither method throws: a place that cannot be kept costs a duplicate or a gap after a restart,
 * never the reader.
 */
final class StateFile {

  private final Path file;

  StateFile(Path file) {
    this.file = file;
  }

  Path path() {
    return file;
  }

  /** The file's text, stripped; empty when it is absent or unreadable. */
  Optional<String> read() {
    try {
      return Optional.of(Files.readString(file, StandardCharsets.UTF_8).strip());
    } catch (IOException | RuntimeException e) {
      return Optional.empty();
    }
  }

  /** Replace the file with {@code text}; the failure's reason, or empty when it was written. */
  Optional<String> write(String text) {
    Path temp = file.resolveSibling(file.getFileName() + ".tmp");
    try {
      Files.writeString(temp, text + "\n", StandardCharsets.UTF_8);
      Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      return Optional.empty();
    } catch (IOException | RuntimeException e) {
      try {
        Files.deleteIfExists(temp);
      } catch (IOException | RuntimeException ignored) {
        // the next write replaces it anyway
      }
      return Optional.of(String.valueOf(e.getMessage()));
    }
  }
}
