package eu.wohlben.qits.systemrunner.protocol;

import java.util.List;
import java.util.UUID;

/**
 * Runner → qits-system: the one answer to an {@link Exec} (qits-3601).
 *
 * @param requestId the {@link Exec#requestId()} this answers
 * @param status how it ended; anything but {@code OK} carries {@code detail}
 * @param detail one line for a person, or null
 * @param text {@link ExecOp#LOG_PAGE}: the page, whole lines, secrets redacted; else empty
 * @param offset {@link ExecOp#LOG_PAGE}: the byte offset the next page starts at; else null
 * @param more {@link ExecOp#LOG_PAGE}: the log holds more past {@code offset} already
 * @param execs {@link ExecOp#STATES}: every command the container knows; {@link ExecOp#START} and
 *     {@link ExecOp#CANCEL}: that command alone; else empty
 */
public record ExecResult(
    UUID requestId,
    DockerStatus status,
    String detail,
    String text,
    Long offset,
    boolean more,
    List<ExecReport> execs)
    implements SystemRunnerMessage {

  public ExecResult {
    if (requestId == null) {
      throw new IllegalArgumentException("an exec result has no requestId");
    }
    if (status == null) {
      throw new IllegalArgumentException("an exec result has no status");
    }
    text = text == null ? "" : text;
    execs = execs == null ? List.of() : List.copyOf(execs);
  }

  /** A non-OK answer: {@code detail} alone. */
  public static ExecResult of(UUID requestId, DockerStatus status, String detail) {
    return new ExecResult(requestId, status, detail, "", null, false, List.of());
  }
}
