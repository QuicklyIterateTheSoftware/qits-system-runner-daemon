package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;

import eu.wohlben.qits.pact.consumer.ConsumerPact;
import eu.wohlben.qits.pact.consumer.GoldenInteraction;
import eu.wohlben.qits.pact.consumer.GoldenMasters;
import eu.wohlben.qits.pact.consumer.Trigger;
import eu.wohlben.qits.systemrunner.protocol.LoginPresence;
import org.junit.jupiter.api.Test;

/**
 * <b>What the runner asks qits-egress</b> (qits-2665): the hand-over's {@code PUT
 * …/claude-credential?mode=adopt} — 204 when nothing is held, 409 when a login is — and the login
 * state's {@code GET …/claude-credential}, each through {@link EgressCredentialDoor#http} and the
 * reading {@link ClaudeHandOver} gives it. qits-egress records no {@code mode=replace} (a sign-in's
 * PUT) yet, so that call has no row. Writes {@code
 * pacts/qits-system-runner-daemon_qits-egress-service.json} under {@code -Dgolden.update=true}.
 */
class EgressCredentialPactTest {

  static final String CONSUMER = "qits-system-runner-daemon";

  static final GoldenMasters EGRESS = GoldenMasters.of("qits-egress-service", "qits-egress");

  static final String HELD = "a claude credential is held";
  static final String NOT_HELD = "no claude credential is held";

  /** The claude login probe's tick, which hands the login over and reads its state. */
  static final Trigger PROBE = Trigger.schedule("claude login probe");

  static final GoldenInteraction ADOPT_HELD =
      GoldenInteraction.of(PROBE, HELD, "putClaudeCredential")
          .header("Authorization", "{authorization}");

  static final GoldenInteraction ADOPT_STORED =
      GoldenInteraction.of(PROBE, NOT_HELD, "putClaudeCredential")
          .header("Authorization", "{authorization}");

  static final GoldenInteraction STATE_HELD =
      GoldenInteraction.of(PROBE, HELD, "getClaudeCredential")
          .header("Authorization", "{authorization}")
          .consumes("held", "lastRefreshError");

  static final GoldenInteraction STATE_NOT_HELD =
      GoldenInteraction.of(PROBE, NOT_HELD, "getClaudeCredential")
          .header("Authorization", "{authorization}")
          .consumes("held", "lastRefreshError");

  static final ConsumerPact PACT =
      ConsumerPact.of(CONSUMER, EGRESS, ADOPT_HELD, ADOPT_STORED, STATE_HELD, STATE_NOT_HELD);

  @Test
  void anAdoptionWhileOneIsHeldIsAConflict() {
    PACT.run(ADOPT_HELD, (url, recorded) -> assertEquals(409, adopt(url, recorded)));
  }

  @Test
  void anAdoptionWhileNoneIsHeldIsStored() {
    PACT.run(ADOPT_STORED, (url, recorded) -> assertEquals(204, adopt(url, recorded)));
  }

  @Test
  void aHeldLoginWithNoRefreshErrorReadsPresent() {
    PACT.run(
        STATE_HELD,
        (url, recorded) ->
            assertEquals(
                LoginPresence.PRESENT, ClaudeHandOver.presence(door(url, recorded).get())));
  }

  @Test
  void noHeldLoginReadsAbsent() {
    PACT.run(
        STATE_NOT_HELD,
        (url, recorded) ->
            assertEquals(
                LoginPresence.ABSENT, ClaudeHandOver.presence(door(url, recorded).get())));
  }

  @Test
  void theCommittedPactIsWhatTheRowsWrite() {
    PACT.compareOrWritePactFile();
  }

  @Test
  void everyInteractionCarriesBothReferences() {
    PACT.assertEveryInteractionCarriesBothReferences();
    assertEquals(4, PACT.recorded().size(), "all four rows recorded: " + PACT.unrecorded());
  }

  /**
   * The hand-over's PUT: a {@code .credentials.json} holding the recorded login, read and turned
   * into the body exactly as a probe tick does.
   */
  private static int adopt(String url, GoldenMasters.Operation recorded) throws Exception {
    ClaudeHandOver.Credential login =
        ClaudeHandOver.parse("{\"claudeAiOauth\":" + recorded.body() + "}");
    assertEquals(ClaudeHandOver.Kind.REAL, login.kind);
    return door(url, recorded)
        .put(EgressCredentialDoor.ADOPT, ClaudeHandOver.body(login))
        .status();
  }

  /** The production doors at the mock server, with the state's bearer. */
  private static EgressCredentialDoor door(String url, GoldenMasters.Operation recorded) {
    String bearer = recorded.params().get("authorization").replaceFirst("^Bearer ", "");
    return EgressCredentialDoor.http(url + "/egress", () -> bearer);
  }
}
