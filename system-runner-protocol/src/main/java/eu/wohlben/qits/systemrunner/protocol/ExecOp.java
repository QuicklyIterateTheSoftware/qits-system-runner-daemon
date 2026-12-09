package eu.wohlben.qits.systemrunner.protocol;

/** What an {@link Exec} asks of a running lease (qits-3601). */
public enum ExecOp {
  /** Start one command in the background and answer at once. */
  START,
  /** Answer the state of every command the lease's container knows. */
  STATES,
  /** Answer one page of a command's log, from a byte offset. */
  LOG_PAGE,
  /** Stop a command: TERM to its process group, then KILL after a grace. */
  CANCEL
}
