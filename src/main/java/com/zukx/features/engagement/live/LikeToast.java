package com.zukx.features.engagement.live;

import java.util.UUID;

/**
 * Someone newly liked an article of an author who turned live toasts on. Fired inside the writing
 * transaction; observers run only after it commits.
 */
public record LikeToast(UUID authorId, UUID postId) {}
