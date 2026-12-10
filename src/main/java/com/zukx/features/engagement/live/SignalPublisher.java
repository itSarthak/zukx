package com.zukx.features.engagement.live;

import java.util.List;

/** Delivers signals to the provider. One call is one request, all or nothing. */
public interface SignalPublisher {
  void send(List<Signal> signals) throws SignalSendException;
}
