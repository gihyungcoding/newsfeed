#!/usr/bin/env bash
# 피드 조회 부하 중에 Redis를 잠깐(기본 0.5초) 멈췄다가 되살린다 — 큰 키 삭제, 느린 명령, 네트워크 순단 같은
# 짧은 정지가 얼마나 큰 장애로 번지는지 잰다 (docs/case-studies/14).
#
# 사용법: perf/redis-blip.sh <label> <first_user_id> [user_count] [vus] [blip_ms]
set -euo pipefail

LABEL=${1:?label}
FIRST_USER_ID=${2:?first_user_id}
USER_COUNT=${3:-2000}
VUS=${4:-20}
BLIP_MS=${5:-500}
BASE_URL=${BASE_URL:-http://localhost:8082}
MGMT_URL=${MGMT_URL:-http://localhost:8091}
MGMT_AUTH=${MGMT_AUTH:-monitor:local-monitor}   # 관리 포트 지표 계정 (local 프로필 값, docs/case-studies/17)
OUT_DIR="$(cd "$(dirname "$0")" && pwd)/results"
mkdir -p "$OUT_DIR"

metric() {
  curl -sf -u "$MGMT_AUTH" "$MGMT_URL/actuator/prometheus" | awk -v p="$1" 'index($0, p) == 1 {s += $NF} END {printf "%d\n", s}'
}

echo "== 캐시 채우기와 워밍업"
seq "$FIRST_USER_ID" $((FIRST_USER_ID + USER_COUNT - 1)) \
  | xargs -P 20 -I{} curl -s -o /dev/null -H "X-USER-ID: {}" "$BASE_URL/api/feed?size=20"
k6 run -q -e BASE_URL="$BASE_URL" -e FIRST_USER_ID="$FIRST_USER_ID" -e USER_COUNT="$USER_COUNT" \
  -e VUS="$VUS" -e DURATION=10s "$(dirname "$0")/feed-mixed.js" > /dev/null

DB0=$(metric 'newsfeed_feed_degraded_total{result="db"'); RJ0=$(metric 'newsfeed_feed_degraded_total{result="rejected"')

# 서킷이 열려 있던 시간을 0.2초 간격으로 표본 추출한다
STATE_LOG=$(mktemp)
( while true; do metric 'resilience4j_circuitbreaker_state{name="redis",state="open"' >> "$STATE_LOG"; sleep 0.2; done ) &
SAMPLER=$!
trap 'kill $SAMPLER 2>/dev/null; rm -f "$STATE_LOG"; docker unpause newsfeed-redis >/dev/null 2>&1 || true' EXIT

echo "== 측정 30s, 10초 지점에서 Redis ${BLIP_MS}ms 정지"
k6 run -q -e BASE_URL="$BASE_URL" -e FIRST_USER_ID="$FIRST_USER_ID" -e USER_COUNT="$USER_COUNT" \
  -e VUS="$VUS" -e DURATION=30s --summary-export "$OUT_DIR/$LABEL.k6.json" "$(dirname "$0")/feed-mixed.js" > /dev/null &
K6=$!
sleep 10
echo "Redis 정지: $(python3 -c 'import datetime; print(datetime.datetime.now().strftime("%H:%M:%S.%f")[:-3])')"
docker pause newsfeed-redis > /dev/null
python3 -c "import time; time.sleep($BLIP_MS / 1000)"
docker unpause newsfeed-redis > /dev/null
wait $K6 || true
kill $SAMPLER 2>/dev/null || true

DB1=$(metric 'newsfeed_feed_degraded_total{result="db"'); RJ1=$(metric 'newsfeed_feed_degraded_total{result="rejected"')
OPEN_SAMPLES=$(awk '$1 > 0 {n++} END {print n + 0}' "$STATE_LOG")

python3 -I - "$OUT_DIR/$LABEL.k6.json" "$LABEL" "$BLIP_MS" "$((DB1 - DB0))" "$((RJ1 - RJ0))" "$OPEN_SAMPLES" <<'PY'
import json, sys
path, label, blip, db, rejected, open_samples = sys.argv[1:]
m = json.load(open(path))["metrics"]
d = m["http_req_duration{scenario:readers}"]
c = m["checks{scenario:readers}"]
reads = int(c["passes"] + c["fails"])
summary = {
    "label": label, "redis_pause_ms": int(blip),
    "feed_reads": reads,
    "feed_non_200": int(c["fails"]),
    "feed_latency_ms": {k: round(d[k], 1) for k in ("p(50)", "p(95)", "p(99)", "max")},
    "db_fallback": int(db),
    "rejected_503": int(rejected),
    "circuit_open_seconds": round(int(open_samples) * 0.2, 1),
}
json.dump(summary, open(path.replace(".k6.json", ".summary.json"), "w"), indent=2, ensure_ascii=False)
print(json.dumps(summary, indent=2, ensure_ascii=False))
PY
