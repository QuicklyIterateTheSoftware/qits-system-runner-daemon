package eu.wohlben.qits.systemrunner.protocol;

/**
 * One command's state in an {@link ExecResult} (qits-3601).
 *
 * @param execId the command's id
 * @param state where it is
 * @param exitCode its exit code once {@link ExecState#EXITED}, else null
 * @param oomKilled once it ended: whether the kernel's OOM killer took a process of the lease while
 *     it ran and it ended with 137; else null
 * @param detail one line for a person, or null
 */
public record ExecReport(
    String execId, ExecState state, Integer exitCode, Boolean oomKilled, String detail) {

  public ExecReport {
    if (execId == null || execId.isBlank()) {
      throw new IllegalArgumentException("an exec report names no exec");
    }
    if (state == null) {
      throw new IllegalArgumentException("an exec report has no state");
    }
  }
}
