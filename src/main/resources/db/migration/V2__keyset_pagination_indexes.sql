-- 커서 페이지네이션의 정렬 키를 created_at 하나에서 (created_at, id)로 바꿨다.
-- created_at만으로는 고유하지 않아, 같은 밀리초 항목들의 중간에서 페이지가 끊기면 나머지가 누락됐다.
--
-- 쿼리는 ORDER BY created_at DESC, id DESC 이다. 기존 인덱스 (x, created_at DESC)는 InnoDB가 뒤에 붙이는
-- PK(id ASC)와 정렬 방향이 섞여 동점 구간을 인덱스 순서로 읽을 수 없다. 모든 컬럼을 같은 방향(ASC)으로
-- 두면 역방향 스캔(Backward index scan) 하나로 (created_at DESC, id DESC)가 그대로 나온다.
--
-- 각 인덱스는 FK(author_id / post_id)의 인덱스 역할도 하므로, 새 인덱스를 먼저 추가한 뒤 기존 것을 지운다.

ALTER TABLE posts
    ADD INDEX idx_posts_author_created_id (author_id, created_at, id),
    DROP INDEX idx_posts_author_created;

ALTER TABLE replies
    ADD INDEX idx_replies_post_created_id (post_id, created_at, id),
    DROP INDEX idx_replies_post_created;
