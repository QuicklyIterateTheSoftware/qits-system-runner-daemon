package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.containers.driver.ContainersDriver;
import eu.wohlben.qits.containers.driver.docker.DockerArgv;
import eu.wohlben.qits.containers.driver.docker.ExecArgv;
import eu.wohlben.qits.containers.driver.docker.HostRunArgv;
import eu.wohlben.qits.containers.driver.spec.HostRunSpec;
import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import eu.wohlben.qits.runner.toolkit.RunnerIdentity;
import eu.wohlben.qits.runner.toolkit.RunnerSettings;
import eu.wohlben.qits.systemrunner.protocol.LoginPresence;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Function;
import org.jboss.logging.Logger;

/**
 * <b>The node's Claude login moves into qits-egress</b> (qits-2665, epic qits-2525). Once it has,
 * the credential volume holds only {@link #placeholder}: every agent container's Claude Code talks
 * to Anthropic through qits-egress, which injects the real login and answers its refreshes, and no
 * real token sits on a volume every lease mounts read-write.
 *
 * <p><b>The hand-over</b> ({@link #handOver}), on every claude login-probe tick:
 *
 * <ol>
 *   <li>{@code .credentials.json} is read off the credential volume by a throwaway container ({@link
 *       #argv}, mode {@code read}) — the probe image, user 1000, the probe's mounts. Missing, or
 *       already the placeholder: nothing to hand over;
 *   <li>a login still valid but due to expire within {@link #MIN_REMAINING} waits (as does one
 *       stating no expiry): Claude Code refreshes — and rotates the refresh token — near expiry, and
 *       a hand-over racing that would hand qits-egress a refresh token that is already spent. One
 *       already expired proceeds: nobody is using it, or they would have refreshed it already, and
 *       the re-read/replace rounds below plus the hash-checked rename cover a Claude Code that
 *       refreshes it during the hand-over; qits-egress itself refreshes an expired access token on
 *       its next check;
 *   <li><b>the guard</b> ({@link #guard}): every container on this docker host that mounts the
 *       credential volume — running <b>or stopped</b> ({@code docker ps -a}) — must run an image
 *       labelled {@value #HOOK_LABEL}{@code =1} <b>and</b> hold a platform trust anchor ({@value
 *       #ANCHORS} non-empty, a {@code BEGIN CERTIFICATE} in it, asked by {@code docker exec}). An
 *       image without the hook talks to Anthropic directly, and so does one with the hook but no
 *       anchor (qits-workspace-oci keeps its hook off then — the outage of 2026-11-26): after the
 *       rewrite either would send only the placeholder and be cut off with a 401. A stopped
 *       container cannot be asked for its anchor, and started later it may have none, so it holds
 *       the hand-over back whatever its image. One container failing, or a listing docker would
 *       not give, holds the hand-over back: an INFO line names them, and the next tick asks again;
 *   <li>{@code PUT …?mode=adopt} with the login. 204 (stored) and 409 (one is held already — the
 *       first adoption wins) both mean qits-egress holds a login; anything else is a WARN and the
 *       file stays as it is. After a 409 the status door is asked too: only {@code held:true} with
 *       {@code usable} not {@code false} goes on — a dead login in qits-egress (expired, its
 *       refresh failed) never costs the volume its live one, a WARN and the file stays;
 *   <li><b>the file is read again</b> right before the rename. When its tokens are no longer the
 *       ones sent (by a SHA-256 of them — Claude Code refreshed meanwhile), the new ones go to
 *       {@code PUT …?mode=replace} and the file is read again, at most {@link #ROUNDS} rounds; a
 *       file that kept changing stays real this tick, with a WARN;
 *   <li>the file is rewritten to the placeholder — a temp file beside it, {@code chmod 600}, a
 *       rename — with the login's scopes, subscription type and tier, and only when the file's
 *       SHA-256 is still the one that last read saw (checked in the same container, just before
 *       the rename). {@code .claude.json} is never touched.
 * </ol>
 *
 * <p><b>The sign-in</b> ({@link #replace}): what {@code claude auth login} wrote into a throwaway
 * volume goes to {@code PUT …?mode=replace}, and only once that answered 204 does the credential
 * volume get the placeholder. A refused PUT fails the sign-in; the real login is never written to
 * the shared volume.
 *
 * <p><b>The login state</b> ({@link #egressPresence}): with the placeholder on the volume, {@code
 * claude auth status} says yes whatever qits-egress holds, so it is {@code GET
 * …/claude-credential} that answers — PRESENT when {@code held} and no {@code lastRefreshError},
 * ABSENT otherwise (the error logged), UNKNOWN when qits-egress could not be asked.
 *
 * <p><b>Nothing of a real login is ever logged</b>: not the file, not a token, not a request body,
 * and of a failed read only the exit code — a {@code cat} that failed may have printed part of the
 * file. The kill switch is {@code QITS_SYSTEM_RUNNER_CLAUDE_HANDOVER} ({@link #enabled}).
 *
 * <p>The container carries no owner label, for {@link ClaudeFirstRun}'s reason — the reconcile
 * removes every owner-labelled container that is not a held lease, and an {@code estate} arriving
 * mid-rename must not kill the write. It is {@code --rm}, under the probe's deadline, and its
 * derived name is removed before each run and at decommission.
 */
final class ClaudeHandOver {

  private static final Logger LOG = Logger.getLogger(ClaudeHandOver.class);

  /** The kill switch's name below the runner's prefix: {@code QITS_SYSTEM_RUNNER_CLAUDE_HANDOVER}. */
  static final String ENV = "CLAUDE_HANDOVER";

  /** What the placeholder's two tokens say; qits-egress answers a 400 to a login carrying it. */
  static final String PLACEHOLDER = "qits-egress-placeholder";

  /** 2100-01-01: Claude Code never refreshes on its own, and no preflight margin ever fires. */
  static final long PLACEHOLDER_EXPIRES_AT = 4102444800000L;

  /** How far ahead a login's {@code expiresAt} must be for the hand-over to take it. */
  static final Duration MIN_REMAINING = Duration.ofHours(2);

  /** How many re-reads a hand-over makes before it leaves a file that keeps changing. */
  static final int ROUNDS = 3;

  /** The image label that says its entrypoint routes Claude Code through qits-egress. */
  static final String HOOK_LABEL = "eu.wohlben.qits.egress-hook";

  /** The platform trust anchor a hooked container needs before its hook turns on. */
  static final String ANCHORS = "/etc/ssl/qits/anchors.pem";

  /** {@code docker exec <c> sh -c <ANCHOR_CHECK>}: exit 0 exactly when the anchor is there. */
  static final String ANCHOR_CHECK =
      "test -s " + ANCHORS + " && grep -q -F -e '-----BEGIN CERTIFICATE-----' " + ANCHORS;

  /** The guard's listing: id, state and names of every container, running or not. */
  static final String PS_FORMAT = "{{.ID}} {{.State}} {{.Names}}";

  /** {@code {{.State}}} of a container whose anchor can be asked. */
  static final String RUNNING = "running";

  static final String READ = "read";
  static final String WRITE = "write";

  /** The script's {@code $0}, for its own error lines. */
  static final String SCRIPT_NAME = "qits-claude-credential";

  /** The variable the {@code write} mode takes the placeholder from — never a real login. */
  static final String CONTENT_ENV = "QITS_CLAUDE_CREDENTIAL";

  /**
   * The SHA-256 the {@code write} mode requires the file to still have before it renames; empty
   * for an unconditional write.
   */
  static final String EXPECT_ENV = "QITS_CLAUDE_CREDENTIAL_SHA256";

  /** The {@code read} mode's exit when there is no file. */
  static final int MISSING_EXIT = 3;

  /** The {@code write} mode's exit when the file is no longer the one {@link #EXPECT_ENV} names. */
  static final int CHANGED_EXIT = 4;

  /**
   * {@code read} prints the file's SHA-256 on a line of its own, then the file; exit {@value
   * #MISSING_EXIT} when there is none. {@code write} puts {@code $QITS_CLAUDE_CREDENTIAL} there
   * through a temp file, {@code chmod 600} and a rename — when {@code
   * $QITS_CLAUDE_CREDENTIAL_SHA256} is set, only while the file still has that SHA-256 (checked
   * after the temp file is written, right before the rename), else exit {@value #CHANGED_EXIT}.
   */
  static final String SCRIPT =
      String.join(
          "\n",
          "set -u",
          "dir=\"${CLAUDE_CONFIG_DIR:?CLAUDE_CONFIG_DIR is not set}\"",
          "f=\"$dir/.credentials.json\"",
          "case \"${1:-}\" in",
          "  " + READ + ")",
          "    [ -e \"$f\" ] || exit " + MISSING_EXIT,
          "    h=$(sha256sum < \"$f\") || exit 1",
          "    printf '%s\\n' \"${h%% *}\"",
          "    exec cat -- \"$f\"",
          "    ;;",
          "  " + WRITE + ")",
          "    mkdir -p \"$dir\" || exit 1",
          "    t=\"$f.qits-egress.$$\"",
          "    umask 077",
          "    printf '%s\\n' \"$" + CONTENT_ENV + "\" > \"$t\" && chmod 600 \"$t\" \\",
          "      || { rm -f \"$t\"; echo \"$0: could not write $t\" >&2; exit 1; }",
          "    if [ -n \"${" + EXPECT_ENV + ":-}\" ]; then",
          "      h=$( [ -e \"$f\" ] && sha256sum < \"$f\" )",
          "      if [ \"${h%% *}\" != \"$" + EXPECT_ENV + "\" ]; then",
          "        rm -f \"$t\"; echo \"$0: $f changed since it was read\" >&2; exit " + CHANGED_EXIT,
          "      fi",
          "    fi",
          "    if mv -f \"$t\" \"$f\"; then exit 0; fi",
          "    rm -f \"$t\"",
          "    echo \"$0: could not write $f\" >&2",
          "    exit 1",
          "    ;;",
          "esac",
          "echo \"$0: no mode\" >&2",
          "exit 2",
          "");

  /** The fields of {@code claudeAiOauth} a PUT carries. */
  static final List<String> FIELDS =
      List.of(
          "accessToken",
          "refreshToken",
          "expiresAt",
          "refreshTokenExpiresAt",
          "scopes",
          "subscriptionType",
          "rateLimitTier");

  /** What a {@code .credentials.json} on a volume is. */
  enum Kind {
    /** No file at all. */
    MISSING,
    /** A file that names no usable login: no {@code claudeAiOauth}, or no access token. */
    EMPTY,
    /** A login of Anthropic's — what the hand-over moves. */
    REAL,
    /** The placeholder: qits-egress holds the login. */
    PLACEHOLDER,
    /** Docker could not read it, or it was not JSON: nothing is decided on it. */
    UNREADABLE
  }

  /**
   * A file as read. <b>Holds a real login's tokens</b>: it has no {@code toString} that prints
   * them, and nothing outside this class looks inside.
   */
  static final class Credential {
    final Kind kind;
    private final JsonObject oauth;

    /** The file's SHA-256 as the read container saw it; null when not read off a volume. */
    private String fileSha256;

    private Credential(Kind kind, JsonObject oauth) {
      this.kind = kind;
      this.oauth = oauth;
    }

    /** A SHA-256 of both tokens: what "the same login" is compared by, never the tokens. */
    String tokens() {
      String access = oauth == null ? null : string(oauth, "accessToken");
      String refresh = oauth == null ? null : string(oauth, "refreshToken");
      return NodeTunnelUpdate.sha256(
          (String.valueOf(access) + "\u0000" + String.valueOf(refresh))
              .getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public String toString() {
      return "Credential[" + kind + "]";
    }
  }

  private final RunnerDocker docker;
  private final TargetVolumes volumes;
  private final TargetNames names;
  private final EgressCredentialDoor door;
  private final Clock clock;

  /**
   * @param docker the probe's docker: every run is under its deadline
   * @param door qits-egress's credential doors, with the runner's own bearer
   * @param clock what a login's {@code expiresAt} is compared against
   */
  ClaudeHandOver(
      RunnerDocker docker,
      TargetVolumes volumes,
      TargetNames names,
      EgressCredentialDoor door,
      Clock clock) {
    this.docker = docker;
    this.volumes = volumes;
    this.names = names;
    this.door = door;
    this.clock = clock;
  }

  /**
   * The kill switch: {@code QITS_SYSTEM_RUNNER_CLAUDE_HANDOVER}, {@code true} when unset or blank.
   * Off, the runner does what it did before qits-2665 — no hand-over, a sign-in writes its login to
   * the credential volume, the login state is {@code claude auth status}'s.
   *
   * @throws RunnerSettings.Invalid when it is neither {@code true} nor {@code false}
   */
  static boolean enabled(RunnerIdentity identity, Function<String, String> env)
      throws RunnerSettings.Invalid {
    String raw = env.apply(identity.env(ENV));
    if (raw == null || raw.isBlank()) {
      return true;
    }
    return switch (raw.strip().toLowerCase(Locale.ROOT)) {
      case "true" -> true;
      case "false" -> false;
      default ->
          throw new RunnerSettings.Invalid(identity.env(ENV) + " must be true or false, not " + raw);
    };
  }

  // --- the hand-over -----------------------------------------------------------------------------

  /**
   * One tick: read, guard, adopt, rewrite — see the class javadoc. Never throws.
   *
   * @return what the credential volume holds afterwards
   */
  synchronized Kind handOver(ContainersDriver driver, String image) {
    String volume = volumes.credential();
    Credential file = read(driver, image, volume);
    switch (file.kind) {
      case PLACEHOLDER -> {
        heal(driver, image, file);
        return Kind.PLACEHOLDER;
      }
      case REAL -> {
        // below
      }
      default -> {
        return file.kind;
      }
    }
    Long expiresAt = number(file.oauth, "expiresAt");
    long nowMillis = clock.instant().toEpochMilli();
    boolean expiringSoon =
        expiresAt != null
            && expiresAt > nowMillis
            && expiresAt <= clock.instant().plus(MIN_REMAINING).toEpochMilli();
    if (expiresAt == null || expiringSoon) {
      LOG.infof(
          "system-runner does not hand the claude login on %s to qits-egress yet: it %s, and"
              + " Claude Code may refresh it meanwhile; the next login probe asks again",
          volume,
          expiresAt == null
              ? "states no expiry"
              : "expires within " + MIN_REMAINING.toHours() + " h");
      return Kind.REAL;
    }
    Optional<String> blocked = guard();
    if (blocked.isPresent()) {
      LOG.infof(
          "system-runner keeps the claude login on %s and does not hand it to qits-egress yet: %s;"
              + " the next login probe asks again",
          volume, blocked.get());
      return Kind.REAL;
    }
    Optional<Integer> adopted = put(EgressCredentialDoor.ADOPT, file, volume);
    if (adopted.isEmpty()) {
      return Kind.REAL;
    }
    if (adopted.get() == 409 && !egressHoldsAUsableLogin(volume)) {
      return Kind.REAL;
    }
    String how = adopted.get() == 204 ? "adopted" : "it held one already";
    Credential sent = file;
    for (int round = 1; round <= ROUNDS; round++) {
      Credential now = read(driver, image, volume);
      if (now.kind == Kind.PLACEHOLDER) {
        // A sign-in finished meanwhile: what qits-egress holds is its, and the volume is done.
        return Kind.PLACEHOLDER;
      }
      if (now.kind != Kind.REAL) {
        LOG.warnf(
            "system-runner handed the claude login on %s to qits-egress (%s), but read the file"
                + " again as %s; it is left as it is",
            volume, how, now.kind);
        return now.kind == Kind.UNREADABLE ? Kind.REAL : now.kind;
      }
      if (!now.tokens().equals(sent.tokens())) {
        // Claude Code refreshed meanwhile: the tokens sent may already be spent.
        LOG.infof(
            "system-runner found the claude login on %s refreshed since it was sent to"
                + " qits-egress; it sends the new one (round %d of %d)",
            volume, round, ROUNDS);
        if (put(EgressCredentialDoor.REPLACE, now, volume).filter(s -> s == 204).isEmpty()) {
          return Kind.REAL;
        }
        sent = now;
        how = "replaced after a refresh";
        continue;
      }
      RunnerDocker.Result written =
          write(driver, image, volume, placeholder(now), now.fileSha256);
      if (written.ok()) {
        LOG.infof(
            "system-runner handed the claude login on %s to qits-egress (%s); the volume holds"
                + " the placeholder",
            volume, how);
        return Kind.PLACEHOLDER;
      }
      if (!written.timedOut() && written.exitCode() == CHANGED_EXIT) {
        continue;
      }
      LOG.warnf(
          "system-runner handed the claude login on %s to qits-egress (%s) but could not write the"
              + " placeholder (exit %d%s): %s",
          volume,
          how,
          written.exitCode(),
          written.timedOut() ? ", timed out" : "",
          LeaseLauncher.brief(written.stderr()));
      return Kind.REAL;
    }
    LOG.warnf(
        "system-runner leaves the real claude login on %s this tick: it changed in each of %d"
            + " rounds between the PUT and the rename",
        volume, ROUNDS);
    return Kind.REAL;
  }

  /**
   * After a 409 to the adoption: whether the login qits-egress already holds is one it can use —
   * its status door answers {@code held:true} and {@code usable} is not {@code false} (a status
   * without {@code usable}, from an older qits-egress, counts as usable). A dead login there (its
   * access token expired, its refresh failed) must never cost the volume its live one: the file
   * stays as it is this tick, with a WARN. Never throws; never logs a body.
   */
  private boolean egressHoldsAUsableLogin(String volume) {
    String why;
    try {
      EgressCredentialDoor.Answer answer = door.get();
      if (answer.status() != 200) {
        why = "its status door answered " + answer.status();
      } else {
        JsonObject status = new JsonObject(answer.body());
        if (!Boolean.TRUE.equals(status.getValue("held"))) {
          why = "its status door says it holds none";
        } else if (Boolean.FALSE.equals(status.getValue("usable"))) {
          why = "its status door says usable:false";
        } else {
          return true;
        }
      }
    } catch (Exception e) {
      why = "its status door could not be asked (" + e.getClass().getSimpleName() + ")";
    }
    LOG.warnf(
        "qits-egress holds a login it cannot use; the live login on %s stays (%s); the next login"
            + " probe asks again",
        volume, why);
    return false;
  }

  /**
   * {@code PUT …?mode=<mode>} with {@code login}: the status when it is one a hand-over goes on
   * with (adopt: 204 or 409; replace: 204), else empty after a WARN. Never throws.
   */
  private Optional<Integer> put(String mode, Credential login, String volume) {
    int status;
    try {
      status = door.put(mode, body(login)).status();
    } catch (Exception e) {
      LOG.warnf(
          "system-runner could not hand the claude login on %s to qits-egress (%s): %s",
          volume, mode, e.getMessage());
      return Optional.empty();
    }
    boolean held = status == 204 || (status == 409 && EgressCredentialDoor.ADOPT.equals(mode));
    if (!held) {
      LOG.warnf(
          "system-runner could not hand the claude login on %s to qits-egress (%s): it answered"
              + " %d; the file stays as it is",
          volume, mode, status);
      return Optional.empty();
    }
    return Optional.of(status);
  }

  /**
   * A placeholder Claude Code has since written over — its blanked access token after a refresh
   * that failed, say — is put back whole. Nothing real is on the volume, so no guard applies.
   */
  private void heal(ContainersDriver driver, String image, Credential file) {
    if (canonical(file.oauth)) {
      return;
    }
    RunnerDocker.Result written =
        write(driver, image, volumes.credential(), placeholder(file), file.fileSha256);
    if (written.ok()) {
      LOG.infof("system-runner put the claude placeholder on %s back whole", volumes.credential());
    } else {
      LOG.warnf(
          "system-runner could not put the claude placeholder on %s back whole (exit %d): %s",
          volumes.credential(), written.exitCode(), LeaseLauncher.brief(written.stderr()));
    }
  }

  /**
   * Why the hand-over may not happen now, or empty when every container mounting the credential
   * volume — running or stopped — runs a hooked image and, running, holds a trust anchor. A
   * stopped container blocks whatever its image: its anchor cannot be asked. A docker call that
   * fails is a reason too: the guard passes only on what it saw.
   */
  Optional<String> guard() {
    String volume = volumes.credential();
    RunnerDocker.Result listed =
        docker.run(DockerArgv.ps(docker.binary(), true, List.of("volume=" + volume), PS_FORMAT));
    if (!listed.ok() || listed.stdoutTruncated()) {
      return Optional.of(
          "docker would not list the containers mounting " + volume + " (exit "
              + listed.exitCode() + "): " + LeaseLauncher.brief(listed.stderr()));
    }
    List<String> unhooked = new ArrayList<>();
    List<String> stopped = new ArrayList<>();
    List<String> unanchored = new ArrayList<>();
    for (String line : listed.stdout().split("\n")) {
      String row = line.strip();
      if (row.isEmpty()) {
        continue;
      }
      String[] parts = row.split(" ", 3);
      String id = parts[0];
      String state = parts.length > 1 ? parts[1] : "";
      String name = parts.length > 2 && !parts[2].isBlank() ? parts[2].strip() : id;
      if (!hooked(id)) {
        unhooked.add(name + (RUNNING.equals(state) ? "" : " (" + state + ")"));
      } else if (!RUNNING.equals(state)) {
        stopped.add(name + " (" + (state.isEmpty() ? "not running" : state) + ")");
      } else if (!anchored(id)) {
        unanchored.add(name);
      }
    }
    List<String> reasons = new ArrayList<>();
    if (!unhooked.isEmpty()) {
      reasons.add("without an image labelled " + HOOK_LABEL + "=1: " + String.join(", ", unhooked));
    }
    if (!stopped.isEmpty()) {
      reasons.add(
          "not running, so their trust anchor cannot be checked (start or remove them): "
              + String.join(", ", stopped));
    }
    if (!unanchored.isEmpty()) {
      reasons.add(
          "running without a platform trust anchor in " + ANCHORS + ": "
              + String.join(", ", unanchored));
    }
    return reasons.isEmpty() ? Optional.empty() : Optional.of(String.join("; ", reasons));
  }

  /**
   * Whether the container's own image — by the id it was created from, never a tag that may have
   * moved since — carries {@value #HOOK_LABEL}{@code =1}.
   */
  private boolean hooked(String id) {
    try {
      RunnerDocker.Result image =
          docker.run(DockerArgv.inspectTypeContainerFormat(docker.binary(), id, "{{.Image}}"));
      String imageId = image.ok() ? image.stdout().strip() : "";
      if (imageId.isEmpty()) {
        return false;
      }
      RunnerDocker.Result label =
          docker.run(
              DockerArgv.imageInspectFormat(
                  docker.binary(), imageId, "{{index .Config.Labels \"" + HOOK_LABEL + "\"}}"));
      return label.ok() && "1".equals(label.stdout().strip());
    } catch (IllegalArgumentException refused) {
      return false;
    }
  }

  /** Whether {@value #ANCHORS} in the running container is non-empty and holds a certificate. */
  private boolean anchored(String id) {
    try {
      return docker.run(ExecArgv.exec(docker.binary(), id, List.of("sh", "-c", ANCHOR_CHECK))).ok();
    } catch (IllegalArgumentException refused) {
      return false;
    }
  }

  // --- the sign-in -------------------------------------------------------------------------------

  /**
   * A fresh sign-in's login, read off {@code home} (the throwaway volume its {@code auth login}
   * wrote into), stored with {@code PUT …?mode=replace}, and only then the placeholder written to
   * the credential volume. Never throws.
   *
   * @return empty on success, else why the sign-in failed
   */
  synchronized Optional<String> replace(ContainersDriver driver, String image, String home) {
    Credential login = read(driver, image, home);
    if (login.kind != Kind.REAL) {
      return Optional.of(
          "the claude login left no credential to hand to qits-egress ("
              + login.kind.name().toLowerCase(Locale.ROOT) + ")");
    }
    int status;
    try {
      status = door.put(EgressCredentialDoor.REPLACE, body(login)).status();
    } catch (Exception e) {
      return Optional.of("could not hand the new claude login to qits-egress: " + e.getMessage());
    }
    if (status != 204) {
      return Optional.of("qits-egress refused the new claude login: it answered " + status);
    }
    RunnerDocker.Result written =
        write(driver, image, volumes.credential(), placeholder(login), null);
    if (!written.ok()) {
      return Optional.of(
          "qits-egress holds the new claude login, but the placeholder could not be written to "
              + volumes.credential() + " (exit " + written.exitCode() + "): "
              + LeaseLauncher.brief(written.stderr()));
    }
    LOG.infof(
        "system-runner handed a new claude login to qits-egress; %s holds the placeholder",
        volumes.credential());
    return Optional.empty();
  }

  // --- the login state ---------------------------------------------------------------------------

  /** What the credential volume holds now; the sign-in's first question. */
  synchronized Kind onVolume(ContainersDriver driver, String image) {
    return read(driver, image, volumes.credential()).kind;
  }

  /**
   * Claude's login while the volume holds the placeholder: qits-egress's {@code held} and {@code
   * lastRefreshError}. Never throws.
   */
  LoginPresence egressPresence() {
    EgressCredentialDoor.Answer answer;
    try {
      answer = door.get();
    } catch (Exception e) {
      LOG.warnf("system-runner could not ask qits-egress for the claude login: %s", e.getMessage());
      return LoginPresence.UNKNOWN;
    }
    return presence(answer);
  }

  /** {@code GET …/claude-credential}'s answer, read as Claude's login. */
  static LoginPresence presence(EgressCredentialDoor.Answer answer) {
    if (answer.status() != 200) {
      LOG.warnf(
          "system-runner asked qits-egress for the claude login and got %d", answer.status());
      return LoginPresence.UNKNOWN;
    }
    JsonObject status;
    try {
      status = new JsonObject(answer.body());
    } catch (RuntimeException e) {
      LOG.warnf("system-runner could not read qits-egress's claude login state");
      return LoginPresence.UNKNOWN;
    }
    if (!Boolean.TRUE.equals(status.getValue("held"))) {
      LOG.infof("qits-egress holds no claude login: claude reads ABSENT");
      return LoginPresence.ABSENT;
    }
    Object error = status.getValue("lastRefreshError");
    if (error instanceof String text && !text.isBlank()) {
      LOG.warnf(
          "qits-egress holds the claude login but its last refresh failed, so claude reads ABSENT:"
              + " %s",
          LeaseLauncher.brief(text));
      return LoginPresence.ABSENT;
    }
    return LoginPresence.PRESENT;
  }

  // --- the file ----------------------------------------------------------------------------------

  /** The file on {@code volume}. Never throws; never logs what it read. */
  Credential read(ContainersDriver driver, String image, String volume) {
    driver.remove(names.claudeCredential(), docker.deadline());
    RunnerDocker.Result read;
    try {
      read = docker.run(argv(image, volume, READ, null, null));
    } catch (RuntimeException e) {
      LOG.warnf("system-runner could not read the claude login on %s", volume);
      return new Credential(Kind.UNREADABLE, null);
    }
    if (!read.timedOut() && read.exitCode() == MISSING_EXIT) {
      return new Credential(Kind.MISSING, null);
    }
    if (!read.ok() || read.stdoutTruncated()) {
      // Only the exit code: what the run printed may be part of the file.
      LOG.warnf(
          "system-runner could not read the claude login on %s (exit %d%s)",
          volume, read.exitCode(), read.timedOut() ? ", timed out" : "");
      return new Credential(Kind.UNREADABLE, null);
    }
    String out = read.stdout();
    int newline = out.indexOf('\n');
    String sha = newline < 0 ? "" : out.substring(0, newline).strip();
    if (!sha.matches("[0-9a-f]{64}")) {
      LOG.warnf("system-runner could not read the claude login on %s (no digest)", volume);
      return new Credential(Kind.UNREADABLE, null);
    }
    Credential file = parse(out.substring(newline + 1));
    file.fileSha256 = sha;
    return file;
  }

  /** {@code .credentials.json}'s text, classified. Never throws; never logs it. */
  static Credential parse(String text) {
    JsonObject file;
    try {
      file = new JsonObject(text == null ? "" : text.strip());
    } catch (RuntimeException notJson) {
      // Never the exception's message: a parser may quote the input.
      LOG.warnf("system-runner found a claude credential file that is not a JSON object");
      return new Credential(Kind.UNREADABLE, null);
    }
    Object value = file.getValue("claudeAiOauth");
    if (!(value instanceof JsonObject oauth)) {
      return new Credential(Kind.EMPTY, null);
    }
    String access = string(oauth, "accessToken");
    String refresh = string(oauth, "refreshToken");
    if (PLACEHOLDER.equals(access) || PLACEHOLDER.equals(refresh)) {
      return new Credential(Kind.PLACEHOLDER, oauth);
    }
    if (access == null || access.isBlank()) {
      return new Credential(Kind.EMPTY, oauth);
    }
    return new Credential(Kind.REAL, oauth);
  }

  /** The PUT's body: {@link #FIELDS} of the login, those it has. Carries tokens; never logged. */
  static String body(Credential login) {
    JsonObject body = new JsonObject();
    for (String field : FIELDS) {
      if (login.oauth.containsKey(field)) {
        body.put(field, login.oauth.getValue(field));
      }
    }
    return body.encode();
  }

  /**
   * The placeholder file for {@code from}: both tokens {@value #PLACEHOLDER}, both expiries
   * 2100-01-01, and the scopes, subscription type and tier copied — Remote Control checks the
   * scopes locally. Holds no secret.
   */
  static String placeholder(Credential from) {
    JsonObject oauth = new JsonObject();
    oauth.put("accessToken", PLACEHOLDER);
    oauth.put("refreshToken", PLACEHOLDER);
    oauth.put("expiresAt", PLACEHOLDER_EXPIRES_AT);
    oauth.put("refreshTokenExpiresAt", PLACEHOLDER_EXPIRES_AT);
    Object scopes = from.oauth == null ? null : from.oauth.getValue("scopes");
    oauth.put("scopes", scopes instanceof JsonArray list ? onlyStrings(list) : new JsonArray());
    for (String copied : List.of("subscriptionType", "rateLimitTier")) {
      String value = from.oauth == null ? null : string(from.oauth, copied);
      if (value != null) {
        oauth.put(copied, value);
      }
    }
    return new JsonObject().put("claudeAiOauth", oauth).encode();
  }

  /** Whether {@code oauth} is the placeholder exactly as {@link #placeholder} writes it. */
  private static boolean canonical(JsonObject oauth) {
    return PLACEHOLDER.equals(string(oauth, "accessToken"))
        && PLACEHOLDER.equals(string(oauth, "refreshToken"))
        && Long.valueOf(PLACEHOLDER_EXPIRES_AT).equals(number(oauth, "expiresAt"))
        && Long.valueOf(PLACEHOLDER_EXPIRES_AT).equals(number(oauth, "refreshTokenExpiresAt"));
  }

  private static JsonArray onlyStrings(JsonArray list) {
    JsonArray out = new JsonArray();
    for (Object scope : list) {
      if (scope instanceof String s) {
        out.add(s);
      }
    }
    return out;
  }

  private static String string(JsonObject object, String key) {
    return object.getValue(key) instanceof String s ? s : null;
  }

  private static Long number(JsonObject object, String key) {
    return object.getValue(key) instanceof Number n ? n.longValue() : null;
  }

  private RunnerDocker.Result write(
      ContainersDriver driver, String image, String volume, String content, String expectSha256) {
    driver.remove(names.claudeCredential(), docker.deadline());
    try {
      return docker.run(argv(image, volume, WRITE, content, expectSha256));
    } catch (RuntimeException e) {
      return new RunnerDocker.Result(-1, "", String.valueOf(e.getMessage()), false, false);
    }
  }

  /**
   * {@code docker run --rm --name <claude-credential> --user 1000 --entrypoint bash -v
   * <volume>:/claude-home -e HOME=/claude-home -e CLAUDE_CONFIG_DIR=/claude-home/.claude [-e
   * QITS_CLAUDE_CREDENTIAL=<placeholder> [-e QITS_CLAUDE_CREDENTIAL_SHA256=<sha>]] <image> -c
   * <SCRIPT> qits-claude-credential <mode>}. Only the placeholder is ever passed in: a real login
   * is read out, never written in, and the SHA-256 is of a file, not a token.
   */
  List<String> argv(
      String image, String volume, String mode, String content, String expectSha256) {
    HostRunSpec.Builder run =
        HostRunSpec.removed(image)
            .name(names.claudeCredential())
            .user(LoginProbe.USER)
            .entrypoint("bash")
            .volume(volume + ":" + LoginProbe.CLAUDE_HOME)
            .env("HOME", LoginProbe.CLAUDE_HOME)
            .env("CLAUDE_CONFIG_DIR", LoginProbe.CLAUDE_CONFIG_DIR);
    if (content != null) {
      run.env(CONTENT_ENV, content);
    }
    if (expectSha256 != null) {
      run.env(EXPECT_ENV, expectSha256);
    }
    return HostRunArgv.render(
        docker.binary(), run.args("-c", SCRIPT, SCRIPT_NAME, mode).build());
  }
}
