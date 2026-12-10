package com.zukx.features.engagement.live;

import java.util.UUID;

/** Fired inside the writing transaction; observers run only after it commits. */
public record NotificationCreated(UUID notificationId, UUID recipientId) {}
