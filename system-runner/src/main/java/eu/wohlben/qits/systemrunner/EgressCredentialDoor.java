package eu.wohlben.qits.systemrunner;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.function.Supplier;

/**
 * <b>qits-egress's two Claude credential doors</b> (qits-2665), as the runner calls them with its
 * own bearer (role {@code qits:target-runner}):
 *
 * <ul>
 *   <li>{@code PUT <egress>/api/claude-credential?mode=adopt|replace}, the body the {@code
 *       claudeAiOauth} object of a real login: adopt answers 204 (stored) or 409 (one is held
 *       already), replace 204;
 *   <li>{@code GET <egress>/api/claude-credential}: {@code {held, expiresAt, …, lastRefreshError}},
 *       never a token.
 * </ul>
 *
 * <p>The seam {@link ClaudeHandOver}'s suite scripts; {@link #http} is the production one, which
 * {@code EgressCredentialPactTest} runs against qits-egress's golden masters. <b>A request body
 * carries the login's tokens</b>: it is never logged, and neither is an answer's body.
 */
interface EgressCredentialDoor {

  /** Adopt: store unless one is held. */
  String ADOPT = "adopt";

  /** Replace: always store — a fresh sign-in. */
  String REPLACE = "replace";

  /** An answer: the status, and the body of a GET (empty for a PUT). */
  record Answer(int status, String body) {}

  /** {@code PUT …/api/claude-credential?mode=<mode>} with {@code body}, a JSON object. */
  Answer put(String mode, String body) throws Exception;

  /** {@code GET …/api/claude-credential}. */
  Answer get() throws Exception;

  /**
   * The production doors at {@code base} ({@code https://egress.qits.<domain>/egress}, derived by
   * {@link NodeTunnelUpdate#applicationUrl}), with {@code bearer} asked once per call.
   */
  static EgressCredentialDoor http(String base, Supplier<String> bearer) {
    HttpClient client =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    String url = base + "/api/claude-credential";
    return new EgressCredentialDoor() {
      @Override
      public Answer put(String mode, String body) throws Exception {
        if (!ADOPT.equals(mode) && !REPLACE.equals(mode)) {
          throw new IllegalArgumentException("not a claude-credential mode: " + mode);
        }
        HttpRequest request =
            HttpRequest.newBuilder(URI.create(url + "?mode=" + mode))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + bearer.get())
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
        return new Answer(response.statusCode(), "");
      }

      @Override
      public Answer get() throws Exception {
        HttpRequest request =
            HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + bearer.get())
                .header("Accept", "application/json")
                .GET()
                .build();
        HttpResponse<String> response =
            client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return new Answer(response.statusCode(), response.body() == null ? "" : response.body());
      }
    };
  }
}
