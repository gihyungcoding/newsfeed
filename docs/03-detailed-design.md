# 3. 상세 설계 (Detailed Design)

## 3.1 팬아웃 전략: 쓰기 vs 읽기 vs 하이브리드

### 팬아웃 쓰기 (Fanout-on-Write, Push 모델)

포스트 발행 시점에 모든 팔로워의 피드 캐시에 미리 밀어 넣는다.

| 장점 | 단점 |
|------|------|
| 피드 조회가 빠르다 (미리 계산됨) | 팔로워가 많으면 발행 비용 폭증 (핫키 문제) |
| 조회 시점 연산이 거의 없다 | 비활성 사용자에게도 쓰기 낭비 |

### 팬아웃 읽기 (Fanout-on-Read, Pull 모델)

조회 시점에 팔로우한 사람들의 최근 포스트를 모아서 조립한다.

| 장점 | 단점 |
|------|------|
| 비활성 사용자에게 자원 낭비 없음 | 조회가 느리다 (매번 N명의 포스트 취합) |
| 핫키 문제 없음 | read-heavy 시스템에서 조회 부하 급증 |

### 채택: 하이브리드

- **일반 사용자의 포스트** → 팬아웃 쓰기 (대부분의 조회를 빠르게)
- **celebrity의 포스트** → 팬아웃 생략, 조회 시 pull하여 병합

**celebrity 판정**: 팔로워 수 > 임계값(`newsfeed.fanout.celebrity-threshold`, 기본 1,000 — 로컬 테스트에서 조정 가능한 설정값).
판정 시점은 **이벤트 소비 시점의 팔로워 수** 기준으로 한다. 판정이 바뀌는 경계 상황(팔로워 수가 임계값을 넘나드는 경우)에서 일부 포스트가 push/pull 양쪽에 걸칠 수 있으므로, 조회 시 병합 단계에서 **postId 기준 중복 제거**를 한다.

## 3.2 캐시 설계 — 변경 특성별 분류

캐시를 "무엇을 담느냐"가 아니라 **"어떻게 변하느냐"** 로 나눈다. 변하는 방식이 다르면 갱신·무효화 전략도 달라야 하고, 성격이 다른 값을 한 키에 섞으면 가장 자주 변하는 값 때문에 키 전체가 틀어진다. 실제로 불변인 포스트 본문과 자주 바뀌는 좋아요 횟수를 같은 `post:{id}`에 담았다가, 좋아요 후에도 횟수가 갱신되지 않는 문제를 겪고 둘을 분리했다.

| 분류 | 변경 특성 | 갱신 전략 |
|------|-----------|-----------|
| **시간순 인덱스** | 앞쪽에 계속 추가되고 오래된 것은 밀려난다 | 쓰기 시점에 push(**키가 있을 때만**) + 상한 컷. miss 시 DB에서 **캐시 용량만큼** 재구성 |
| **불변 엔티티** | 생성 후 바뀌지 않는다 | look-aside. 무효화가 필요 없다 |
| **멤버십** | 원소가 추가/제거된다 | 쓰기 시점에 add(**키가 있을 때만**)/remove. miss 시 DB로 판정 |
| **카운터** | 고빈도로 증감한다 | DB 원자 증감 + Redis 증분(**키가 있을 때만**) |

### 컬렉션 캐시의 완전성 규칙

시간순 인덱스와 멤버십은 컬렉션이라, 읽는 쪽은 "키가 있으면 그 안의 원소가 전부"라고 믿고 쓴다. 이 믿음을 지키려면 두 가지 규칙이 필요하다.

1. **추가는 키가 있을 때만.** TTL로 만료된 뒤의 쓰기가 키를 새로 만들면 원소 1개짜리 목록이 생기고, 읽는 쪽은 나머지 원소를 잃는다 (예: 좋아요 캐시 만료 후 다른 사용자가 좋아요 → 기존 좋아요가 `likedByMe=false`로 보임). 카운터의 "키가 있을 때만 증분"과 같은 원칙이다.
2. **채우기는 키가 없을 때만, 요청 크기가 아니라 캐시 용량만큼.** 1건짜리 요청으로 1건만 채우면, 뒤따르는 20건짜리 요청이 그 1건을 완전한 목록으로 믿는다.

존재 확인과 쓰기 사이에 만료가 끼어들 수 있으므로 둘은 Lua 스크립트로 원자화한다 (`common.cache.CollectionCacheScripts`). 남는 경쟁은 하나다 — 재구성이 DB를 읽은 직후·캐시를 채우기 직전에 새 글이 커밋되면, 그 글의 push는 키가 없어 건너뛰고 재구성 결과에도 빠진다. 세 시간순 인덱스 모두 이 경쟁을 토큰으로 막는다. 재구성은 DB를 읽기 전에 토큰 키(`feed-token:`, `author-posts-token:`, `post-replies-token:`)를 만들어 둔다. 추가는 키가 없고 토큰만 있으면 토큰을 바꾸고, 채우기는 토큰이 그대로일 때만 한다 ([케이스 11](case-studies/11-rebuild-vs-new-post-race.md), [케이스 12](case-studies/12-author-posts-replies-rebuild-race.md)). 피드는 실패하면 재구성을 다시 하고, 나머지 둘은 이번 요청을 DB 결과로 답한 뒤 다음 요청에 맡긴다.

부수 효과로 팬아웃 쓰기가 **최근에 피드를 본 사용자에게만** 일어난다. 피드 TTL(30일)이 사실상 "활성 사용자 집합"이 되어, 장기 미접속자 몫의 팬아웃 쓰기와 Redis 메모리가 사라진다.

| 분류 | 대상 | Redis 키 | 자료구조 | 정책 |
|------|------|----------|----------|------|
| **시간순 인덱스** | 뉴스피드 | `feed:{userId}` | Sorted Set (member=postId, score=작성시각 epoch millis) | 팬아웃 워커가 키가 있는 피드에만 push. 없으면 조회 시 celebrity를 뺀 팔로잉의 최근 글로 재구성. 상한 500개, TTL 30일 (비활성 유저 자연 소멸) |
| | 작성자별 최근 포스트 | `author-posts:{authorId}` | Sorted Set (member=postId, score=작성시각) | celebrity pull 경로가 매번 DB를 치지 않도록 발행 시 키가 있으면 추가, 없으면 조회 시 재구성. 상한 100개, TTL 1시간 |
| | 포스트별 최근 답글 | `post-replies:{postId}` | Sorted Set (member=replyId, score=작성시각) | 답글 작성 시 키가 있으면 추가, 없으면 첫 페이지 조회 시 재구성. 상한 100개, TTL 1시간 |
| **불변 엔티티** | 포스트 본문 | `post:{postId}` | Hash `{authorId, content, createdAt}` | look-aside, TTL 1시간. 횟수는 담지 않는다 (`cnt:post`가 담당). 삭제 시 키를 지우지 않고 `deleted` 필드를 남긴다 ([케이스 09](case-studies/09-post-deletion-spread-copies.md)) |
| | 작성자 프로필 | `user:{userId}` | Hash `{username, displayName, createdAt}` | look-aside, TTL 1시간. 프로필 수정 API가 없어 사실상 불변 |
| **멤버십** | 팔로잉 중 celebrity | `celebrity-followees:{userId}` | String `"{threshold}:{id},{id}"` | follows ⋈ users 조인 결과를 look-aside, TTL 1분. 내 팔로우 변경 시 즉시 삭제, 남의 팔로워 수 변화는 TTL로 수렴(새 celebrity 글이 최대 1분 지연). 빈 결과가 흔해 Set이 아닌 문자열 ([케이스 04](case-studies/04-celebrity-followees-per-request-join.md)) |
| | 팔로어 | (캐시 안 함 — DB 배치 조회) | — | 팬아웃 워커는 이벤트당 1회, 페이지 단위로 DB에서 직접 읽는다. 반복 조회가 아니라 캐시 실익이 낮음 |
| | 좋아요 여부 | (캐시 안 함 — DB 배치 조회) | — | likedByMe는 `post_id IN (...) AND user_id = ?` PK 조회 1번. 예전의 `post-likers:{postId}` Set은 빈 Set을 만들 수 없어 좋아요 0개 포스트가 항상 miss였으므로 제거 ([케이스 03](case-studies/03-feed-read-path-round-trips.md)) |
| **카운터** | 좋아요·답글 횟수 | `cnt:post:{postId}` | Hash `{likes, replies}` | look-aside + 쓰기 시 `HINCRBY` 증분, TTL 1시간 |
| | 팔로어·팔로잉 횟수 | `cnt:user:{userId}` | Hash `{followers, following}` | look-aside + `HINCRBY` 증분. **celebrity 판정에 사용** (매번 `COUNT` 쿼리 방지) |

### look-aside(cache-aside) 패턴

```
읽기: 캐시 조회 → miss면 DB 조회 → 캐시 적재 → 반환
쓰기: DB 갱신 → 캐시 무효화(또는 증분 갱신)
```

- 포스트·답글은 불변(수정 기능 없음)으로 설계해 캐시 정합성 문제를 단순화한다.
- 피드 캐시가 통째로 없는 경우(신규 사용자, TTL 만료, Redis 재시작)는 DB에서 팔로잉(celebrity 제외)의 최근 포스트를 조회해 피드를 재구성하고 캐시를 다시 채운다 (`GetFeedService.rebuildFeedCache`).

### 횟수 캐시의 정합성 전략

횟수의 **원천(source of truth)은 DB 행**(`post_likes`, `replies`, `follows`의 실제 행 수)이다. 조회 성능을 위해 두 겹으로 비정규화한다.

1. DB `posts.like_count`, `posts.reply_count`, `users.follower_count` 컬럼 — 좋아요/답글/팔로우 트랜잭션 안에서 원자적 `UPDATE ... SET x = x + 1`. 이 트랜잭션은 자식 행을 쓰기 **전에** 횟수가 있는 부모 행(`posts`, 두 `users`)을 id 순으로 `SELECT ... FOR UPDATE`한다. 자식 행 INSERT의 외래 키 검사가 부모 행에 공유 잠금을 걸고 횟수 UPDATE가 배타 잠금을 요구해서, 같은 부모에 동시에 쓰는 두 트랜잭션이 서로의 잠금 업그레이드를 기다리는 데드락이 나기 때문이다 ([케이스 15](case-studies/15-concurrent-counter-write-deadlock.md))
2. Redis `cnt:*` Hash — 같은 쓰기 경로에서 `HINCRBY` (키가 있을 때만), miss 시 DB 컬럼값으로 재적재

Redis 증분이 유실돼도(TTL 만료, 장애) 다음 miss 때 DB 컬럼값으로 복구되므로 오차가 자가 치유된다.

### 키 관리 실무 규칙

- **키 카탈로그 중앙화**: 위 표의 모든 키 패턴은 `com.newsfeed.common.cache.RedisKeys`에서만 조립한다. 어댑터마다 문자열을 하드코딩하면 오타 버그와 "이 키를 누가 쓰는지" 추적 불가 문제가 생긴다.
- **TTL 지터**: 동시에 대량 적재된 키들이 같은 시각에 만료되면 그 순간 DB 조회가 몰리는 "캐시 눈사태"가 생긴다. `com.newsfeed.common.cache.JitteredTtl`로 TTL에 ±10% 무작위 편차를 더해 만료 시점을 흩뿌린다.
- **빅키 방지**: `feed:{userId}`처럼 무한히 자랄 수 있는 컬렉션은 반드시 상한을 강제한다 (`ZREMRANGEBYRANK`로 500개 컷). 상한 없는 컬렉션형 키는 만들지 않는다.
- **TTL 없는 키 금지**: 예외적으로 영구 보관이 필요한 경우가 아니면 모든 키에 TTL을 둔다. 마지막 방어선으로 Redis `maxmemory` + eviction 정책(`allkeys-lru`)을 설정한다 (인프라 설정, 이 저장소 범위 밖).

## 3.3 팬아웃 워커 상세

```
1. Kafka post-created 이벤트 수신 {postId, authorId, createdAt}
2. authorId의 팔로워 수 조회
3. 팔로워 수 > celebrity 임계값 → 종료 (팬아웃 생략)
4. 팔로워 ID를 페이지 단위(예: 1,000명)로 배치 조회
5. 배치마다 Lua 스크립트 1회로 (Redis 왕복 1번), 피드 키가 이미 있는 팔로워에 대해서만:
   - ZADD feed:{followerId} {createdAt} {postId}
   - ZREMRANGEBYRANK feed:{followerId} 0 -501   (상한 유지)
   - PEXPIRE feed:{followerId} 30d
```

**설계 결정**
- **페이지 단위 배치 조회**: 팔로워 목록을 한 번에 메모리에 올리지 않는다. 실제 대규모라면 팔로워 범위별로 메시지를 쪼개 여러 워커에 분산한다(로드맵에 기록).
- **배치 단위 Lua 스크립트**: 팔로워 1,000명 = 최대 3,000개 명령을 왕복 1번으로 처리하면서, "키가 있을 때만"이라는 조건을 원자적으로 지킨다. 다중 키 스크립트라 Redis Cluster로 가면 키들이 같은 슬롯이어야 하므로, 그때는 슬롯별로 묶어 호출한다.
- **멱등성**: `ZADD`는 같은 (postId) 재추가 시 score만 갱신되므로, Kafka 재전달(at-least-once)이 발생해도 피드가 중복되지 않는다.
- **발행 보장 (Transactional Outbox)**: `post-created`는 포스트 INSERT와 같은 트랜잭션에서 `outbox_events`에 기록하고, 릴레이가 200ms마다 `FOR UPDATE SKIP LOCKED`로 집어 Kafka로 보낸 뒤 브로커 확인을 받은 행만 지운다. 릴레이 트랜잭션은 READ COMMITTED로 실행한다 — 기본 격리 수준에서는 잠그는 읽기가 테이블 끝의 간격까지 잠가, 브로커 응답을 기다리는 동안 모든 새 outbox INSERT(글 작성·팔로우)를 막았다 ([케이스 16](case-studies/16-outbox-relay-gap-lock.md)). 커밋된 글의 이벤트는 브로커·앱 장애를 거쳐도 결국 발행된다(at-least-once). 예전처럼 커밋 후 요청 스레드에서 직접 보내면 브로커 장애 때 요청이 77초 멈추고 이벤트가 조용히 유실됐다 ([케이스 05](case-studies/05-post-created-event-loss.md)).
- **소비 실패**: 지수 백오프로 재시도(합계 약 12.5초)한 뒤에도 실패하면 `post-created.DLT`로 옮긴다. 역직렬화 실패는 재시도 없이 DLT로. 기본 오류 처리기처럼 로그만 남기고 버리지 않는다. 원인을 고친 뒤 관리 포트의 `/actuator/deadletters`(운영자 계정)로 원래 토픽에 되돌린다 ([케이스 13](case-studies/13-dead-letter-replay.md)).
- **컨슈머 그룹**: 파티션 키를 authorId로 잡아 동일 작성자의 이벤트 순서를 보장하면서 워커를 수평 확장할 수 있다.

## 3.4 피드 조회 상세 (하이브리드 read path)

```
GET /api/feed?cursor={nextCursor}&size=20

1. feed:{me}에서 (작성시각, postId)가 커서 뒤인 것 최대 size개 → 푸시된 postId 목록
2. 내가 팔로우한 celebrity 목록 조회 (`celebrity-followees:{me}` 캐시, miss면 follows ⋈ 팔로워 수 기준 조인)
3. 각 celebrity의 최근 포스트를 pull (작성자별 포스트 캐시/DB)
4. 1 + 3을 (postId, 작성시각) 참조만으로 병합 — postId 중복 제거, (작성시각, id) 역순 정렬, size개 절단
5. 확정된 postId만 조립 (late hydration): post 캐시·카운터 캐시·user 캐시를 종류별로 파이프라인 1왕복, miss는 IN 쿼리 1번
6. likedByMe는 post_likes PK IN 쿼리 1번
7. 응답: items[] + nextCursor(4에서 자른 마지막 참조의 (createdAt, postId)를 인코딩한 불투명 문자열)
```

- **커서 기반 페이지네이션**: offset 방식은 새 포스트 유입 시 중복/누락이 생기므로 커서를 쓴다. 정렬 키는 **(작성시각, id)** 이다 — 작성시각만으로는 고유하지 않아, 같은 밀리초 묶음의 중간에서 페이지가 끊기면 나머지가 누락된다 ([케이스 스터디 02](case-studies/02-same-millisecond-pagination.md)). DB는 `created_at < c OR (created_at = c AND id < cid)` keyset 조건과 `(x, created_at, id)` 인덱스의 역방향 스캔으로 처리한다.
- 위 2번의 celebrity 목록 조회는 사용자별로 1분 캐싱한다(`celebrity-followees:{userId}`). 캐시가 stale하면 과다 판정은 중복 제거가, 누락 판정은 TTL 뒤 pull이 바로잡으므로 영향은 최대 1분 지연이다 ([케이스 04](case-studies/04-celebrity-followees-per-request-join.md)).

### 구현에서 확정된 세부 사항과 알려진 한계

- **Redis 피드의 커서 경계 처리**: 피드 ZSet은 score=작성시각, member=19자리로 0을 채운 postId다. Redis는 score가 같으면 멤버를 사전순으로 정렬하는데, 0을 채워 두었으므로 사전순 = 숫자순이 되어 Redis의 역순 조회가 커서의 정렬 규칙과 일치한다. 다음 페이지는 "score ≤ 커서 시각"으로 경계 밀리초를 포함해 가져오고(동점 수만큼 `ZCOUNT`로 더 가져옴), 이미 본 동점 항목을 애플리케이션에서 걸러낸다. 경계를 double 범위로 표현하지 않으므로, 예전에 쓰던 "커서 − 0.5" 우회(13자리 epoch millis에서 `1e-6`이 반올림으로 사라졌던 버그의 수정)도 함께 사라졌다.
- **캐시 저장 포맷 변경과 키 버전**: 멤버 인코딩을 바꾸면서 시간순 인덱스 키를 `v2`로 올렸다(`feed:v2:{id}` 등). 같은 키에 옛 포맷과 새 포맷이 섞이면 같은 글이 두 번 들어가기 때문이다. 옛 키는 TTL로 자연 소멸하고, 새 키는 콜드 스타트 재구성(§3.2)이 채우므로 별도의 마이그레이션 작업이 필요 없다.
- **celebrity 깊은 페이지네이션 미지원**: celebrity pull은 `author-posts` 캐시(최근 100개)에서 가져오므로, 커서가 그보다 오래된 시점을 가리키면 celebrity 포스트는 병합 대상에서 빠진다. 일반 팔로잉의 push분은 `feed:{userId}`(최근 500개) 범위 안에서만 페이지네이션된다.
- **`nextCursor` 휴리스틱**: 결과가 정확히 `size`개면 다음 페이지가 있다고 가정한다. 마지막 페이지가 정확히 `size`개로 끝나면 다음 호출이 빈 목록을 반환하며 자연 종료된다.
- **글 삭제는 팔로워 피드를 소급 정리하지 않는다**: 남은 postId는 본문 조회에서 걸러지므로 보이지 않는다. 대신 페이지가 짧아질 수 있다 ([케이스 09](case-studies/09-post-deletion-spread-copies.md)).
- **팔로우·언팔로우는 내 피드 캐시를 무효화한다**: `follow-changed` 이벤트(outbox → Kafka)로 지우고 다음 조회가 재구성한다. 무효화 전에 시작한 재구성은 토큰(`feed-token:{userId}`) 비교로 채우지 못한다 ([케이스 10](case-studies/10-follow-change-existing-feed.md)). 같은 토큰이 재구성 중에 건너뛴 새 글의 push도 알린다 ([케이스 11](case-studies/11-rebuild-vs-new-post-race.md)).
- **조회 경로의 왕복 수**: 처음에는 postId마다 개별 Redis 호출이었고, 측정해 보니 피드 1회당 Redis 명령 129개·SQL 21개였다. 참조로 먼저 자른 뒤 확정된 글만 종류별 파이프라인으로 조회하도록 바꿔 왕복 약 10회·SQL 2회가 되었다 ([케이스 03](case-studies/03-feed-read-path-round-trips.md)). 파이프라인은 전용 커넥션이 필요하므로 Lettuce 커넥션 풀을 함께 둔다. 이후 celebrity 판정 조인을 캐싱해 정상 상태의 SQL은 좋아요 여부 1회다 ([케이스 04](case-studies/04-celebrity-followees-per-request-join.md)).

## 3.5 좋아요·답글 쓰기 경로 (engagement 컨텍스트)

```
좋아요:   POST /api/posts/{postId}/like
1. posts 행을 FOR UPDATE (살아 있는 글이 아니면 404) — 같은 글의 좋아요는 여기서 줄을 선다
2. post_likes에 INSERT (PK = (post_id, user_id) → 중복 좋아요는 DB가 차단, 멱등)
3. 같은 트랜잭션에서 posts.like_count + 1
4. 커밋 후 Redis: HINCRBY cnt:post:{postId} likes 1 (키가 있을 때만)

좋아요 취소: DELETE — 위의 역연산 (DELETE 한 문장으로 지운 행 수를 보고, count - 1, HINCRBY -1).
            글 행을 먼저 잠그지 않는다 — 잡는 잠금이 지우는 행과 횟수 UPDATE뿐이라 순환 대기가 생기지 않는다

답글:     POST /api/posts/{postId}/replies
1. posts 행을 FOR UPDATE → replies에 INSERT + posts.reply_count + 1 (한 트랜잭션)
2. 커밋 후 Redis: ZADD post-replies:{postId}, HINCRBY cnt:post:{postId} replies 1, 답글 캐시 적재
```

- 좋아요/답글은 **팬아웃하지 않는다.** 피드 캐시에는 postId만 있고, 횟수·likedByMe는 조회 시점에 멤버십/카운터 캐시에서 조립하므로 포스트를 받은 수천 명의 피드를 갱신할 필요가 없다.
- **재시도 안전성 (멱등키)**: 답글·포스트 작성은 `Idempotency-Key`를 받는다. `idempotency_keys(user_id, idem_key)`를 생성보다 먼저, 같은 트랜잭션에서 INSERT하므로 같은 키의 동시 요청은 PK 잠금에서 기다렸다가 중복 키 오류를 받고, `FOR SHARE` 잠금 읽기로 처음 결과를 돌려준다 ([케이스 06](case-studies/06-create-retry-idempotency-key.md)). 좋아요·팔로우는 PK가 이미 중복을 막아 키가 필요 없다.
- Redis 갱신은 커밋 후(after-commit)에 수행한다. 롤백된 트랜잭션이 캐시를 오염시키지 않게 하기 위함이며, 캐시 갱신 실패는 무시해도 §3.2의 자가 치유(look-aside 재적재)로 복구된다.

### 컨텍스트 경계: engagement는 post의 데이터를 직접 건드리지 않는다

`posts.like_count`/`reply_count` 컬럼과 `cnt:post:{id}` 캐시는 **post 컨텍스트가 소유**한다. engagement는 이 값을 직접 UPDATE하거나 Redis에 HINCRBY하지 않고, post 컨텍스트가 노출하는 유스케이스 `UpdatePostCountsUseCase.incrementLikeCount/incrementReplyCount`(port.in)만 호출한다 — fanout이 user의 팔로워 수를 읽기 전용 port.in으로만 조회하는 것과 같은 경계 원칙을 **쓰기 방향**에도 적용한 것이다.

이 호출은 engagement의 `@Transactional` 메서드 안에서 이루어지지만 별도 트랜잭션을 열지 않는다(Spring 기본 전파 REQUIRED) — 좋아요 행 INSERT와 posts.like_count 증가가 **하나의 DB 트랜잭션**으로 원자적으로 커밋되거나 함께 롤백된다. post 컨텍스트의 유스케이스는 DB 증분 직후 자신의 도메인 이벤트(`PostCountsChangedEvent`)를 발행하고, post 자신의 리스너가 커밋 후 `cnt:post` 캐시를 갱신한다 — 이벤트를 누가 호출했는지(engagement)와 무관하게, Spring의 트랜잭션 동기화는 스레드에 바인딩된 현재 트랜잭션 기준이라 정확히 "좋아요+횟수 증가"가 다 커밋된 뒤에만 캐시가 갱신된다.

## 3.6 웹 서버 계층: 인증과 처리율 제한

API 진입 계층의 인증과 처리율 제한은 의도적으로 단순하게 두고, 교체 지점을 한 곳에 격리한다.

- **인증**: `X-USER-ID` 헤더를 신뢰하는 방식. 실제 서비스라면 JWT/세션이지만, 이 프로젝트가 검증하려는 대상(피드 아키텍처)이 아니므로 인터셉터에서 헤더 파싱만 수행한다. 인증 로직이 인터셉터 한 곳에 격리되어 있어 JWT로의 교체가 그 클래스 안에서 끝난다.
- **처리율 제한**: Redis `INCR` + `EXPIRE` 기반 고정 윈도 카운터 (`ratelimit:{userId}:{window}`). 사용자당 초당 N회 제한. 윈도 경계에서 순간적으로 한도의 2배까지 허용되는 한계가 있어, 정밀한 제어가 필요해지면 토큰 버킷이나 슬라이딩 윈도로 교체한다. Redis를 쓸 수 없으면 제한 없이 통과시킨다(fail-open) — 아래 §3.9.

## 3.7 주요 트레이드오프 기록

| 결정 | 대안 | 선택 이유 |
|------|------|-----------|
| 팔로우 관계를 MySQL 테이블로 | 그래프 DB | 필요한 질의가 1-hop(팔로워/팔로잉 목록, 팔로잉 중 celebrity)뿐이고 복합 인덱스로 해결된다. 친구 추천 같은 다중 hop 탐색이 생기면 그래프 저장소 도입 검토 |
| 단일 애플리케이션 + 바운디드 컨텍스트 | 처음부터 마이크로서비스 | 경계가 검증되기 전에 분산 비용(네트워크 호출, 분산 트랜잭션, 배포·관측)을 지지 않는다. 잘못 그은 서비스 경계는 분산 모놀리스가 된다. 대신 컨텍스트 간 통신을 포트/이벤트로 강제해 추출 비용을 낮춰 둠 ([05-msa-roadmap.md](05-msa-roadmap.md)) |
| Kafka | RabbitMQ, Redis Streams | ① authorId 파티션 키로 작성자별 순서 보장 ② 컨슈머 그룹으로 팬아웃 워커를 파티션 수만큼 수평 확장 ③ 이벤트가 소비 후에도 보존되어 오프셋을 되감아 재처리 가능 — 팬아웃 버그를 고친 뒤 과거 이벤트로 피드를 다시 채울 수 있다 |
| 피드 캐시에 postId만 저장 | 포스트 전체 저장 | 메모리 절약, 포스트 데이터 단일 원천 유지 |
| 최종적 일관성 허용 | 동기 팬아웃 | 발행 지연을 팔로워 수와 무관하게 유지. 피드 노출의 초 단위 지연은 제품 특성상 허용 |
| 횟수를 DB 컬럼 + Redis 이중 비정규화 | 매번 `COUNT(*)` | read-heavy 시스템에서 COUNT는 비싸다. 원천은 행(row)으로 유지하고 컬럼·캐시는 파생값으로 취급해 오차 자가 치유 |
| 좋아요/답글은 팬아웃 없음 | 횟수 변경 시 피드 캐시 갱신 | 피드에는 postId만 있으므로 조회 시 조립으로 충분. 갱신 폭증(포스트당 팔로워 수 × 좋아요 수) 방지 |

## 3.8 클린 아키텍처 적용

각 바운디드 컨텍스트(user / post / engagement / fanout / feed)는 아래 계층을 갖는다.

```
domain/        엔티티·도메인 규칙. 어떤 프레임워크에도 의존하지 않는 순수 Java
application/   유스케이스 구현 + 포트 정의
  port/in/     유스케이스 인터페이스 (컨트롤러가 호출)
  port/out/    저장소·캐시·이벤트 발행 인터페이스 (어댑터가 구현)
adapter/
  in/web/      REST 컨트롤러 (port/in 호출)
  in/messaging/ Kafka 컨슈머 (port/in 호출)
  out/         JPA·Redis·Kafka 구현체 (port/out 구현)
```

- 의존성 방향은 항상 **바깥 → 안** (`adapter → application → domain`).
- 컨텍스트 간에는 **다른 컨텍스트의 port/in 또는 이벤트**를 통해서만 접근한다. adapter나 domain을 직접 참조하지 않는다.
- 이 규칙은 ArchUnit 테스트로 강제한다 → 나중에 컨텍스트를 마이크로서비스로 추출할 때 경계가 이미 깨끗하다.

## 3.9 Redis 장애 시 동작 (캐시는 보조 저장소)

Redis는 캐시이므로 멈춰도 서비스는 느려질 뿐 동작해야 한다. 모든 Redis 접근은 `RedisGuard`(명령·연결 타임아웃 300ms + 서킷 브레이커: 최근 2초 실패율 50%, [케이스 14](case-studies/14-circuit-breaker-false-open.md))를 거치고, 기능별로 장애 시 동작을 정했다 ([케이스 07](case-studies/07-redis-outage-total-failure.md)).

| 기능 | Redis 장애 시 |
|------|---------------|
| 처리율 제한 | 통과 (fail-open) |
| look-aside 조회 | miss로 보고 DB 조회 |
| 캐시 채우기 | 건너뜀 |
| 캐시 갱신(증분·추가·무효화) | 키를 기억했다가 복구 후 DEL — 갱신을 놓친 캐시가 TTL 동안 틀린 값을 보이지 않게 |
| 피드 조회 | 팔로잉 전원의 글을 DB에서 keyset으로 조립(일시적 fanout-on-read). 동시 8개 상한, 초과 시 503 |
| 팬아웃 | DLT로 보내지 않고 복구까지 지수 백오프로 대기 (메시지 결함과 인프라 장애를 구분) |
| 헬스 체크 | readiness에서 제외 (readinessState + db) |

지표: `resilience4j.circuitbreaker.state{name=redis}`, `.not.permitted.calls`, `.failure.rate`, `newsfeed.redis.pending.invalidations` (관리 포트 8091의 `/actuator/metrics`).
