#!/usr/bin/env bash
# 피드 재구성이 몰리는 상황의 부하 측정 (docs/case-studies/14).
#
#   warm   — 모든 피드 캐시를 채운 뒤 조회만 (기준선)
#   cold   — Redis를 비운 직후부터 조회 (Redis 재시작·장애 복구 직후: 모든 첫 조회가 재구성)
#   churn  — 캐시를 채운 뒤 조회 + 글 작성(POST_RATE/s) + 팔로우 변경(FOLLOW_RATE/s)
#
# 사용법: perf/rebuild-load.sh <label> <mode> <first_user_id> [user_count] [vus] [duration]
#   POST_RATE, FOLLOW_RATE 환경 변수(churn), BASE_URL(기본 http://localhost:8082), MGMT_URL(기본 :8091)
set -euo pipefail

LABEL=${1:?label}
MODE=${2:?warm|cold|churn}
FIRST_USER_ID=${3:?first_user_id}
USER_COUNT=${4:-2000}
VUS=${5:-20}
DURATION=${6:-30s}
BASE_URL=${BASE_URL:-http://localhost:8082}
MGMT_URL=${MGMT_URL:-http://localhost:8091}
MGMT_AUTH=${MGMT_AUTH:-monitor:local-monitor}   # 관리 포트 지표 계정 (local 프로필 값, docs/case-studies/17)
POST_RATE=${POST_RATE:-0}
FOLLOW_RATE=${FOLLOW_RATE:-0}
OUT_DIR="$(cd "$(dirname "$0")" && pwd)/results"
MYSQL_ROOT=(docker exec newsfeed-mysql mysql -uroot -proot -N)
mkdir -p "$OUT_DIR"

metric() { # prometheus 텍스트에서 이름·라벨이 일치하는 값의 합
  curl -sf -u "$MGMT_AUTH" "$MGMT_URL/actuator/prometheus" | awk -v p="$1" 'index($0, p) == 1 {s += $NF} END {printf "%d\n", s}'
}
rebuild_queries() { # 피드 재구성(과 DB 대체 경로)이 쓰는 "팔로잉 전원의 최근 글" 쿼리 실행 수
  "${MYSQL_ROOT[@]}" -e "SELECT IFNULL(SUM(COUNT_STAR),0) FROM performance_schema.events_statements_summary_by_digest
    WHERE DIGEST_TEXT LIKE '%\`author_id\` IN (...)%' AND DIGEST_TEXT NOT LIKE '%\`created_at\` < %'" 2>/dev/null
}

fill_caches() {
  seq "$FIRST_USER_ID" $((FIRST_USER_ID + USER_COUNT - 1)) \
    | xargs -P 20 -I{} curl -s -o /dev/null -H "X-USER-ID: {}" "$BASE_URL/api/feed?size=20"
}

echo "== 워밍업 (10s, 조회만)"
fill_caches
k6 run -q -e BASE_URL="$BASE_URL" -e FIRST_USER_ID="$FIRST_USER_ID" -e USER_COUNT="$USER_COUNT" \
  -e VUS="$VUS" -e DURATION=10s "$(dirname "$0")/feed-mixed.js" > /dev/null

case "$MODE" in
  warm|churn) fill_caches ;;
  cold) docker exec newsfeed-redis redis-cli FLUSHALL > /dev/null ;;   # 앱은 그대로, 캐시만 전부 사라짐
  *) echo "mode: warm|cold|churn"; exit 1 ;;
esac

"${MYSQL_ROOT[@]}" -e "TRUNCATE performance_schema.events_statements_summary_by_digest" 2>/dev/null
DB0=$(metric 'newsfeed_feed_degraded_total{result="db"'); RJ0=$(metric 'newsfeed_feed_degraded_total{result="rejected"')

# 커넥션 풀 대기 스레드 수를 0.5초마다 기록한다 (최댓값을 본다)
PENDING_LOG=$(mktemp)
( while true; do metric 'hikaricp_connections_pending{' >> "$PENDING_LOG"; sleep 0.5; done ) &
SAMPLER=$!
trap 'kill $SAMPLER 2>/dev/null; rm -f "$PENDING_LOG"' EXIT

echo "== 측정 ($MODE, $DURATION, VUs=$VUS, 글 ${POST_RATE}/s, 팔로우 변경 ${FOLLOW_RATE}/s)"
k6 run -q -e BASE_URL="$BASE_URL" -e FIRST_USER_ID="$FIRST_USER_ID" -e USER_COUNT="$USER_COUNT" \
  -e VUS="$VUS" -e DURATION="$DURATION" -e POST_RATE="$POST_RATE" -e FOLLOW_RATE="$FOLLOW_RATE" \
  --summary-export "$OUT_DIR/$LABEL.k6.json" "$(dirname "$0")/feed-mixed.js" > /dev/null || true

kill $SAMPLER 2>/dev/null || true
DB1=$(metric 'newsfeed_feed_degraded_total{result="db"'); RJ1=$(metric 'newsfeed_feed_degraded_total{result="rejected"')
PENDING_MAX=$(sort -n "$PENDING_LOG" | tail -1)

python3 -I - "$OUT_DIR/$LABEL.k6.json" "$LABEL" "$MODE" "$(rebuild_queries)" "$((DB1 - DB0))" "$((RJ1 - RJ0))" \
  "${PENDING_MAX:-0}" "$POST_RATE" "$FOLLOW_RATE" <<'PY'
import json, sys
path, label, mode, rebuilds, db, rejected, pending, post_rate, follow_rate = sys.argv[1:]
m = json.load(open(path))["metrics"]
reads = m["http_reqs{scenario:readers}"]["count"] if "http_reqs{scenario:readers}" in m else None
d = m["http_req_duration{scenario:readers}"]
read_count = int(round(m["checks{scenario:readers}"]["passes"] + m["checks{scenario:readers}"]["fails"]))
summary = {
    "label": label, "mode": mode, "post_rate": int(post_rate), "follow_rate": int(follow_rate),
    "feed_reads": read_count,
    "feed_rps": round(read_count / (m["iterations"]["count"] / m["iterations"]["rate"]), 1),
    "feed_latency_ms": {k: round(d[k], 1) for k in ("p(50)", "p(95)", "p(99)", "max")},
    "feed_non_200_rate": round(1 - m["checks{scenario:readers}"]["value"], 4),
    "rebuild_queries": int(rebuilds),           # 재구성 시도(재시도 포함) + DB 대체 조회
    "db_fallback": int(db),                     # 재구성을 포기하고(또는 Redis 장애로) DB에서 조립한 조회
    "rejected_503": int(rejected),
    "hikari_pending_max": int(pending),
}
json.dump(summary, open(path.replace(".k6.json", ".summary.json"), "w"), indent=2, ensure_ascii=False)
print(json.dumps(summary, indent=2, ensure_ascii=False))
PY
