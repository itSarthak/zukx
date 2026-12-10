package com.zukx.features.engagement.live;

import java.time.Duration;

/** A send the provider did not accept. The code is coarse and never contains a credential. */
public class SignalSendException extends Exception {
  private final String code;
  private final Duration retryAfter;

  public SignalSendException(String code) {
    this(code, Duration.ZERO);
  }

  public SignalSendException(String code, Duration retryAfter) {
    super("signal not sent: " + code);
    this.code = code;
    this.retryAfter = retryAfter;
  }

  public String code() {
    return code;
  }

  /** The provider's {@code Retry-After}, or zero. */
  public Duration retryAfter() {
    return retryAfter;
  }
}
