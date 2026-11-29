package eu.wohlben.qits.systemrunner;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** qits-egress's credential doors as a suite scripts them: every PUT recorded, each answer set. */
final class FakeEgressDoor implements EgressCredentialDoor {

  /** One PUT: its mode and body. */
  record Put(String mode, String body) {}

  final List<Put> puts = Collections.synchronizedList(new ArrayList<>());
  volatile int putStatus = 204;
  volatile Exception putFails;
  volatile int getStatus = 200;
  volatile String getBody = held(null);
  volatile int gets;

  /** {@code GET}'s body: held, with {@code lastRefreshError} (null for none). */
  static String held(String error) {
    return "{\"held\":true,\"expiresAt\":\"2026-12-01T00:00:00Z\",\"scopes\":[\"user:inference\"],"
        + "\"subscriptionType\":\"max\",\"rateLimitTier\":\"default_claude_max_20x\","
        + "\"source\":\"hand-over r1\",\"lastRefreshAt\":null,\"lastRefreshError\":"
        + (error == null ? "null" : "\"" + error + "\"")
        + "}";
  }

  static final String NOT_HELD =
      "{\"held\":false,\"expiresAt\":null,\"scopes\":null,\"lastRefreshError\":null}";

  /** Run on each PUT, before it answers: a suite's way to change the file meanwhile. */
  volatile ThrowingRunnable onPut = () -> {};

  interface ThrowingRunnable {
    void run() throws Exception;
  }

  @Override
  public Answer put(String mode, String body) throws Exception {
    puts.add(new Put(mode, body));
    onPut.run();
    if (putFails != null) {
      throw putFails;
    }
    return new Answer(putStatus, "");
  }

  @Override
  public Answer get() {
    gets++;
    return new Answer(getStatus, getBody);
  }
}
