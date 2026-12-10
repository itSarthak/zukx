package com.zukx.features.engagement.live;

import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * Settings for the in-process live signal (the nudge that tells a signed-in browser to reload its
 * inbox). Defaults suit one small instance; only the mode and the Supabase pair normally change.
 */
@ConfigMapping(prefix = "zukx.realtime")
public interface RealtimeSettings {
  /** What to do with a committed notification. */
  enum Mode {
    /** Do nothing. Outbox rows stay pending. The default, so a deploy never breaks on this. */
    OFF,
    /** Accept every signal without sending it (local development and tests). */
    NOOP,
    /** Publish to Supabase Realtime. Needs the URL and the publisher key. */
    SUPABASE
  }

  @WithDefault("off")
  Mode broadcaster();

  /** Project origin, for example {@code https://<project>.supabase.co}. */
  Optional<String> supabaseUrl();

  /** Server-held key. Never log it and never ship it to a browser. */
  Optional<String> publisherKey();

  /** Bound on one call to the provider. */
  @WithDefault("PT3S")
  Duration sendTimeout();

  /**
   * How long a fresh outbox row is left alone by recovery sweeps, so the fast path can send it
   * first.
   */
  @WithDefault("PT30S")
  Duration grace();

  /** Signals waiting for the sender. When full, new ones are left to the recovery sweep. */
  @WithDefault("1000")
  int queueCapacity();

  /** Most signals sent in one provider request. */
  @WithDefault("50")
  int batchSize();

  /** How long the sender waits for more signals to join a batch. */
  @WithDefault("PT0.025S")
  Duration batchWindow();

  /** Consecutive failed requests that stop sending for {@link #breakerOpen()}. */
  @WithDefault("3")
  int breakerFailures();

  @WithDefault("PT30S")
  Duration breakerOpen();

  /**
   * Waits before the first, second and third retry (at most three: the table allows four tries).
   */
  @WithDefault("PT2S,PT10S,PT45S")
  List<Duration> retryDelays();

  /** Wait after startup before the first recovery sweep, so a cold start serves requests first. */
  @WithDefault("PT30S")
  Duration sweepDelay();

  /**
   * Pending rows older than this are marked expired instead of sent; the browser reloads anyway.
   */
  @WithDefault("PT5M")
  Duration staleAfter();

  /** Likes on one article within this window become a single toast message with a count. */
  @WithDefault("PT2S")
  Duration likeWindow();
}
