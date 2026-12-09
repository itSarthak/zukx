-- A live like toast is addressed to the post's author. Make the database enforce that the signal's
-- author really owns the signal's post, so a credential that can update the queue (the worker)
-- cannot retarget a toast to another account.
DELETE FROM author_activity_signals g
 WHERE NOT EXISTS (SELECT 1 FROM posts p WHERE p.id = g.post_id AND p.author_id = g.author_id);

ALTER TABLE author_activity_signals
    ADD CONSTRAINT author_activity_signals_author_owns_post
    FOREIGN KEY (author_id, post_id) REFERENCES posts(author_id, id);
