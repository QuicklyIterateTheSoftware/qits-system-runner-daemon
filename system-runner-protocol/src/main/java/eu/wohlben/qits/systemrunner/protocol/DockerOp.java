package eu.wohlben.qits.systemrunner.protocol;

/**
 * What one {@link Docker} frame asks of the target's docker, spelled on the wire as the constant's
 * name. Every op is about the runner's own resources only — a container or volume carrying {@code
 * qits.system.runner=<targetId>}, or a volume such a container mounts — and one docker command
 * each; an op this version does not know is
 * a refused frame, never a guess.
 */
public enum DockerOp {
  /** {@code docker ps -a}, filtered by the owner label. */
  LIST_CONTAINERS,
  /** {@code docker inspect} of one container. */
  INSPECT_CONTAINER,
  /** {@code docker logs --tail <n> [--since <s>]} of one container, its secrets redacted. */
  LOGS,
  /** {@code docker exec} in one container, no TTY and no stdin, its secrets redacted. */
  EXEC,
  /** {@code docker stop -t 10} of one container. */
  STOP,
  /** {@code docker rm -f} of one container. */
  REMOVE,
  /**
   * {@code docker volume ls}, filtered by the owner label, plus the volumes a container carrying it
   * mounts; each row's {@code ownedBy} says which ({@code label} or {@code mount}).
   */
  LIST_VOLUMES,
  /** {@code docker volume inspect} of one volume, labelled or mounted by an owned container. */
  INSPECT_VOLUME,
  /**
   * One page of a container's log, for reading it whole (qits-3372): {@code docker logs
   * --timestamps --since <since>} (since {@code 0} when none is given), its secrets redacted, its
   * head kept up to the runner's cap and cut back to whole lines. Each line starts with docker's
   * RFC 3339 timestamp with nanoseconds. {@code truncated} means more follows: ask again with the
   * last line's timestamp as {@code since} and drop the lines already read — docker's {@code
   * --since} includes that instant. Only the container's stdout: a RELEASE step's shell writes its
   * stderr there too. {@code tail} is ignored.
   */
  LOG_PAGE;

  /** Whether the op names one container or volume, so {@link Docker#name()} is required. */
  public boolean named() {
    return this != LIST_CONTAINERS && this != LIST_VOLUMES;
  }
}
