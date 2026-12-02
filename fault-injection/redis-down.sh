#!/usr/bin/env bash
# Redis 장애 중 주요 API의 응답(상태·시간)을 보고, 복구 후 장애 중 쓰기가 반영됐는지 확인한다.
#
# 사용법: fault-injection/redis-down.sh <stop|pause> [down_seconds]
#   stop   프로세스 중지 — 연결이 거부된다
#   pause  프로세스 동결(docker pause) — 연결은 열려 있지만 응답이 없다 (네트워크 단절·긴 정지와 비슷)
#   앱이 BASE_URL(기본 http://localhost:8082, 관리 포트 MGMT_URL 기본 8091)에 떠 있고 docker-compose 인프라가 실행 중이어야 한다.
set -euo pipefail

MODE=${1:?stop|pause}
DOWN=${2:-15}
BASE_URL=${BASE_URL:-http://localhost:8082}
MGMT_URL=${MGMT_URL:-http://localhost:8091}   # Actuator는 별도 관리 포트
TAG=$(date +%s)
MAX=${MAX_TIME:-70}

json_id() { sed -E 's/.*"id":([0-9]+).*/\1/'; }
create_user() {
  curl -sf -X POST "$BASE_URL/api/users" -H 'Content-Type: application/json' \
    -d "{\"username\":\"$1\",\"displayName\":\"$1\"}" | json_id
}
probe() { # label method url user [body]
  local out
  out=$(curl -s -o /dev/null -w "%{http_code} %{time_total}" --max-time "$MAX" -X "$2" "$BASE_URL$3" \
    -H "X-USER-ID: $4" -H 'Content-Type: application/json' -H "Idempotency-Key: $TAG-$1" ${5:+-d "$5"} || true)
  printf "  %-22s %s %ss\n" "$1" "${out%% *}" "${out##* }"
}
feed_has() { curl -sf -H "X-USER-ID: $1" "$BASE_URL/api/feed?size=50" | grep -q "\"postId\":$2,"; }

author=$(create_user "rd-author-$TAG"); follower=$(create_user "rd-follower-$TAG")
curl -sf -X POST "$BASE_URL/api/users/$author/follow" -H "X-USER-ID: $follower" -o /dev/null
p0=$(curl -sf -X POST "$BASE_URL/api/posts" -H "X-USER-ID: $author" -H 'Content-Type: application/json' -d '{"content":"before"}' | json_id)
for _ in $(seq 1 15); do feed_has "$follower" "$p0" && break; sleep 1; done
echo "[준비] 작성자 $author, 팔로워 $follower, 장애 전 글 $p0 (팔로워 피드에 도착)"

echo "== Redis $MODE"
if [ "$MODE" = pause ]; then docker pause newsfeed-redis >/dev/null; else docker stop newsfeed-redis >/dev/null; fi
probe "피드 조회(첫 요청)" GET "/api/feed?size=20"              "$follower"
probe "프로필 조회"      GET  "/api/users/$author"             "$follower"
probe "글 작성"          POST "/api/posts"                     "$author" '{"content":"during"}'
probe "좋아요"           POST "/api/posts/$p0/like"            "$follower"
probe "작성자 글 목록"   GET  "/api/users/$author/posts"       "$follower"
probe "피드 조회(이후)"  GET  "/api/feed?size=20"              "$follower"
BASE_URL="$MGMT_URL" probe "health(전체)"     GET  "/actuator/health"               "$follower"
BASE_URL="$MGMT_URL" probe "health(readiness)" GET "/actuator/health/readiness"     "$follower"

sleep "$DOWN"
echo "== Redis 복구"
if [ "$MODE" = pause ]; then docker unpause newsfeed-redis >/dev/null; else docker start newsfeed-redis >/dev/null; fi
until docker inspect -f '{{.State.Health.Status}}' newsfeed-redis | grep -q healthy; do sleep 1; done
sleep 5

during=$(curl -s -H "X-USER-ID: $author" "$BASE_URL/api/users/$author/posts" | grep -o '"id":[0-9]*,"authorId":[0-9]*,"content":"during"' | json_id || true)
echo "[복구 후] 장애 중 글: ${during:-없음(작성 실패)}"
if [ -n "$during" ]; then
  for _ in $(seq 1 30); do feed_has "$follower" "$during" && break; sleep 1; done
  feed_has "$follower" "$during" && echo "  팔로워 피드에 있음" || echo "  팔로워 피드에 없음"
fi
# 장애 중 좋아요는 횟수 캐시를 갱신하지 못했다. 복구 후 그 캐시가 정리되어 DB 값(1)으로 보이기까지 기다린다
for i in $(seq 1 20); do
  likes=$(curl -s -H "X-USER-ID: $follower" "$BASE_URL/api/feed?size=50" | grep -o "\"postId\":$p0,[^}]*}[^}]*}" | grep -o '"likeCount":[0-9]*' || true)
  [ "$likes" = '"likeCount":1' ] && break
  sleep 1
done
echo "  장애 전 글 $p0 의 좋아요 수: ${likes:-없음} (복구 후 ${i}초 확인)"
