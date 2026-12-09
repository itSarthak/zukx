-- In-app notifications for likes. kind_code 3 = someone liked your article (no comment),
-- kind_code 4 = someone liked your comment or reply (comment_id is the liked comment).
--
-- Likes are unique per actor, so unliking and liking again never notifies twice. The old
-- UNIQUE (recipient_id, comment_id) only fits comment/reply items, where comment_id is the new
-- comment, so it becomes a partial unique index for kinds 1 and 2.

ALTER TABLE notifications DROP CONSTRAINT notifications_kind_code_check;
ALTER TABLE notifications DROP CONSTRAINT notifications_recipient_id_comment_id_key;
ALTER TABLE notifications ALTER COLUMN comment_id DROP NOT NULL;

ALTER TABLE notifications
    ADD CONSTRAINT notifications_kind_code_check CHECK (kind_code IN (1, 2, 3, 4)),
    -- Only an article like has no comment. The composite (post_id, comment_id) foreign key is
    -- skipped when comment_id is NULL, so the post gets its own foreign key.
    ADD CONSTRAINT notifications_target_check CHECK ((kind_code = 3) = (comment_id IS NULL)),
    ADD CONSTRAINT notifications_post_fk FOREIGN KEY (post_id) REFERENCES posts(id);

CREATE UNIQUE INDEX notifications_one_per_comment
    ON notifications (recipient_id, comment_id) WHERE kind_code IN (1, 2);
CREATE UNIQUE INDEX notifications_one_post_like
    ON notifications (recipient_id, post_id, actor_id) WHERE kind_code = 3;
CREATE UNIQUE INDEX notifications_one_comment_like
    ON notifications (recipient_id, comment_id, actor_id) WHERE kind_code = 4;
