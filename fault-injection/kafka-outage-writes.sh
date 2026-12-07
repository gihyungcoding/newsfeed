#!/usr/bin/env bash
# Kafka가 멈춘 동안 글 작성을 계속 보내 응답 시간 분포와 실패 수를 본다 (docs/case-studies/16).
#
# kafka-down.sh는 장애 중 글 1건의 응답과 복구 후 도착만 본다. 릴레이가 잠금을 쥔 구간에 요청이 겹쳐야
# 막히므로, 1건으로는 막힘이 드러나지 않을 수 있다 — 여기서는 장애 내내 일정한 간격으로 보낸다.
#
# 사용법: fault-injection/kafka-outage-writes.sh <stop|pause> [down_seconds] [interval_seconds]
#   stop   브로커 프로세스 중지(연결 거부)
#   pause  컨테이너 동결(연결은 열려 있고 응답만 없음)
#   앱이 BASE_URL(기본 http://localhost:8082)에 떠 있고 docker-compose 인프라가 실행 중이어야 한다.
#   처리율 제한에 걸리지 않게 앱을 --newsfeed.rate-limit.requests-per-second=100000으로 띄운다.
set -euo pipefail

MODE=${1:?stop|pause}
DOWN=${2:-20}
INTERVAL=${3:-0.2}
BASE_URL=${BASE_URL:-http://localhost:8082}
OUT=$(mktemp)
trap 'rm -f "$OUT"' EXIT

case "$MODE" in
  stop) docker stop newsfeed-kafka > /dev/null ;;
  pause) docker pause newsfeed-kafka > /dev/null ;;
  *) echo "mode: stop|pause"; exit 1 ;;
esac
echo "== Kafka $MODE, ${DOWN}초 동안 ${INTERVAL}초 간격으로 글 작성"

end=$((SECONDS + DOWN)); user=40
while [ $SECONDS -lt $end ]; do
  curl -s -o /dev/null -w "%{http_code} %{time_total}\n" -X POST "$BASE_URL/api/posts" \
    -H "X-USER-ID: $user" -H 'Content-Type: application/json' -d '{"content":"kafka-outage"}' >> "$OUT" &
  user=$((user + 1)); sleep "$INTERVAL"
done
wait

case "$MODE" in
  stop) docker start newsfeed-kafka > /dev/null ;;
  pause) docker unpause newsfeed-kafka > /dev/null ;;
esac
until docker inspect -f '{{.State.Health.Status}}' newsfeed-kafka | grep -q healthy; do sleep 1; done
echo "== Kafka 복구"

python3 -I - "$OUT" <<'PY'
import sys
rows = [line.split() for line in open(sys.argv[1]) if line.strip()]
times = sorted(float(t) for _, t in rows)
n = len(times)
failed = sum(1 for code, _ in rows if not code.startswith("2"))
print(f"요청 {n}건, 실패 {failed}건 | p50 {times[n // 2] * 1000:.0f}ms, p90 {times[int(n * 0.9)] * 1000:.0f}ms, "
      f"최대 {times[-1] * 1000:.0f}ms, 1초 초과 {sum(t > 1 for t in times)}건")
PY
