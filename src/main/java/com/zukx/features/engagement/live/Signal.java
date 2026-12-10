package com.zukx.features.engagement.live;

import java.util.Map;

/** One Realtime Broadcast message. Payloads carry identifiers and counts only, never text. */
public record Signal(String topic, String event, Map<String, String> payload) {
  public static final String INBOX_CHANGED = "inbox_changed";
  public static final String ACTIVITY_LIKE = "activity_like";

  public static String topicFor(String recipient) {
    return "notifications:" + recipient;
  }
}
