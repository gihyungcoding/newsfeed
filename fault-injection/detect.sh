#!/usr/bin/env bash
# 장애를 주입하고, Prometheus 경보가 firing이 되기까지(탐지 시간)와 복구 후 풀리기까지를 잰다.
#
# 사용법: fault-injection/detect.sh <redis|kafka>
#   redis  Redis를 동결(docker pause) → RedisCircuitOpen 경보
#   kafka  Kafka를 중지 → OutboxPublishStalled 경보
#   앱(API 8082, 관리 8091)과 docker compose --profile observability 가 실행 중이어야 한다.
#   실제 서비스처럼 배경 트래픽(피드 조회, 글 작성)을 흘리는 동안 측정한다 — 서킷은 호출이 있어야 열린다.
set -euo pipefail

SCENARIO=${1:?redis|kafka}
BASE_URL=${BASE_URL:-http://localhost:8082}
PROM_URL=${PROM_URL:-http://localhost:9090}
case "$SCENARIO" in
  redis) ALERT=RedisCircuitOpen;      inject() { docker pause newsfeed-redis >/dev/null; }; recover() { docker unpause newsfeed-redis >/dev/null; } ;;
  kafka) ALERT=OutboxPublishStalled;  inject() { docker stop newsfeed-kafka >/dev/null; }; recover() { docker start newsfeed-kafka >/dev/null; } ;;
  *) echo "unknown scenario"; exit 1 ;;
esac

now() { python3 -c 'import time;print(time.time())'; }
alert_state() {
  curl -s "$PROM_URL/api/v1/alerts" | python3 -c "
import json,sys
states=[a['state'] for a in json.load(sys.stdin)['data']['alerts'] if a['labels']['alertname']=='$ALERT']
print(states[0] if states else 'inactive')"
}

user=$(curl -sf -X POST "$BASE_URL/api/users" -H 'Content-Type: application/json' \
  -d "{\"username\":\"detect-$(date +%s)\",\"displayName\":\"d\"}" | sed -E 's/.*"id":([0-9]+).*/\1/')
( while true; do   # 배경 트래픽: 초당 약 5회 피드 조회, 2초마다 글 작성
    for _ in 1 2 3 4 5 6 7 8 9 10; do curl -s -o /dev/null --max-time 5 -H "X-USER-ID: $user" "$BASE_URL/api/feed"; sleep 0.2; done
    curl -s -o /dev/null --max-time 5 -X POST "$BASE_URL/api/posts" -H "X-USER-ID: $user" -H 'Content-Type: application/json' -d '{"content":"traffic"}'
  done ) &
traffic=$!
trap 'kill $traffic 2>/dev/null || true; recover 2>/dev/null || true' EXIT
sleep 5

[ "$(alert_state)" = inactive ] || { echo "$ALERT 이 이미 활성 상태"; exit 1; }
echo "== 장애 주입 ($SCENARIO)"
t0=$(now); inject
pending_at=""
while true; do
  s=$(alert_state)
  [ "$s" = pending ] && [ -z "$pending_at" ] && pending_at=$(now)
  [ "$s" = firing ] && break
  sleep 1
done
t1=$(now)
printf "[탐지] %s firing: 주입 후 %.0fs (pending 진입 %.0fs)\n" "$ALERT" "$(python3 -c "print($t1-$t0)")" "$(python3 -c "print(${pending_at:-$t1}-$t0)")"

echo "== 복구"
t2=$(now); recover
while [ "$(alert_state)" != inactive ]; do sleep 1; done
t3=$(now)
printf "[해제] 복구 후 %.0fs 만에 경보 해제\n" "$(python3 -c "print($t3-$t2)")"
