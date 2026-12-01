-- 피드 조회 부하 테스트용 시드 데이터 (docker-compose MySQL 대상, 다시 실행해도 중복되지 않음)
--
-- 규모 (docs/01-requirements.md의 가정을 축소):
--   사용자 2,000명 · 사용자당 팔로잉 100명 · 사용자당 포스트 10개(총 20,000개)
--   celebrity 3명(perf-u1~3): 모든 사용자가 팔로우 → 팔로워 2,000명 > 임계값 1,000 → 조회 시 pull 경로
-- 기존 개발 데이터와 섞이지 않도록 username이 'perf-u'로 시작하는 사용자만 만든다.

SET SESSION cte_max_recursion_depth = 100000;

-- 1) 사용자
INSERT INTO users (username, display_name)
WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM seq WHERE n < 2000)
SELECT CONCAT('perf-u', n), CONCAT('Perf User ', n) FROM seq
WHERE NOT EXISTS (SELECT 1 FROM users WHERE username = 'perf-u1');

-- 번호(n) → id 매핑. 한 쿼리에서 두 번 참조해야 해서 TEMPORARY가 아닌 일반 테이블로 만든다
-- (MySQL은 TEMPORARY 테이블을 한 쿼리에서 두 번 열 수 없다).
DROP TABLE IF EXISTS perf_users;
CREATE TABLE perf_users AS
SELECT CAST(SUBSTRING(username, 7) AS UNSIGNED) AS n, id FROM users WHERE username LIKE 'perf-u%';

-- 2) 팔로우: 사용자 n은 n+7k (k=1..100, 2000으로 순환)를 팔로우 — 자기 자신·중복 없이 고르게 퍼진다
INSERT IGNORE INTO follows (follower_id, followee_id)
WITH RECURSIVE k(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM k WHERE i < 100)
SELECT f.id, t.id
FROM perf_users f
JOIN k
JOIN perf_users t ON t.n = MOD(f.n - 1 + 7 * k.i, 2000) + 1;

-- celebrity 3명은 모든 사용자가 팔로우 (이미 팔로우 중인 관계는 건너뜀)
INSERT IGNORE INTO follows (follower_id, followee_id)
SELECT f.id, c.id FROM perf_users f JOIN perf_users c ON c.n IN (1, 2, 3) WHERE f.id <> c.id;

-- 3) 포스트: 사용자당 10개, 지난 7일에 걸쳐 분산
INSERT INTO posts (author_id, content, created_at)
WITH RECURSIVE k(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM k WHERE i < 10)
SELECT u.id, CONCAT('perf post ', u.n, '-', k.i),
       NOW(3) - INTERVAL ((u.n * 10 + k.i) * 30) SECOND
FROM perf_users u JOIN k
WHERE NOT EXISTS (SELECT 1 FROM posts p JOIN perf_users pu ON pu.id = p.author_id);

-- 4) 비정규화된 팔로우 횟수 컬럼 맞추기 (원천은 follows 행)
UPDATE users u
JOIN (SELECT followee_id, COUNT(*) c FROM follows GROUP BY followee_id) x ON x.followee_id = u.id
SET u.follower_count = x.c
WHERE u.username LIKE 'perf-u%';

UPDATE users u
JOIN (SELECT follower_id, COUNT(*) c FROM follows GROUP BY follower_id) x ON x.follower_id = u.id
SET u.following_count = x.c
WHERE u.username LIKE 'perf-u%';

DROP TABLE perf_users;

SELECT MIN(id) AS first_user_id, MAX(id) AS last_user_id, COUNT(*) AS users FROM users WHERE username LIKE 'perf-u%';
