# Newsfeed — 대규모 뉴스피드 시스템 설계 & 구현

팔로우 기반 소셜 서비스의 홈 피드를 설계하고, **실제로 동작하는 백엔드로 구현해 검증한** 프로젝트입니다.
**팬아웃 전략, 캐시 정합성, 이벤트 전달 보장**을 Spring Boot · Redis · Kafka · MySQL로 풀었고, 클린 아키텍처 + 바운디드 컨텍스트로 경계를 나눠 마이크로서비스로 분리할 수 있게 해 두었습니다.

구현 뒤에는 부하 테스트, 장애 주입, 셀프 리뷰로 **결함 17건을 찾아 고쳤습니다.** 각 건은 수정 전에 실패하는 재현 테스트를 먼저 커밋하고, 같은 조건에서 고치기 전과 후를 측정해 [케이스 스터디](#케이스-스터디)로 남겼습니다.

## 측정 요약

상세 조건과 원본 결과는 각 케이스 스터디와 `perf/results/`에 있습니다.

| 영역 | 측정 상황 | 개선 전 | 개선 후 | 케이스 |
|------|-----------|---------|---------|--------|
| 조회 성능 | 피드 조회 처리량 | 101 RPS | **557 RPS** (5.5배) | [03](docs/case-studies/03-feed-read-path-round-trips.md) |
| 조회 성능 | 피드 조회 지연 p95 | 247ms | **70ms** | [03](docs/case-studies/03-feed-read-path-round-trips.md) |
| 조회 성능 | 피드 한 페이지의 Redis 왕복 | 약 129번 | **약 10번** | [03](docs/case-studies/03-feed-read-path-round-trips.md) |
| 조회 성능 | 피드 조회 1건의 SQL (p95) | 2.0개 (70ms) | **1.01개** (59ms) | [04](docs/case-studies/04-celebrity-followees-per-request-join.md) |
| Redis 장애 | 장애 중 피드 조회 | 60초 대기 후 500 | **200**, 서킷이 열린 뒤 0.03초 (DB 대체) | [07](docs/case-studies/07-redis-outage-total-failure.md) |
| Redis 장애 | 0.5초 순간 정지 중 실패한 조회 | 5,871건 (39%) | **3건** | [14](docs/case-studies/14-circuit-breaker-false-open.md) |
| Kafka 장애 | 브로커 정지 중 글 작성 응답 | 77초, 복구 후에도 피드에 유실 | **0.2초**, 복구 후 도착 | [05](docs/case-studies/05-post-created-event-loss.md) |
| Kafka 장애 | 브로커 20초 정지 중 연속 글 작성 실패 | 약 92건 중 42~66건, 최대 51초 | **0건**, 최대 61ms | [16](docs/case-studies/16-outbox-relay-gap-lock.md) |
| 동시성 | 인기 글에 답글 동시 작성 시 500 | 70% | **0%** | [15](docs/case-studies/15-concurrent-counter-write-deadlock.md) |
| 탐지 | 장애 발생 → 경보 | 알 수단 없음 | **24초** (Redis), **40초** (Kafka) | [08](docs/case-studies/08-failure-detection-observability.md) |

**대가로 치른 것도 함께 측정했습니다.**
- 순간 정지를 장애로 오판하지 않게 바꾸자, 진짜 Redis 장애의 감지가 0.4초에서 2.2초로 늦어졌습니다([14](docs/case-studies/14-circuit-breaker-false-open.md)).
- 재구성 경쟁을 막는 팬아웃 스크립트는 피드 키가 없는 팔로워 1,000명 기준 0.5~0.7ms에서 1.1ms로 늘었습니다([11](docs/case-studies/11-rebuild-vs-new-post-race.md)).

**측정 환경의 한계.** 앱, DB, Redis, Kafka, 부하 발생기를 노트북 한 대에서 돌렸습니다. 절대값보다 같은 조건에서 비교한 전후 차이로 읽어야 합니다. 커넥션 풀 크기는 측정 중 CPU가 포화돼 판단하지 못했습니다([16](docs/case-studies/16-outbox-relay-gap-lock.md) §7).

## 케이스 스터디

각 문서는 발견 경로 → 재현 → 원인 → 선택지 → 결정 → 결과 → 감수한 것 → 재발 방지 순서입니다. 운영 사고가 아니라 측정·장애 주입·셀프 리뷰로 찾은 것이며, 발견 경로를 그대로 적었습니다.

**먼저 읽을 3건**
- [03 피드 조회 경로](docs/case-studies/03-feed-read-path-round-trips.md) — 병목을 측정으로 좁히고, 캐시를 더하는 대신 하나를 없애 5.5배
- [05 이벤트 유실](docs/case-studies/05-post-created-event-loss.md) — "유실 확률이 낮다"던 판단을 장애 주입으로 반증하고 Transactional Outbox로
- [16 아웃박스 간격 잠금](docs/case-studies/16-outbox-relay-gap-lock.md) — 05의 전제가 틀렸음을 잠금 대기 표본으로 찾음. 개선되지 않은 지표까지 기록

### 조회 성능

| # | 문제 | 발견 | 핵심 판단 → 결과 |
|---|------|------|------------------|
| [03](docs/case-studies/03-feed-read-path-round-trips.md) | 피드 한 페이지에 Redis 왕복 129번, DB 쿼리 21번 | k6 부하 측정 | 참조로 먼저 자르고 본문은 나중에(late hydration), 종류별 파이프라인, 부정 결과를 못 담는 캐시는 제거 → 101 → 557 RPS |
| [04](docs/case-studies/04-celebrity-followees-per-request-join.md) | 피드를 열 때마다 도는 celebrity 판정 조인 | 03 측정의 잔여 항목 | stale의 영향 범위(과다는 중복 제거, 누락은 TTL만큼 지연)를 따져 빈 결과까지 캐싱 → 조인이 QPS가 아닌 활성 사용자/TTL에 비례 |

### 이벤트 전달

| # | 문제 | 발견 | 핵심 판단 → 결과 |
|---|------|------|------------------|
| [05](docs/case-studies/05-post-created-event-loss.md) | 브로커가 내려간 사이 쓴 글이 피드에 영영 안 들어감 | 장애 주입 | 유실은 확률이 아니라 상관된 장애. Transactional Outbox(SKIP LOCKED 릴레이) + 소비 측 백오프·DLT → 77초 블록·유실 → 0.2초·도착 |
| [13](docs/case-studies/13-dead-letter-replay.md) | DLT에 쌓인 메시지를 되돌릴 수단이 없음 | 05·08의 남은 과제 | 재처리 안전성은 컨슈머 성질(순서 무관·멱등)로 판단해 토픽 허용 목록, 시작 시점 끝 오프셋으로 재실패 반복 차단, 횟수 한도 후 보류 |
| [16](docs/case-studies/16-outbox-relay-gap-lock.md) | 브로커가 멈추면 글 작성이 커넥션 풀째 멈춤 | 풀 대기 조사 → 잠금 대기 표본 | REPEATABLE READ의 잠그는 읽기가 테이블 끝 간격까지 잠가 모든 INSERT를 막음(05가 행 잠금만 셈), 릴레이만 READ COMMITTED → 실패 42~66건 → 0 |

### 캐시 정합성

| # | 문제 | 발견 | 핵심 판단 → 결과 |
|---|------|------|------------------|
| [01](docs/case-studies/01-collection-cache-partial-regeneration.md) | 만료된 컬렉션 캐시가 1건짜리 목록으로 되살아남 | 셀프 리뷰 | 완전성 불변식 "추가는 있을 때만, 채우기는 없을 때만·용량만큼"을 Lua로 원자화 |
| [02](docs/case-studies/02-same-millisecond-pagination.md) | 같은 밀리초에 쓴 글이 페이지 경계에서 사라짐 | 셀프 리뷰 | (작성시각, id) 복합 커서, Redis 동점 정렬 규칙, 캐시 키 버전으로 무중단 포맷 전환 |
| [09](docs/case-studies/09-post-deletion-spread-copies.md) | 수천 곳에 복사된 글을 지우는 문제 | 설계 검토 | 역팬아웃 대신 읽을 때 거르기, look-aside 채우기와 경쟁하지 않는 삭제 표시(tombstone) |
| [10](docs/case-studies/10-follow-change-existing-feed.md) | 팔로우를 바꿔도 기존 피드가 그대로 | 알려진 한계 | 증분 갱신 대신 무효화 + 재구성(순서·중복 무관), 낡은 재구성을 막는 무효화 토큰 |
| [11](docs/case-studies/11-rebuild-vs-new-post-race.md) | 피드 재구성 사이에 올라온 글이 빠짐 | 10에서 감수한 한계 | "없으면 재구성이 채운다"는 전제의 시점 분석, 토큰을 재구성 표시로 확장, 스크립트 비용 측정 |
| [12](docs/case-studies/12-author-posts-replies-rebuild-race.md) | celebrity 글·답글 캐시에도 남은 재구성 경쟁 | 11에서 범위 밖으로 둔 한계 | 캐시별 복사 대신 공통 완전성 규칙으로 올림, 재시도 여부는 캐시 성격에 따라 |

### 장애 대응과 관측

| # | 문제 | 발견 | 핵심 판단 → 결과 |
|---|------|------|------------------|
| [07](docs/case-studies/07-redis-outage-total-failure.md) | 캐시(Redis)가 멈추면 서비스 전체가 멈춤 | 장애 주입 | 60초 기본 타임아웃과 처리율 제한·헬스 체크의 숨은 의존, 기능별 장애 동작(fail-open·DB 대체·bulkhead), 서킷 브레이커 → 60초 후 500 → 200 |
| [08](docs/case-studies/08-failure-detection-observability.md) | 고친 장애가 났다는 걸 알 방법이 없음 | 05·07 리뷰 | 건수 대신 가장 오래된 미발행 이벤트 나이처럼 가장 이른 신호, 증상에만 경보 → 탐지 24초·40초 |
| [14](docs/case-studies/14-circuit-breaker-false-open.md) | Redis가 0.5초 멈췄는데 5초간 503 | 재구성 부하 기준선의 이상 | 건수 창은 트래픽이 늘면 짧아짐 → 시간 창. 감지 지연(0.4 → 2.2초)의 대가를 측정 → 실패 5,871 → 3건 |

### 동시성과 재시도

| # | 문제 | 발견 | 핵심 판단 → 결과 |
|---|------|------|------------------|
| [06](docs/case-studies/06-create-retry-idempotency-key.md) | 응답을 못 받은 클라이언트가 재시도하면 글이 두 번 | 05 리뷰 | 메시지 중복과 요청 중복의 구분, 멱등키를 리소스와 같은 트랜잭션에 먼저 INSERT해 PK 잠금으로 직렬화 |
| [15](docs/case-studies/15-concurrent-counter-write-deadlock.md) | 같은 사용자·같은 글에 동시에 쓰면 500 | 14 측정 중 로그 | 외래 키 검사의 공유 잠금과 횟수 UPDATE의 잠금 업그레이드 데드락, 부모 행 선잠금, 필요를 보일 수 없는 잠금은 빼기 → 500 70% → 0 |

### 보안과 운영

| # | 문제 | 발견 | 핵심 판단 → 결과 |
|---|------|------|------------------|
| [17](docs/case-studies/17-management-port-auth.md) | "내부망 전용" 관리 포트가 누구에게나 DLT 재처리를 허용 | 13의 감수 항목 재검증 | 포트 분리는 노출 위치일 뿐 접근 제어가 아님, 역할별 인증(헬스 열림·지표 monitor·나머지 operator), 비밀번호가 없으면 닫힘 → 무인증 재처리 200 → 401 |

## 핵심 설계 결정

| 주제 | 이 프로젝트의 답 |
|------|------------------|
| 피드를 언제 만드나? | **하이브리드 팬아웃** — 일반 사용자는 발행 시점에 팔로워 피드 캐시로 push(fanout-on-write), 팔로워가 임계값을 넘는 celebrity는 push를 생략하고 조회 시 pull(fanout-on-read)해 병합 |
| 발행이 느려지지 않으려면? | 발행 API는 글과 이벤트를 **같은 DB 트랜잭션**에 기록(Transactional Outbox)하는 데까지만 하고, 팬아웃은 **Kafka 컨슈머(워커)가 비동기**로 처리 (최종적 일관성) |
| 캐시는 어떻게 나누나? | 담는 대상이 아니라 **변경 특성**으로 나눈다 — 시간순 인덱스 / 불변 엔티티 / 멤버십 / 카운터. 변하는 방식이 다르면 갱신 전략도 달라야 하기 때문 |
| 캐시가 틀어지면? | DB 행이 원천(source of truth), 캐시와 횟수 컬럼은 파생값 → look-aside 재적재로 **자가 치유** |
| 캐시가 죽으면? | Redis는 서킷 브레이커 뒤에 두고, 기능별로 장애 동작을 정한다 — 조회는 DB로 대체(동시 실행 상한), 처리율 제한은 통과, 갱신을 놓친 캐시는 복구 후 삭제 |
| 경계는 어떻게 지키나? | **ArchUnit 테스트**가 계층 방향과 컨텍스트 간 접근을 빌드 단계에서 강제 |

## 아키텍처

```mermaid
flowchart LR
    Client[클라이언트] --> API

    subgraph App["Spring Boot 앱 하나 (모듈러 모놀리스)"]
        API["웹 계층<br/>인증 · 처리율 제한 · 멱등키"] --> Svc["user · post · engagement · feed<br/>바운디드 컨텍스트"]
        Relay["outbox 릴레이<br/>폴링 · SKIP LOCKED"]
        Fanout["fanout 워커<br/>팔로워 피드에 push"]
        Inval["feed<br/>피드 무효화"]
        Mgmt["관리 포트 :8091<br/>헬스 · 지표 · DLT 재처리"]
    end

    Svc -- "데이터 + outbox 행<br/>같은 트랜잭션" --> MySQL[("MySQL<br/>원천 데이터 · outbox")]
    Svc -- "조회·갱신" --> Redis[("Redis<br/>변경 특성별 캐시<br/>서킷 브레이커 뒤")]
    MySQL -- "미발행 이벤트" --> Relay
    Relay --> Kafka[["Kafka<br/>+ 토픽별 DLT"]]
    Kafka -- "post-created" --> Fanout
    Kafka -- "follow-changed" --> Inval
    Fanout --> Redis
    Inval --> Redis
    Mgmt -. "DLT → 원래 토픽" .-> Kafka
    Prometheus["Prometheus · Grafana"] -. "수집" .-> Mgmt
```

- **쓰기 경로:** 글 작성은 글 행과 `post-created` outbox 행을 한 트랜잭션에 쓰고 응답합니다. 릴레이가 Kafka로 발행하고, fanout 워커가 팔로워들의 피드 캐시에 push합니다. 팔로우 변경도 같은 방식으로 `follow-changed`를 내고, feed가 그 팔로워의 피드 캐시를 무효화합니다.
- **읽기 경로:** feed는 push된 피드 캐시와 celebrity의 최근 글(pull)을 병합하고, 본문·횟수·작성자는 파이프라인으로 한 번에 채웁니다. Redis가 없으면 DB에서 조립합니다.
- **실패 경로:** 소비 실패는 백오프 재시도 뒤 토픽별 DLT로 갑니다. 원인을 고친 뒤 관리 포트에서 원래 토픽으로 되돌립니다.

### 컨텍스트와 책임

| 컨텍스트 | 책임 | 소유하는 캐시 |
|----------|------|---------------|
| `user` | 사용자, 팔로우 관계, `follow-changed` 이벤트 발행 | `user:{id}` `cnt:user:{id}` `celebrity-followees:{id}` |
| `post` | 포스트 발행·조회·삭제, 좋아요/답글 **횟수의 소유자**, `post-created` 이벤트 발행 | `post:{id}` `author-posts:{id}` `cnt:post:{id}` |
| `engagement` | 좋아요, 답글 | `post-replies:{id}` |
| `fanout` | `post-created` 소비 → 팔로워 피드 캐시에 push (celebrity는 생략) | `feed:{id}` (쓰기) |
| `feed` | 뉴스피드 조회 — push분 + celebrity pull분 병합, `follow-changed` 소비 → 피드 무효화 | `feed:{id}` (읽기) |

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

### 기술 스택

Java 21 · Spring Boot 4.1 · Spring Data JPA · Flyway · MySQL 8.4 · Redis 7.4 · Kafka 4.0 (KRaft) · Resilience4j · Spring Security(관리 포트) · Micrometer · Prometheus · Grafana · ArchUnit · Testcontainers · k6 · Docker Compose

## 테스트 전략

```bash
./gradlew test      # Docker 필요 (Testcontainers가 MySQL·Redis·Kafka를 띄움)
```

**164개 테스트, 모두 통과.** 케이스 스터디의 재현 테스트는 수정 전에 실패하는 상태로 먼저 커밋했고, 주요 수정은 변이 검사(수정을 하나씩 되돌리면 테스트가 실패하는지)로 테스트가 실제로 결함을 잡는지 확인했습니다.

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
| 관리 포트 보안 | 자격 증명 없이 DLT·지표 401, 수집기 계정으로 DLT 403, 헬스는 열림, 앱 포트 API는 영향 없음 |

**테스트 밖의 측정·장애 주입 도구**

| 도구 | 하는 일 | 케이스 |
|------|---------|--------|
| `perf/measure.sh`, `perf/breakdown.sh` | k6 피드 조회 부하, 요청당 Redis 명령·SQL 수 집계 | [03](docs/case-studies/03-feed-read-path-round-trips.md) |
| `perf/rebuild-load.sh` | 캐시가 비었거나(cold) 글·팔로우 변경이 섞일 때(churn)의 처리량·지연·재구성 수·커넥션 풀 대기 | [14](docs/case-studies/14-circuit-breaker-false-open.md) |
| `perf/redis-blip.sh` | 조회 부하 중 Redis를 잠깐 또는 길게 멈추고 실패 수·서킷 열림 시간 측정 | [14](docs/case-studies/14-circuit-breaker-false-open.md) |
| `fault-injection/redis-down.sh` | Redis를 멈추거나(`stop`) 동결(`pause`)한 채 주요 API 응답과 복구 후 반영 확인 | [07](docs/case-studies/07-redis-outage-total-failure.md) |
| `fault-injection/kafka-down.sh` | 브로커를 내린 채 글을 쓰고 복구 후 피드 도착 확인, 앱 강제 종료 옵션 | [05](docs/case-studies/05-post-created-event-loss.md) |
| `fault-injection/kafka-outage-writes.sh` | 브로커 장애 내내 글 작성을 보내 응답 시간 분포와 실패 수 측정 | [16](docs/case-studies/16-outbox-relay-gap-lock.md) |
| `fault-injection/detect.sh` | 배경 트래픽 중 장애를 주입하고 Prometheus 경보가 울리기까지·해제까지 측정 | [08](docs/case-studies/08-failure-detection-observability.md) |

## 알려진 한계와 다음 단계

- **커넥션 풀 크기 미검증**: 글·팔로우 변경이 몰리면 풀 대기가 쌓이지만, 노트북 한 대에서 측정하면 CPU가 포화돼 풀 문제와 구분되지 않습니다. DB·앱·부하기를 분리해 다시 재야 합니다 → [케이스 16](docs/case-studies/16-outbox-relay-gap-lock.md) §7
- **관리 포트 인증은 평문 HTTP 위의 Basic**: 역할별 계정으로 막지만, 전송 구간 암호화(TLS·mTLS)와 감사 로그, 비밀번호 대입 제한은 아직 없습니다 → [케이스 17](docs/case-studies/17-management-port-auth.md) §7
- **분산 트레이싱·알림 라우팅(Alertmanager) 없음** → [케이스 08](docs/case-studies/08-failure-detection-observability.md) §5
- celebrity 포스트의 **깊은 페이지네이션 미지원** (`author-posts` 캐시는 최근 100개) → [docs/03-detailed-design.md §3.4](docs/03-detailed-design.md)
- 인증은 헤더 신뢰 방식, 처리율 제한은 고정 윈도 — 각각 JWT / 토큰 버킷으로 교체 지점이 한 곳에 격리되어 있음
- 이미지·비디오(CDN), 알림, 랭킹, 다중 리전은 범위 밖
- **마이크로서비스 분리**: Gradle 멀티모듈 → 팬아웃 워커(인바운드가 Kafka뿐이라 첫 추출 대상) → 나머지 서비스 → DB 분리 순서의 로드맵 → [docs/05-msa-roadmap.md](docs/05-msa-roadmap.md)

## 실행 방법

필요한 것: **JDK 21** (Gradle 실행에는 17+), **Docker**.

```bash
docker compose up -d --wait     # MySQL · Redis · Kafka 기동
./gradlew bootRun --args='--spring.profiles.active=local'   # API: http://localhost:8080, 관리 포트: http://localhost:8091
```

- 8080이 이미 사용 중이면 `--args='--spring.profiles.active=local --server.port=8082'`.
- 관리 포트는 헬스 외에는 계정이 필요합니다. `local` 프로필이 개발용 계정(지표 `monitor:local-monitor`, DLT `operator:local-operator`)을 넣습니다. 운영 설정은 [케이스 17](docs/case-studies/17-management-port-auth.md) §5.

관측성(선택) — 지표·경보·대시보드:

```bash
docker compose --profile observability up -d   # Prometheus http://localhost:9090 (Alerts 탭), Grafana http://localhost:3000
```

대시보드 "Newsfeed — 장애 탐지"와 경보 규칙 9개가 자동으로 올라옵니다 ([케이스 08](docs/case-studies/08-failure-detection-observability.md)).

### 5분 데모

```bash
BASE=http://localhost:8080

# 1) 사용자 두 명 생성, bob이 alice를 팔로우
#    (DB가 비어 있다는 가정 — alice=1, bob=2. 이미 데이터가 있다면 응답의 id로 바꿔서 사용)
curl -s -X POST $BASE/api/users -H 'Content-Type: application/json' -d '{"username":"alice","displayName":"Alice"}'
curl -s -X POST $BASE/api/users -H 'Content-Type: application/json' -d '{"username":"bob","displayName":"Bob"}'
curl -s -X POST $BASE/api/users/1/follow -H 'X-USER-ID: 2'

# 2) alice가 포스트 발행 → outbox → Kafka → 팬아웃 워커가 bob의 피드 캐시에 push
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
| GET / POST | `:8091/actuator/deadletters[/{topic}]` | DLT 확인 / 원래 토픽으로 재처리 (`operator` 계정) |

인증은 단순화를 위해 `X-USER-ID` 헤더를 사용합니다. 전체 명세는 [docs/04-api-spec.md](docs/04-api-spec.md).

## 문서

| 문서 | 내용 |
|------|------|
| [01-requirements](docs/01-requirements.md) | 요구사항, 규모 추정 |
| [02-high-level-design](docs/02-high-level-design.md) | 개략적 설계, 발행/조회 시퀀스 |
| [03-detailed-design](docs/03-detailed-design.md) | 팬아웃 전략, 캐시 분류와 갱신 전략, 트레이드오프, 구현 확정 사항 |
| [04-api-spec](docs/04-api-spec.md) | REST API · Kafka 이벤트 명세 |
| [05-msa-roadmap](docs/05-msa-roadmap.md) | 마이크로서비스 분리 로드맵, 분리 시 outbox의 위치 |
| [case-studies/](docs/case-studies/) | 케이스 스터디 01~17 |

<details>
<summary>구현 초기에 겪은 작은 문제들</summary>

| 문제 | 원인 | 해결 |
|------|------|------|
| 피드 페이지네이션이 항상 같은 페이지 반환 | cursor(13자리 epoch millis)에서 `1e-6`을 빼는 방식이 `double` 유효자릿수 한계로 반올림되어 "제외"가 무력화 | 정수 score 간격(1)의 절반인 `0.5`로 수정 + 회귀 테스트. 이후 [케이스 02](docs/case-studies/02-same-millisecond-pagination.md)의 복합 커서가 경계를 double 범위로 표현하지 않게 되면서 우회 자체가 사라짐 |
| Redis 파이프라인 `ClassCastException` | `RedisCallback`에서 커넥션을 `StringRedisConnection`으로 캐스팅 — Actuator 관측 계측이 커넥션을 프록시로 감싸 캐스팅 불가 | 커넥션을 직접 다루지 않는 `SessionCallback` + `RedisOperations`로 교체 |
| 컨텍스트 경계 누수 | `fanout`이 `user.domain.FollowCounts`를 직접 참조 (port.in 반환 타입도 공개 계약의 일부) | ArchUnit이 검출 → 반환 타입을 `int`/전용 뷰 레코드로 좁힘, 규칙 보강 |
| 좋아요를 눌러도 횟수가 0 | `Post`에 박제된 횟수가 TTL 1시간짜리 콘텐츠 캐시에 같이 담겨 갱신 안 됨 | 불변 콘텐츠(`Post`)와 가변 횟수(`PostCounts`)를 별도 캐시로 분리 |
| 동시 중복 팔로우 시 횟수 이중 증가 위험 | 복합키 엔티티의 `save()`가 INSERT가 아닌 merge로 동작 | `Persistable.isNew()=true` + `saveAndFlush`. 동시 요청의 데드락은 이때의 예방(UPDATE 순서 맞추기)으로 막히지 않았다 → [케이스 15](docs/case-studies/15-concurrent-counter-write-deadlock.md) |

</details>
