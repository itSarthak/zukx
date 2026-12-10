package com.zukx.features.engagement.live;

import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Alternative;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Test double for the provider: records every signal it is given and can be told to fail. It
 * replaces the configured publisher in every test application; it is only called when a test turns
 * the sender on.
 */
@Alternative
@Priority(1)
@ApplicationScoped
public class RecordingPublisher implements SignalPublisher {
  private final List<Signal> signals = new CopyOnWriteArrayList<>();
  private volatile int requests;
  private volatile int failuresLeft;
  private volatile boolean failAlways;
  private volatile Duration retryAfter = Duration.ZERO;

  public void reset() {
    signals.clear();
    requests = 0;
    failuresLeft = 0;
    failAlways = false;
    retryAfter = Duration.ZERO;
  }

  public void failNext(int count) {
    failuresLeft = count;
  }

  public void failAlways(boolean on) {
    failAlways = on;
  }

  public void retryAfter(Duration wait) {
    retryAfter = wait;
  }

  public int requests() {
    return requests;
  }

  public List<Signal> signals() {
    return new ArrayList<>(signals);
  }

  public List<Signal> signals(String event) {
    return signals().stream().filter(signal -> signal.event().equals(event)).toList();
  }

  @Override
  public synchronized void send(List<Signal> batch) throws SignalSendException {
    if (batch.isEmpty()) {
      return;
    }
    requests++;
    if (failAlways || failuresLeft > 0) {
      if (failuresLeft > 0) {
        failuresLeft--;
      }
      throw new SignalSendException("http_503", retryAfter);
    }
    signals.addAll(batch);
  }
}
