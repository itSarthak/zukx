-- Authors can no longer like their own articles (the API now refuses it), so drop any that exist
-- from before the rule. Otherwise they would inflate the count and appear in "who liked this".
DELETE FROM post_likes l USING posts p WHERE p.id = l.post_id AND p.author_id = l.author_id;
