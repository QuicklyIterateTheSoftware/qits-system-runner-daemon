package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * {@link NodeResolvers} over two scripted choices and a clock the suite moves (qits-2091): qits-dns's
 * before the node tunnel's, no choice at all where the node has the overlay without qits-dns
 * (qits-3261), the node asked at most once a minute, and a choice that throws read as none.
 */
class NodeResolversTest {

  private final AtomicInteger platformAsked = new AtomicInteger();
  private final AtomicInteger tunnelAsked = new AtomicInteger();
  private final AtomicReference<PlatformDns.Lookup> platform =
      new AtomicReference<>(PlatformDns.Lookup.offOverlay());
  private final AtomicReference<Optional<String>> tunnel = new AtomicReference<>(Optional.empty());
  private final MovableClock clock = new MovableClock();

  private final NodeResolvers resolvers =
      new NodeResolvers(
          () -> {
            platformAsked.incrementAndGet();
            return platform.get();
          },
          () -> {
            tunnelAsked.incrementAndGet();
            return tunnel.get();
          },
          clock);

  @Test
  void theNodeIsAskedOncePerMinuteAndTheAnswerKeptInBetween() {
    assertEquals(Optional.empty(), resolvers.last(), "nothing before the first ask");
    assertEquals(Optional.empty(), resolvers.choice());
    assertEquals(1, tunnelAsked.get());

    tunnel.set(Optional.of(NodeTunnel.DNS_ADDRESS));
    clock.advance(Duration.ofSeconds(59));
    assertEquals(Optional.empty(), resolvers.choice(), "still the cached answer");
    assertEquals(1, platformAsked.get());
    assertEquals(1, tunnelAsked.get());

    clock.advance(Duration.ofSeconds(1));
    assertEquals(Optional.of(NodeTunnel.DNS_ADDRESS), resolvers.choice());
    assertEquals(Optional.of(NodeTunnel.DNS_ADDRESS), resolvers.last());
    assertEquals(2, tunnelAsked.get());
    resolvers.choice();
    resolvers.choice();
    assertEquals(2, platformAsked.get(), "one ask per minute");
    assertEquals(2, tunnelAsked.get());
  }

  @Test
  void qitsDnsWinsAndTheTunnelIsThenNotAsked() {
    platform.set(
        new PlatformDns.Lookup("10.231.0.110", java.util.List.of("185.12.64.1"), true, null));
    tunnel.set(Optional.of(NodeTunnel.DNS_ADDRESS));

    assertEquals(Optional.of("10.231.0.110"), resolvers.choice());
    assertEquals(0, tunnelAsked.get());
  }

  @Test
  void theOverlayWithoutQitsDnsIsNoChoiceAndNeverTheTunnel() {
    // No lease is created there, so none may be reported stale against the tunnel either.
    platform.set(PlatformDns.Lookup.miss("no swarm service labelled for qits-dns"));
    tunnel.set(Optional.of(NodeTunnel.DNS_ADDRESS));

    assertEquals(Optional.empty(), resolvers.choice());
    assertEquals(0, tunnelAsked.get());
  }

  @Test
  void aChoiceThatThrowsIsNoneAndTheNextMinuteAsksAgain() {
    NodeResolvers throwing =
        new NodeResolvers(
            () -> {
              platformAsked.incrementAndGet();
              throw new IllegalStateException("docker is gone");
            },
            tunnel::get,
            clock);

    assertEquals(Optional.empty(), throwing.choice());
    clock.advance(NodeResolvers.CACHE_FOR);
    assertEquals(Optional.empty(), throwing.choice());
    assertEquals(2, platformAsked.get());
  }

  /** A clock that stands still until the suite moves it. */
  static final class MovableClock extends Clock {

    private final AtomicReference<Instant> now =
        new AtomicReference<>(Instant.parse("2026-11-11T12:00:00Z"));

    void advance(Duration by) {
      now.updateAndGet(i -> i.plus(by));
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now.get();
    }
  }
}
