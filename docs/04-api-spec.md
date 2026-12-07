# 4. API 명세

## 공통 사항

- Base URL: `http://localhost:8080`
- 운영 엔드포인트(`/actuator/health/readiness`, `/actuator/metrics`)는 별도 관리 포트(기본 8091)에만 있다. 앱 포트에서는 404
  - 관리 포트 인증(HTTP Basic, [케이스 17](case-studies/17-management-port-auth.md)): `/actuator/health/**`는 열려 있다. 지표(`prometheus`, `metrics`, `info`)는 `monitor` 또는 `operator`, 나머지(DLT 포함)는 `operator`만. 자격 증명이 없거나 틀리면 401, 역할이 모자라면 403
- 인증: `X-USER-ID: {userId}` 헤더 (사용자 생성 API 제외 전부 필수)
- 처리율 제한 초과 시: `429 Too Many Requests`
- **멱등키** (`POST /api/posts`, `POST /api/posts/{postId}/replies`): `Idempotency-Key: {클라이언트가 만든 고유값}` 헤더를 보내면, 같은 키로 재시도한 요청은 새로 만들지 않고 처음 결과를 `201`로 그대로 돌려준다. 응답을 받지 못해 성공 여부를 모를 때(타임아웃 등) 같은 키로 안심하고 재시도하면 된다.
  - 키는 사용자별로 구분되고 24시간 보관된다. 그 뒤의 재시도는 새 요청으로 처리된다.
  - 같은 키를 다른 내용·다른 API에 쓰면 `422 IDEMPOTENCY_KEY_REUSED`, 빈 키나 100자 초과는 `400 INVALID_IDEMPOTENCY_KEY`.
  - 헤더는 선택이다. 없으면 요청마다 새로 만든다.
- 목록 API는 커서 페이지네이션이다. 응답의 `nextCursor`를 다음 요청의 `cursor`로 그대로 넘긴다.
  `nextCursor`는 **불투명 문자열**이며 클라이언트는 내부 형식을 해석하지 않는다. 정렬은 (작성시각, id) 역순이라
  같은 시각에 작성된 항목도 누락·중복 없이 넘어간다. 형식이 잘못된 커서는 `400 INVALID_CURSOR`.
- 오류 응답 형식:

```json
{
  "code": "USER_NOT_FOUND",
  "message": "사용자를 찾을 수 없습니다: 42"
}
```

## 4.1 사용자 (user 컨텍스트)

### 사용자 생성

```
POST /api/users
Content-Type: application/json

{ "username": "alice", "displayName": "Alice Kim" }
```

- 응답 `201 Created`

```json
{ "id": 1, "username": "alice", "displayName": "Alice Kim", "createdAt": "2026-07-06T12:00:00Z" }
```

- `409 Conflict`: username 중복

### 사용자 조회

```
GET /api/users/{userId}
```

- 응답 `200 OK` (위와 동일 형태 + `followerCount`, `followingCount`)
- `404 Not Found`

### 팔로우 / 언팔로우

```
POST   /api/users/{targetUserId}/follow     # 인증 사용자가 target을 팔로우
DELETE /api/users/{targetUserId}/follow
```

- 응답 `204 No Content`
- `400 Bad Request`: 자기 자신 팔로우
- `409 Conflict`: 이미 팔로우 중 (POST의 경우)
- 피드 반영은 비동기(정상 시 1초 이내): 팔로우한 사람의 지난 글이 들어오고, 언팔로우한 사람의 글이 빠진다

## 4.2 포스트 (post 컨텍스트)

### 포스트 발행

```
POST /api/posts
X-USER-ID: 1
Idempotency-Key: 6f1c2a0e-8d1b-4a51-9b5e-2f9a7c3d1e44   (선택)
Content-Type: application/json

{ "content": "첫 번째 포스트입니다." }
```

- 응답 `201 Created`

```json
{ "id": 100, "authorId": 1, "content": "첫 번째 포스트입니다.", "createdAt": "2026-07-06T12:34:56Z" }
```

- 유효성: content 1~500자

### 포스트 삭제

```
DELETE /api/posts/{postId}
X-USER-ID: 1
```

- 응답 `204 No Content` (멱등 — 이미 삭제한 글에 다시 요청해도 204)
- `403 NOT_POST_AUTHOR`: 작성자가 아님, `404 POST_NOT_FOUND`: 없는 글
- 삭제된 글은 피드·목록에서 빠지고 좋아요·답글 작성은 404. 피드 페이지 중간의 글이 삭제되면 `items`가 `size`보다 짧을 수 있으므로, 끝은 `nextCursor`가 `null`인지로 판단한다

### 특정 사용자의 포스트 목록

```
GET /api/users/{userId}/posts?cursor={nextCursor}&size=20
```

- 응답 `200 OK`

```json
{
  "items": [ { "id": 100, "authorId": 1, "content": "...", "createdAt": "..." } ],
  "nextCursor": "1720262096000_100"
}
```

## 4.3 좋아요 / 답글 (engagement 컨텍스트)

### 좋아요 / 좋아요 취소

```
POST   /api/posts/{postId}/like
DELETE /api/posts/{postId}/like
X-USER-ID: 2
```

- 응답 `204 No Content` (멱등 — 이미 좋아요한 포스트에 다시 POST해도 204)
- `404 Not Found`: 포스트 없음

### 답글 작성

```
POST /api/posts/{postId}/replies
X-USER-ID: 2
Idempotency-Key: 0b7e4d2c-5a93-4f1e-8c6d-3e2b1a9f7c50   (선택)
Content-Type: application/json

{ "content": "좋은 글이네요!" }
```

- 응답 `201 Created`

```json
{ "id": 500, "postId": 100, "authorId": 2, "content": "좋은 글이네요!", "createdAt": "2026-07-06T13:00:00Z" }
```

- 유효성: content 1~300자

### 답글 목록

```
GET /api/posts/{postId}/replies?cursor={nextCursor}&size=20
```

- 응답 `200 OK`: `{ "items": [...], "nextCursor": ... }` (작성 시각 역순)

## 4.4 뉴스피드 (feed 컨텍스트)

### 피드 조회

```
GET /api/feed?cursor={nextCursor}&size=20
X-USER-ID: 2
```

- 응답 `200 OK`
- `503 FEED_TEMPORARILY_UNAVAILABLE`: 피드 캐시(Redis) 장애 중 DB에서 피드를 조립하는 요청이 상한을 넘었을 때. 잠시 후 재시도한다

```json
{
  "items": [
    {
      "postId": 100,
      "content": "첫 번째 포스트입니다.",
      "createdAt": "2026-07-06T12:34:56Z",
      "author": { "id": 1, "username": "alice", "displayName": "Alice Kim" },
      "likeCount": 3,
      "replyCount": 1,
      "likedByMe": true
    }
  ],
  "nextCursor": "1720262096000_100"
}
```

- `cursor` 생략 시 최신부터, `nextCursor`가 `null`이면 마지막 페이지
- 내부 동작: 피드 캐시(push분) + celebrity 포스트(pull분) 병합, 확정된 페이지의 글만 본문·횟수·작성자를 파이프라인으로 조립하고 likedByMe는 PK IN 쿼리 1회 — [03-detailed-design.md](03-detailed-design.md) §3.4

## 4.5 내부 이벤트 (Kafka)

### `post-created` 토픽

```json
{ "postId": 100, "authorId": 1, "createdAt": 1720262096000 }
```

- 파티션 키: `authorId` (작성자별 순서 보장)
- 발행: Transactional Outbox 릴레이 (at-least-once — 컨슈머는 중복 수신에 멱등해야 한다)
- 헤더 `event-id`: outbox 행 id. 재전송돼도 같은 값이라 멱등하지 않은 컨슈머의 중복 제거 키로 쓴다
- 처리 실패: 백오프 재시도 후 `post-created.DLT`
- 컨슈머: 팬아웃 워커 (fanout 컨텍스트)

### `follow-changed` 토픽

```json
{ "followerId": 2, "followeeId": 1, "following": true }
```

- 파티션 키: `followerId`, 발행: Transactional Outbox 릴레이(at-least-once)
- 컨슈머: feed 컨텍스트 — `followerId`의 피드 캐시 무효화(순서·중복과 무관)
- 처리 실패: 백오프 재시도 후 `follow-changed.DLT`

### DLT 재처리 (관리 포트, `operator` 계정)

원인을 고친 뒤 DLT의 메시지를 원래 토픽으로 되돌린다 ([케이스 13](case-studies/13-dead-letter-replay.md)). 앱 포트에는 없다.

```
GET  :8091/actuator/deadletters                                  (Authorization: Basic operator:…)
POST :8091/actuator/deadletters/{topic}   {"max": 100}          (Authorization: Basic operator:…)
```

- `GET`: 재처리할 수 있는 토픽마다 남은 수(`count`)와 가장 오래된 10개(`oldest`: 파티션·오프셋·키·본문·재처리 횟수·원인 예외)
- `POST`: 최대 `max`개를 원래 토픽으로 보낸다. 응답 `{"topic", "replayed", "parked", "remaining"}`
  - 허용 토픽: `post-created`, `follow-changed`. 그 밖의 토픽이나 `max <= 0`이면 400
  - 실행을 시작한 시점에 쌓여 있던 메시지만 처리한다. 다시 실패해 돌아온 메시지는 다음 실행에서 처리한다
  - 재처리할 때마다 `dlt-replay-count` 헤더가 1씩 오른다. 3회(`newsfeed.dead-letter.max-replays`)에 닿은 메시지는 보내지 않고 보류(`parked`)한다
