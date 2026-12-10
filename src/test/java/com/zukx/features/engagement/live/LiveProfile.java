package com.zukx.features.engagement.live;

import io.quarkus.test.junit.QuarkusTestProfile;
import java.util.Map;

/** Turns the sender on with short waits, so retries and the breaker finish within a second. */
public class LiveProfile implements QuarkusTestProfile {
  @Override
  public Map<String, String> getConfigOverrides() {
    return Map.ofEntries(
        Map.entry("zukx.realtime.broadcaster", "noop"),
        Map.entry("zukx.realtime.grace", "PT0S"),
        Map.entry("zukx.realtime.batch-window", "PT0.01S"),
        Map.entry("zukx.realtime.retry-delays", "PT0.05S,PT0.1S,PT0.2S"),
        Map.entry("zukx.realtime.breaker-failures", "3"),
        Map.entry("zukx.realtime.breaker-open", "PT0.5S"),
        Map.entry("zukx.realtime.like-window", "PT0.3S"),
        // Tests call the sweep themselves.
        Map.entry("zukx.realtime.sweep-delay", "PT24H"));
  }
}
