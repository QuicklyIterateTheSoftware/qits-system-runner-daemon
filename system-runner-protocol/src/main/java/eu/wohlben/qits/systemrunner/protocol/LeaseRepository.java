package eu.wohlben.qits.systemrunner.protocol;

import java.util.regex.Pattern;

/**
 * The repository a RELEASE lease is for (qits-3545): its project's id and its name, the two
 * segments the node git mirror keeps it under, {@code <projectId>/<name>.git}. qits-system checks
 * that {@code projectId} is the lease's own project before it sends one.
 *
 * <p>The runner mounts that repository's object store read-only into the lease from the mirror's
 * state volume, at {@link #objectsPath()}, when the mirror holds it ({@link
 * SystemRunnerProtocol#NODE_GIT_DIR}). Both segments become a path, so each must be one plain path
 * segment, the mirror's own rule ({@link #SEGMENT}), and the name carries no {@code .git}.
 *
 * @param projectId the id of the lease's project
 * @param name the repository's name in that project
 */
public record LeaseRepository(String projectId, String name) {

  /**
   * One path segment, as qits-mirror-node-daemon's {@code Repo} accepts it: letters, digits,
   * {@code . _ -}, never leading with a dot, so never {@code .} or {@code ..}.
   */
  public static final Pattern SEGMENT = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9._-]{0,199}");

  public LeaseRepository {
    if (projectId == null || !SEGMENT.matcher(projectId).matches()) {
      throw new IllegalArgumentException("not a project id a repository can be kept under: " + projectId);
    }
    if (name == null || !SEGMENT.matcher(name).matches() || name.endsWith(".git")) {
      throw new IllegalArgumentException("not a repository name: " + name);
    }
  }

  /** The repository's object store in the mirror's state volume: {@code <projectId>/<name>.git/objects}. */
  public String objectsSubpath() {
    return projectId + "/" + name + ".git/objects";
  }

  /**
   * Where a lease sees that object store: {@code /qits-node-git/<projectId>/<name>.git/objects}.
   * The same path in the request's own lease and in the target's preparer, which mounts the whole
   * mirror at {@link SystemRunnerProtocol#NODE_GIT_DIR}, so an {@code objects/info/alternates} line
   * naming it holds in both.
   */
  public String objectsPath() {
    return SystemRunnerProtocol.NODE_GIT_DIR + "/" + objectsSubpath();
  }
}
