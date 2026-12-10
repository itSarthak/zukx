package com.zukx.features.engagement.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.List;

/** The publisher chosen by {@code zukx.realtime.broadcaster}. */
@ApplicationScoped
public class ConfiguredSignalPublisher implements SignalPublisher {
  @Inject RealtimeSettings settings;
  @Inject ObjectMapper json;

  private SignalPublisher delegate;

  @PostConstruct
  void choose() {
    delegate =
        switch (settings.broadcaster()) {
          case SUPABASE ->
              new SupabaseSignalPublisher(
                  settings
                      .supabaseUrl()
                      .orElseThrow(
                          () ->
                              new IllegalStateException(
                                  "ZUKX_REALTIME_BROADCASTER=supabase needs SUPABASE_URL")),
                  settings
                      .publisherKey()
                      .orElseThrow(
                          () ->
                              new IllegalStateException(
                                  "ZUKX_REALTIME_BROADCASTER=supabase needs"
                                      + " SUPABASE_PUBLISHER_KEY")),
                  settings.sendTimeout(),
                  json);
          case NOOP, OFF -> signals -> {};
        };
  }

  @Override
  public void send(List<Signal> signals) throws SignalSendException {
    delegate.send(signals);
  }
}
