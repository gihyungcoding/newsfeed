# Newsfeed — 대규모 뉴스피드 시스템 설계 & 구현

팔로우 기반 소셜 서비스의 홈 피드를 설계하고, **설계 문서로 끝내지 않고 실제로 동작하는 백엔드로 구현해 검증한** 프로젝트입니다.
피드 시스템의 핵심 문제인 **팬아웃 전략, 캐시 정합성, 컨텍스트 경계**를 Spring Boot · Redis · Kafka · MySQL로 풀었고, **클린 아키텍처 + 바운디드 컨텍스트**로 경계를 나눠 이후 마이크로서비스로 분리할 수 있게 해 두었습니다.

## 핵심 아이디어

| 주제 | 이 프로젝트의 답 |
|------|------------------|
| 피드를 언제 만드나? | **하이브리드 팬아웃** — 일반 사용자는 발행 시점에 팔로워 피드 캐시로 push(fanout-on-write), 팔로워가 임계값을 넘는 celebrity는 push를 생략하고 조회 시 pull(fanout-on-read)해 병합 |
| 발행이 느려지지 않으려면? | 발행 API는 DB 저장 + 이벤트 발행까지만 하고, 팬아웃은 **Kafka 컨슈머(워커)가 비동기**로 처리 (최종적 일관성) |
| 캐시는 어떻게 나누나? | 담는 대상이 아니라 **변경 특성**으로 나눈다 — 시간순 인덱스 / 불변 엔티티 / 멤버십 / 카운터. 변하는 방식이 다르면 갱신 전략도 달라야 하기 때문 |
| 캐시가 틀어지면? | DB 행이 원천(source of truth), 캐시와 횟수 컬럼은 파생값 → look-aside 재적재로 **자가 치유** |
| 경계는 어떻게 지키나? | **ArchUnit 테스트**가 계층 방향과 컨텍스트 간 접근을 빌드 단계에서 강제 |

## 아키텍처

```mermaid
flowchart LR
    Client[클라이언트] --> API

    subgraph App["Spring Boot (모듈러 모놀리스)"]
        API["웹 계층<br/>인증 · 처리율 제한"]
        subgraph Contexts["바운디드 컨텍스트"]
            User[user]
            Post[post]
            Engage[engagement]
            Fanout[fanout]
            Feed[feed]
        end
        API --> User & Post & Engage & Feed
    end

    Post -- "post-created" --> Kafka[[Kafka]]
    Kafka --> Fanout

    User & Post & Engage --> MySQL[(MySQL<br/>원천 데이터)]
    User & Post & Engage & Fanout & Feed --> Redis[(Redis<br/>변경 특성별 캐시)]
```

### 컨텍스트와 책임

| 컨텍스트 | 책임 | 소유하는 캐시 |
|----------|------|---------------|
| `user` | 사용자, 팔로우 관계 | `user:{id}` `cnt:user:{id}` `celebrity-followees:{id}` |
| `post` | 포스트 발행·조회, 좋아요/답글 **횟수의 소유자**, `post-created` 이벤트 발행 | `post:{id}` `author-posts:{id}` `cnt:post:{id}` |
| `engagement` | 좋아요, 답글 | `post-replies:{id}` |
| `fanout` | `post-created` 소비 → 팔로워 피드 캐시에 push (celebrity는 생략) | `feed:{id}` (쓰기) |
| `feed` | 뉴스피드 조회 — push분 + celebrity pull분 병합 | `feed:{id}` (읽기) |

컨텍스트끼리는 **서로의 `application.port.in`(공개 유스케이스)만** 호출할 수 있고, 실제 의존은 아래가 전부입니다.

```
engagement → post     GetPostsByIdsUseCase, UpdatePostCountsUseCase
fanout     → user     GetFollowCountsUseCase, GetFollowerIdsUseCase
feed       → user     GetCelebrityFolloweesUseCase, GetUserSummaryUseCase
feed       → post     GetPostsByIdsUseCase, GetRecentPostsByAuthorUseCase
feed       → engagement GetLikedPostIdsUseCase
user ⇢ (Kafka 토픽) ⇢ feed       ← follow-changed
post ⇢ (Kafka 토픽) ⇢ fanout     ← 클래스 의존 없음, 토픽 이름과 JSON 스키마만 공유
```

### 컨텍스트 내부 구조 (클린 아키텍처)

```
com.newsfeed.{context}/
├── domain/              순수 Java (Spring/JPA 의존 금지)
├── application/
│   ├── port/in/         유스케이스 인터페이스 — 다른 컨텍스트에 공개되는 유일한 계약
│   ├── port/out/        저장소·캐시·이벤트 발행 인터페이스
│   └── service/         유스케이스 구현
└── adapter/
    ├── in/web, in/messaging     REST 컨트롤러, Kafka 컨슈머
    └── out/persistence, redis, kafka, event    JPA / Redis / Kafka / Spring 이벤트 구현체
```

## 기술 스택

Java 21 · Spring Boot 4.1 · Spring Data JPA · Flyway · MySQL 8.4 · Redis 7.4 · Kafka 4.0 (KRaft) · ArchUnit · Testcontainers · Docker Compose

## 실행 방법

필요한 것: **JDK 21** (Gradle 실행에는 17+), **Docker**.

```bash
docker compose up -d --wait     # MySQL · Redis · Kafka 기동
./gradlew bootRun --args='--spring.profiles.active=local'   # API: http://localhost:8080, Actuator(헬스·지표): http://localhost:8091
```

> 8080이 이미 사용 중이면 `--args='--spring.profiles.active=local --server.port=8082'`. Actuator는 앱 포트와 분리된 관리 포트(`MANAGEMENT_PORT`, 기본 8091)에만 있다 — 내부망(LB 헬스 체크, 지표 수집기)에만 연다. 헬스 외에는 계정이 필요하다: 지표는 `monitor`, DLT 조회·재처리는 `operator`. 비밀번호는 `MANAGEMENT_MONITOR_PASSWORD`·`MANAGEMENT_OPERATOR_PASSWORD`(`{bcrypt}…` 형식)로 주고, 비워 두면 그 계정의 엔드포인트는 닫힌다. `local` 프로필은 개발용 값(`local-monitor`, `local-operator`)을 넣는다 ([케이스 17](docs/case-studies/17-management-port-auth.md)).

관측성(선택) — 지표·경보·대시보드:

```bash
docker compose --profile observability up -d   # Prometheus http://localhost:9090 (Alerts 탭), Grafana http://localhost:3000
```

앱의 관리 포트(8091)를 `monitor` 계정으로 수집한다. 대시보드 "Newsfeed — 장애 탐지"와 경보 규칙 9개가 자동으로 올라온다 ([케이스 08](docs/case-studies/08-failure-detection-observability.md)).

### 5분 데모

```bash
BASE=http://localhost:8080

# 1) 사용자 두 명 생성, bob이 alice를 팔로우
#    (DB가 비어 있다는 가정 — alice=1, bob=2. 이미 데이터가 있다면 응답의 id로 바꿔서 사용)
curl -s -X POST $BASE/api/users -H 'Content-Type: application/json' -d '{"username":"alice","displayName":"Alice"}'
curl -s -X POST $BASE/api/users -H 'Content-Type: application/json' -d '{"username":"bob","displayName":"Bob"}'
curl -s -X POST $BASE/api/users/1/follow -H 'X-USER-ID: 2'

# 2) alice가 포스트 발행 → Kafka → 팬아웃 워커가 bob의 피드 캐시에 push
curl -s -X POST $BASE/api/posts -H 'X-USER-ID: 1' -H 'Content-Type: application/json' -d '{"content":"첫 포스트"}'
docker exec newsfeed-redis redis-cli zrange feed:v2:2 0 -1 withscores  # 팬아웃 결과 직접 확인 (member는 19자리 postId)

# 3) bob의 뉴스피드 조회, 좋아요·답글 후 다시 조회
curl -s "$BASE/api/feed?size=20" -H 'X-USER-ID: 2'
curl -s -X POST $BASE/api/posts/1/like -H 'X-USER-ID: 2'
curl -s -X POST $BASE/api/posts/1/replies -H 'X-USER-ID: 2' -H 'Content-Type: application/json' -d '{"content":"좋은 글이네요"}'
curl -s "$BASE/api/feed?size=20" -H 'X-USER-ID: 2'    # likeCount=1, replyCount=1, likedByMe=true
```

### API 요약

| 메서드 | 경로 | 설명 |
|--------|------|------|
| POST | `/api/users` | 사용자 생성 (인증 불필요) |
| GET | `/api/users/{id}` | 사용자 조회 (+ 팔로워/팔로잉 수) |
| POST / DELETE | `/api/users/{id}/follow` | 팔로우 / 언팔로우 |
| POST | `/api/posts` | 포스트 발행 (`Idempotency-Key` 선택 — 재시도 안전) |
| DELETE | `/api/posts/{id}` | 포스트 삭제 (작성자만, 멱등) |
| GET | `/api/users/{id}/posts` | 작성자별 포스트 목록 (커서) |
| POST / DELETE | `/api/posts/{id}/like` | 좋아요 / 취소 (멱등) |
| POST / GET | `/api/posts/{id}/replies` | 답글 작성(`Idempotency-Key` 선택) / 목록 (커서) |
| GET | `/api/feed` | 뉴스피드 (커서) |

인증은 단순화를 위해 `X-USER-ID` 헤더를 사용합니다. 전체 명세는 [docs/04-api-spec.md](docs/04-api-spec.md).

## 테스트

```bash
./gradlew test      # Docker 필요 (Testcontainers가 MySQL·Redis·Kafka를 띄움)
```

**164개 테스트, 모두 통과.**

| 종류 | 대상 |
|------|------|
| 아키텍처 (ArchUnit) | 계층 방향, domain의 프레임워크 무의존, 컨텍스트 간 `port.in` 외 접근 금지 |
| 유스케이스 단위 (Mockito) | 팔로우·좋아요의 멱등성과 동시성 경합, 하이브리드 팬아웃 분기, 피드 병합·중복 제거·커서, look-aside 캐시/DB 폴백, 횟수 조립 |
| E2E (Testcontainers) | 발행 → Kafka → 팬아웃 → 피드 조회 전체 파이프라인, celebrity push 생략 + pull 병합, 좋아요·답글이 횟수와 `likedByMe`에 반영 |
| 시간·경계 시나리오 | 캐시 TTL 만료 후의 쓰기·재구성(키 삭제로 재현), 같은 밀리초 항목의 페이지 경계(created_at 정렬로 재현) |
| 장애 주입·중복 전달 | Kafka 발행 1회 실패 후에도 팔로워 피드 도착(outbox 재시도), 릴레이가 브로커 응답을 기다리는 동안에도 글 작성·팔로우가 막히지 않음, 팬아웃 반복 실패 시 DLT 적재와 원인 수정 후 재처리(재실패 메시지 반복 방지·횟수 한도), 같은 이벤트 재처리·상한 밖 지연 중복에도 피드 불변 |
| 재시도 안전성 | 같은 Idempotency-Key의 순차·동시 재시도에 글·답글 1개, 키를 다른 본문에 재사용하면 422 |
| 동시 쓰기 | 같은 사용자·같은 글에 8개 스레드가 팔로우·좋아요·답글을 몰아도 500 없음, 횟수 컬럼이 실제 행 수와 일치 |
| Redis 장애 | 테스트 Redis를 실제로 `docker pause`한 채 API 정상 응답, 복구 후 장애 중 글의 팬아웃·갱신을 놓친 캐시 정리, 팬아웃이 DLT로 버려지지 않음 |

테스트 밖의 측정·장애 주입 도구도 저장소에 있습니다.

- `perf/` — k6 피드 조회 부하 테스트, 요청당 Redis 명령·SQL 수 집계 ([케이스 03](docs/case-studies/03-feed-read-path-round-trips.md))
- `fault-injection/detect.sh` — 배경 트래픽을 흘리며 Redis·Kafka 장애를 주입하고, Prometheus 경보가 울리기까지(탐지 시간)와 복구 후 해제까지를 측정 ([케이스 08](docs/case-studies/08-failure-detection-observability.md))
- `fault-injection/redis-down.sh` — Redis를 멈추거나(`stop`) 동결(`pause`)한 채 주요 API의 응답과 복구 후 반영 여부 확인 ([케이스 07](docs/case-studies/07-redis-outage-total-failure.md))
- `GET/POST :8091/actuator/deadletters` (`operator` 계정) — DLT에 쌓인 메시지 확인과 원래 토픽으로 재처리(토픽 허용 목록, 실행 시작 시점까지만, 3회 넘으면 보류) ([케이스 13](docs/case-studies/13-dead-letter-replay.md))
- `perf/redis-blip.sh` — 조회 부하 중 Redis를 잠깐(기본 0.5초) 또는 길게 멈추고 실패 수·서킷 열림 시간을 측정 ([케이스 14](docs/case-studies/14-circuit-breaker-false-open.md))
- `perf/rebuild-load.sh` — 피드 캐시가 비었거나(cold) 글·팔로우 변경이 섞일 때(churn)의 처리량·지연·재구성 수·커넥션 풀 대기 ([케이스 14](docs/case-studies/14-circuit-breaker-false-open.md))
- `fault-injection/kafka-down.sh` — 브로커를 내린 채 글을 쓰고 복구 후 팔로워 피드 도착 여부 확인, 앱 강제 종료 옵션 ([케이스 05](docs/case-studies/05-post-created-event-loss.md))
- `fault-injection/kafka-outage-writes.sh` — 브로커를 멈추거나(`stop`) 동결(`pause`)한 동안 글 작성을 계속 보내 응답 시간 분포와 실패 수 측정 ([케이스 16](docs/case-studies/16-outbox-relay-gap-lock.md))

## 케이스 스터디

문제를 발견한 경로(셀프 리뷰·측정·장애 주입), 재현, 원인, 고려한 선택지, 결정, 결과, 재발 방지까지 기록합니다. 재현 테스트는 수정 전 실패 상태로 먼저 커밋해 두었습니다.

| # | 주제 | 발견 경로 | 핵심 |
|---|------|-----------|------|
| [01](docs/case-studies/01-collection-cache-partial-regeneration.md) | 만료된 컬렉션 캐시가 1건짜리 목록으로 되살아남 | 셀프 리뷰 → 재현 테스트 | 컬렉션 캐시의 완전성 불변식("추가는 있을 때만, 채우기는 없을 때만·용량만큼"), Lua 원자화, 팬아웃이 활성 사용자에게만 쓰는 부수 효과 |
| [02](docs/case-studies/02-same-millisecond-pagination.md) | 같은 밀리초에 작성된 글이 페이지 경계에서 사라짐 | 셀프 리뷰 → 재현 테스트 | (작성시각, id) 복합 커서, InnoDB 암묵적 PK와 인덱스 방향, Redis 동점 멤버 사전순 정렬, 캐시 키 버전으로 무중단 포맷 전환 |
| [03](docs/case-studies/03-feed-read-path-round-trips.md) | 피드 한 페이지에 Redis 왕복 129번, DB 쿼리 21번 | k6 부하 테스트 측정 | 참조로 자른 뒤 본문 조회(late hydration), 종류별 파이프라인, 부정 결과를 담지 못하는 캐시 제거, 파이프라인과 전용 커넥션 풀 — 101 → 557 RPS, p95 247 → 70ms |
| [04](docs/case-studies/04-celebrity-followees-per-request-join.md) | 피드를 열 때마다 실행되던 celebrity 판정 조인 | 케이스 03 측정의 잔여 항목 | stale의 영향 범위 분석(과다는 중복 제거, 누락은 TTL만큼 지연), 빈 결과를 캐싱하는 형태 선택, 우연히 통과하는 무효화 테스트 — 조인이 피드 QPS가 아닌 활성 사용자/TTL에 비례 |
| [05](docs/case-studies/05-post-created-event-loss.md) | 브로커가 잠깐 내려간 사이 쓴 글이 팔로워 피드에 영영 들어가지 않음 | 장애 주입 | "유실 확률이 낮다"는 판단의 검증(상관된 장애, 요청 77초 블록), dual write와 Transactional Outbox(SKIP LOCKED 릴레이, MANDATORY 전파), 소비 측 백오프 재시도 + DLT |
| [06](docs/case-studies/06-create-retry-idempotency-key.md) | 응답을 못 받은 클라이언트가 재시도하면 같은 글이 두 번 올라감 | 케이스 05 리뷰 → 재현 테스트 | 메시지 중복과 요청 중복의 구분, 멱등키를 리소스와 같은 트랜잭션에 먼저 INSERT해 동시 요청을 PK 잠금으로 직렬화, REPEATABLE READ 스냅샷과 FOR SHARE 잠금 읽기 |
| [07](docs/case-studies/07-redis-outage-total-failure.md) | 캐시(Redis)가 멈추면 서비스 전체가 멈춤 | 장애 주입 | 60초 기본 타임아웃과 첫 관문(처리율 제한)·헬스 체크의 숨은 의존, 기능별 장애 시 동작(fail-open·DB 대체·bulkhead), 서킷 브레이커, 갱신을 놓친 캐시는 복구 후 삭제, 메시지 결함과 인프라 장애의 재시도 정책 분리 |
| [08](docs/case-studies/08-failure-detection-observability.md) | 장애를 고쳤지만 장애가 났다는 것을 알 방법이 없음 | 케이스 05·07 리뷰 → 장애 주입으로 탐지 시간 측정 | 장애 유형별 가장 이른 신호 선택(건수 대신 가장 오래된 미발행 이벤트 나이), 증상에만 경보, 진동하는 서킷 상태와 `for` 조건의 결함, 탐지 24초(Redis)·40초(Kafka) |
| [09](docs/case-studies/09-post-deletion-spread-copies.md) | 이미 수천 곳에 복사된 글을 지우는 문제 | 설계 검토 → 명세 테스트 | 역팬아웃 대신 읽을 때 거르기, look-aside 채우기와 경쟁하지 않는 삭제 표시(tombstone), 페이지 중간 삭제와 커서 |
| [10](docs/case-studies/10-follow-change-existing-feed.md) | 팔로우를 바꿔도 이미 만들어진 피드가 그대로임 | 알려진 한계 → 재현 테스트 | 증분 갱신 대신 무효화+재구성(순서·중복 무관), outbox로 순환 의존 회피, 낡은 재구성을 막는 무효화 토큰 |
| [11](docs/case-studies/11-rebuild-vs-new-post-race.md) | 피드를 재구성하는 사이에 올라온 글이 빠짐 | 케이스 10에서 감수한 한계 → 재현 테스트 | "없으면 재구성이 채운다"는 전제의 시점 분석, 케이스 10의 토큰을 재구성 표시로 확장(비활성 팔로워에게는 키를 만들지 않음), 팬아웃 스크립트 비용 측정 |
| [12](docs/case-studies/12-author-posts-replies-rebuild-race.md) | celebrity 글과 답글 캐시에도 남아 있던 재구성 경쟁 | 케이스 11에서 범위 밖으로 둔 한계 → 재현 테스트 | 커밋 직후 동기 갱신이라 피드보다 창이 열리기 쉬움, 캐시별 복사 대신 공통 완전성 규칙으로 올림, 재시도 여부를 캐시 성격에 따라 다르게 |
| [13](docs/case-studies/13-dead-letter-replay.md) | DLT에 쌓인 메시지를 되돌릴 방법이 없음 | 케이스 05·08의 남은 과제 → 재현 테스트 | 재처리 안전성은 컨슈머 성질(순서 무관·멱등)로 판단해 토픽 허용 목록, 시작 시점 끝 오프셋으로 재실패 반복 차단, 헤더로 재처리 횟수를 이어 한도 후 보류 |
| [14](docs/case-studies/14-circuit-breaker-false-open.md) | Redis가 0.5초 멈췄는데 5초간 503이 쏟아짐 | 재구성 부하 측정의 기준선 이상 → 장애 주입 재현 | 건수 기준 창은 트래픽이 늘면 짧아짐, 시간 기준 창으로 순간 정지와 장애를 구분(감지 0.4→2.2초의 대가를 측정), 보호 장치의 "켜지지 말아야 할 때" 시험 — 순간 정지 시 실패 5,871 → 3건 |
| [15](docs/case-studies/15-concurrent-counter-write-deadlock.md) | 같은 사용자·같은 글에 동시에 쓰면 500 | 케이스 14 측정 중 로그 → 재현 테스트 → 같은 구조 검색 | 외래 키 검사의 공유 잠금과 횟수 UPDATE의 잠금 업그레이드 데드락(애플리케이션 문장 순서만 맞춘 기존 예방이 틀렸던 이유), 부모 행 선잠금, 읽은 뒤 지우는 파생 삭제, 테스트로 필요성을 보일 수 없는 잠금은 빼기 — 인기 글 답글 동시 작성 시 500 70% → 0 |
| [16](docs/case-studies/16-outbox-relay-gap-lock.md) | 브로커가 멈추면 글 작성이 커넥션 풀째 멈춤 | 커넥션 풀 대기 조사 → 요청 종류별 측정 → 잠금 대기 표본 → 장애 주입 | REPEATABLE READ의 잠그는 읽기가 테이블 끝 간격까지 잠가 큐 테이블의 모든 INSERT를 막음(행 잠금만 센 케이스 05의 전제), 릴레이만 READ COMMITTED, 요청 1건짜리 장애 주입의 한계, 효과가 없던 평상시 풀 압박과 측정 환경(CPU 포화)의 한계 — 브로커 20초 정지 중 글 작성 실패 42~66건 → 0 |
| [17](docs/case-studies/17-management-port-auth.md) | "내부망 전용" 관리 포트가 같은 망의 누구에게나 DLT 재처리를 허용 | 케이스 13의 감수 항목 재검증 → 소켓 바인딩 확인 → LAN 주소로 호출 | 포트 분리는 노출 위치를 정할 뿐 접근 제어가 아님, 읽기 전용 입구에 쓰기 작업이 들어오면 보호 수준을 다시 봐야 함, 역할별 Basic 인증(헬스 열림·지표 monitor·나머지 operator), 앱 포트 API와 체인 분리, 비밀번호 누락 시 닫힘, 인증 실패를 0으로 읽던 측정 스크립트 — 자격 증명 없는 DLT 재처리 200 → 401 |

## 개발 중 실제로 겪고 해결한 문제들

| 문제 | 원인 | 해결 |
|------|------|------|
| 피드 페이지네이션이 항상 같은 페이지 반환 | cursor(13자리 epoch millis)에서 `1e-6`을 빼는 방식이 `double` 유효자릿수 한계로 반올림되어 "제외"가 무력화 | 정수 score 간격(1)의 절반인 `0.5`로 수정 + 회귀 테스트. 이후 [케이스 02](docs/case-studies/02-same-millisecond-pagination.md)의 복합 커서가 경계를 double 범위로 표현하지 않게 되면서 우회 자체가 사라짐 |
| Redis 파이프라인 `ClassCastException` | `RedisCallback`에서 커넥션을 `StringRedisConnection`으로 캐스팅 — Actuator 관측 계측이 커넥션을 프록시로 감싸 캐스팅 불가 | 커넥션을 직접 다루지 않는 `SessionCallback` + `RedisOperations`로 교체 |
| 컨텍스트 경계 누수 | `fanout`이 `user.domain.FollowCounts`를 직접 참조 (port.in 반환 타입도 공개 계약의 일부) | ArchUnit이 검출 → 반환 타입을 `int`/전용 뷰 레코드로 좁힘, 규칙 보강 |
| 좋아요를 눌러도 횟수가 0 | `Post`에 박제된 횟수가 TTL 1시간짜리 콘텐츠 캐시에 같이 담겨 갱신 안 됨 | 불변 콘텐츠(`Post`)와 가변 횟수(`PostCounts`)를 별도 캐시로 분리 |
| 앱 부팅 실패 (`ConflictingBeanDefinitionException`) | 두 컨텍스트에 같은 이름의 `SpringEventPublisherAdapter` | 컨텍스트 접두어로 클래스명 구분 |
| 동시 중복 팔로우 시 횟수 이중 증가 위험 | 복합키 엔티티의 `save()`가 INSERT가 아닌 merge로 동작 | `Persistable.isNew()=true` + `saveAndFlush`. 동시 요청의 데드락은 이때의 예방(UPDATE 순서 맞추기)으로 막히지 않았다 → [케이스 15](docs/case-studies/15-concurrent-counter-write-deadlock.md) |

## 알려진 한계와 다음 단계

- **관리 포트 인증은 평문 HTTP 위의 Basic**: 역할별 계정으로 막지만, 전송 구간 암호화(TLS·mTLS)와 감사 로그, 비밀번호 대입 제한은 아직 없습니다 → [케이스 17](docs/case-studies/17-management-port-auth.md) §7
- **분산 트레이싱·알림 라우팅(Alertmanager) 없음** → [케이스 08](docs/case-studies/08-failure-detection-observability.md) §5
- **커넥션 풀 크기 미검증**: 글·팔로우 변경이 몰리면 풀 대기가 쌓이지만, 노트북 한 대에서 측정하면 CPU가 포화돼 풀 문제와 구분되지 않습니다. DB·앱·부하기를 분리해 다시 재야 합니다 → [케이스 16](docs/case-studies/16-outbox-relay-gap-lock.md) §7
- celebrity 포스트의 **깊은 페이지네이션 미지원** (`author-posts` 캐시는 최근 100개) → [docs/03-detailed-design.md §3.4](docs/03-detailed-design.md)
- 인증은 헤더 신뢰 방식, 처리율 제한은 고정 윈도 — 각각 JWT / 토큰 버킷으로 교체 지점이 한 곳에 격리되어 있음
- 이미지·비디오(CDN), 알림, 랭킹, 다중 리전은 범위 밖
- **마이크로서비스 분리**: Gradle 멀티모듈 → 팬아웃 워커(인바운드가 Kafka뿐이라 첫 추출 대상) → 나머지 서비스 → DB 분리 순서의 로드맵

## 문서

| 문서 | 내용 |
|------|------|
| [01-requirements](docs/01-requirements.md) | 요구사항, 규모 추정 |
| [02-high-level-design](docs/02-high-level-design.md) | 개략적 설계, 발행/조회 시퀀스 |
| [03-detailed-design](docs/03-detailed-design.md) | 팬아웃 전략, 캐시 분류와 갱신 전략, 트레이드오프, 구현 확정 사항 |
| [04-api-spec](docs/04-api-spec.md) | REST API · Kafka 이벤트 명세 |
| [05-msa-roadmap](docs/05-msa-roadmap.md) | 마이크로서비스 분리 로드맵, 분리 시 outbox의 위치 |
