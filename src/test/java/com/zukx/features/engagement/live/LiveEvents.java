package com.zukx.features.engagement.live;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.TransactionPhase;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/** Test observer: what the committed transactions announced, whether or not the sender is on. */
@ApplicationScoped
public class LiveEvents {
  private final List<NotificationCreated> created = new CopyOnWriteArrayList<>();
  private final List<LikeToast> toasts = new CopyOnWriteArrayList<>();

  void created(@Observes(during = TransactionPhase.AFTER_SUCCESS) NotificationCreated event) {
    created.add(event);
  }

  void toast(@Observes(during = TransactionPhase.AFTER_SUCCESS) LikeToast event) {
    toasts.add(event);
  }

  public long createdFor(UUID recipient) {
    return created.stream().filter(event -> event.recipientId().equals(recipient)).count();
  }

  public long toastsFor(UUID post) {
    return toasts.stream().filter(event -> event.postId().equals(post)).count();
  }

  public List<LikeToast> toasts() {
    return List.copyOf(toasts);
  }
}
