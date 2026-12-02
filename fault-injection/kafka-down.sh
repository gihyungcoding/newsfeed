#!/usr/bin/env bash
# Kafka 브로커를 내린 상태에서 글을 쓰고, 브로커를 다시 올린 뒤 팔로워 피드에 그 글이 들어오는지 본다.
#
# 사용법: fault-injection/kafka-down.sh <down_seconds> [crash]
#   down_seconds  브로커를 내려 둘 시간(초)
#   crash         지정하면 브로커가 내려간 동안 앱 프로세스를 kill -9 한다 (배포·장애로 인한 재시작).
#                 재시작은 스크립트가 하지 않는다 — 앱을 다시 띄우면 health가 UP이 될 때까지(최대 3분) 기다린다.
#   앱이 BASE_URL(기본 http://localhost:8082, 관리 포트 MGMT_URL 기본 8091)에 떠 있고 docker-compose 인프라가 실행 중이어야 한다.
set -euo pipefail

DOWN=${1:?down_seconds}
CRASH=${2:-}
BASE_URL=${BASE_URL:-http://localhost:8082}
MGMT_URL=${MGMT_URL:-http://localhost:8091}   # Actuator는 별도 관리 포트
TAG=$(date +%s)

json_id() { sed -E 's/.*"id":([0-9]+).*/\1/'; }
create_user() {
  curl -sf -X POST "$BASE_URL/api/users" -H 'Content-Type: application/json' \
    -d "{\"username\":\"$1\",\"displayName\":\"$1\"}" | json_id
}
create_post() {
  curl -sf -X POST "$BASE_URL/api/posts" -H "X-USER-ID: $1" -H 'Content-Type: application/json' \
    -d "{\"content\":\"$2\"}" | json_id
}
feed_has() { curl -sf -H "X-USER-ID: $1" "$BASE_URL/api/feed?size=50" | grep -q "\"postId\":$2,"; }
wait_feed() { # user post timeout
  for _ in $(seq 1 "$3"); do feed_has "$1" "$2" && return 0; sleep 1; done; return 1
}

author=$(create_user "fi-author-$TAG"); follower=$(create_user "fi-follower-$TAG")
curl -sf -X POST "$BASE_URL/api/users/$author/follow" -H "X-USER-ID: $follower" -o /dev/null
before=$(create_post "$author" "before-$TAG")
wait_feed "$follower" "$before" 15 && echo "[정상] 장애 전 글 $before 이 팔로워 피드에 도착"

echo "== Kafka 중지"
docker stop newsfeed-kafka >/dev/null
start=$(python3 -c 'import time;print(time.time())')
during=$(create_post "$author" "during-$TAG")
end=$(python3 -c 'import time;print(time.time())')
printf "[장애 중] 글 %s 작성 응답 시간: %.1fs (작성자 목록에는 저장됨)\n" "$during" "$(python3 -c "print($end-$start)")"

if [ -n "$CRASH" ]; then
  pkill -9 -f "newsfeed-0.0.1-SNAPSHOT.jar --server.port=8082" || true
  echo "[장애 중] 앱 프로세스 kill -9"
fi

sleep "$DOWN"
echo "== Kafka 재시작 (중지 ${DOWN}s 후)"
docker start newsfeed-kafka >/dev/null
until docker inspect -f '{{.State.Health.Status}}' newsfeed-kafka | grep -q healthy; do sleep 1; done

if [ -n "$CRASH" ]; then
  echo "== 앱 재시작 대기 ($MGMT_URL/actuator/health)"
  for _ in $(seq 1 180); do curl -sf -o /dev/null "$MGMT_URL/actuator/health" && break; sleep 1; done
fi

if wait_feed "$follower" "$during" 60; then
  echo "[결과] 장애 중 쓴 글 $during 이 팔로워 피드에 도착"
else
  echo "[결과] 장애 중 쓴 글 $during 이 60초 안에 팔로워 피드에 도착하지 않음 (유실)"
fi
after=$(create_post "$author" "after-$TAG")
wait_feed "$follower" "$after" 30 && echo "[정상] 복구 후 글 $after 은 도착 — 피드 키는 살아 있으므로 누락된 글은 재구성으로도 복구되지 않는다"
