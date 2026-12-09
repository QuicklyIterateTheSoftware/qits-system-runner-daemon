package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.runner.toolkit.testing.FakeDocker;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Makes {@link FakeDocker} append each call's record with one {@code write(2)} (qits-3545).
 *
 * <p><b>Why.</b> The fake appends a record with {@code printf '%s' "$record" >> calls.log}. Under
 * bash, which line-buffers its standard output, a record whose arguments hold newlines — the
 * first-run script, a step wrapper — goes out in one write per line. A docker call made at the same
 * time on another thread then lands between two of them: the reader sees one record holding both
 * calls' arguments and loses the second call. {@code EstateReconcileTest} failed so, a first-run
 * {@code run --rm} merged with a lease's {@code inspect} read as the lease's own run.
 *
 * <p><b>The fix</b>: the record is written to a file of its own first, then appended by one {@code
 * cat}, whose single write of a record this size is atomic under {@code O_APPEND}. A bridge in the
 * suite until qits-runner-toolkit's {@code FakeDocker} writes its records so; it fails loudly when
 * the fake's script no longer holds the line it replaces.
 */
final class OneWriteRecords {

  static final String APPEND = "printf '%s' \"$record\" >> \"$dir/calls.log\"";

  static final String ONE_WRITE =
      "printf '%s' \"$record\" > \"$dir/.record.$$\"; cat \"$dir/.record.$$\" >> \"$dir/calls.log\";"
          + " rm -f \"$dir/.record.$$\"";

  private OneWriteRecords() {}

  /** {@code docker}, its script rewritten to append each record with one write. */
  static FakeDocker of(FakeDocker docker) throws IOException {
    Path script = Path.of(docker.binary());
    String text = Files.readString(script, StandardCharsets.UTF_8);
    if (!text.contains(APPEND)) {
      throw new IllegalStateException(
          "FakeDocker no longer appends its records with `" + APPEND + "`: drop OneWriteRecords"
              + " if it writes them with one write now, else adapt it");
    }
    Files.writeString(script, text.replace(APPEND, ONE_WRITE), StandardCharsets.UTF_8);
    return docker;
  }
}
