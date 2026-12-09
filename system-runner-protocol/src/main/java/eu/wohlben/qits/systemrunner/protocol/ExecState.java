package eu.wohlben.qits.systemrunner.protocol;

/** Where one command in a lease is (qits-3601). */
public enum ExecState {
  /** It runs. */
  RUNNING,
  /** It ended on its own; the exit code says how. */
  EXITED,
  /** It ended without an exit record: its shell was killed, or the container restarted. */
  FAILED,
  /** It was cancelled. */
  CANCELLED
}
