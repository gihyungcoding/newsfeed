#!/usr/bin/env bash
# 피드 조회 부하 테스트를 돌리고, 지연 시간과 함께 "요청 1건당 Redis 명령 수 / DB 쿼리 수"를 측정한다.
#
# 지연 시간은 측정 장비(노트북 한 대에 앱·DB·Redis·Kafka·k6가 함께 뜸)에 크게 좌우되지만,
# 요청당 명령·쿼리 수는 장비와 무관하게 재현되는 지표다. 개선 전후 비교는 이 수치를 중심으로 본다.
#
# 사용법: perf/measure.sh <label> <first_user_id> [user_count] [vus] [duration]
#   앱이 BASE_URL(기본 http://localhost:8082)에 떠 있고 docker-compose 인프라가 실행 중이어야 한다.
set -euo pipefail

LABEL=${1:?label}
FIRST_USER_ID=${2:?first_user_id}
USER_COUNT=${3:-2000}
VUS=${4:-20}
DURATION=${5:-30s}
BASE_URL=${BASE_URL:-http://localhost:8082}
OUT_DIR="$(cd "$(dirname "$0")" && pwd)/results"
mkdir -p "$OUT_DIR"

redis_calls() {
  docker exec newsfeed-redis redis-cli INFO commandstats \
    | awk -F'[=,:]' '/^cmdstat_/ && $1 !~ /cmdstat_(info|ping)$/ {sum += $3} END {print sum}'
}
mysql_questions() {
  docker exec newsfeed-mysql mysql -unewsfeed -pnewsfeed -N -e "SHOW GLOBAL STATUS LIKE 'Questions'" 2>/dev/null | awk '{print $2}'
}

echo "== 캐시 채우기: 모든 사용자의 피드를 한 번씩 조회해 콜드 스타트 재구성을 측정 구간 밖으로 뺀다"
seq "$FIRST_USER_ID" $((FIRST_USER_ID + USER_COUNT - 1)) \
  | xargs -P 20 -I{} curl -s -o /dev/null -H "X-USER-ID: {}" "$BASE_URL/api/feed?size=20"

echo "== 워밍업 (10s): JVM JIT, 커넥션 풀을 데운다"
k6 run -q -e BASE_URL="$BASE_URL" -e FIRST_USER_ID="$FIRST_USER_ID" -e USER_COUNT="$USER_COUNT" \
  -e VUS="$VUS" -e DURATION=10s "$(dirname "$0")/feed-read.js" > /dev/null

R0=$(redis_calls); Q0=$(mysql_questions)
echo "== 측정 ($DURATION, VUs=$VUS)"
k6 run -q -e BASE_URL="$BASE_URL" -e FIRST_USER_ID="$FIRST_USER_ID" -e USER_COUNT="$USER_COUNT" \
  -e VUS="$VUS" -e DURATION="$DURATION" --summary-export "$OUT_DIR/$LABEL.k6.json" \
  "$(dirname "$0")/feed-read.js" > /dev/null
R1=$(redis_calls); Q1=$(mysql_questions)

python3 -I - "$OUT_DIR/$LABEL.k6.json" "$((R1 - R0))" "$((Q1 - Q0))" "$LABEL" <<'EOF'
import json, sys
path, redis_delta, sql_delta, label = sys.argv[1], int(sys.argv[2]), int(sys.argv[3]), sys.argv[4]
m = json.load(open(path))["metrics"]
reqs = m["http_reqs"]["count"]
d = m["http_req_duration"]
summary = {
    "label": label,
    "requests": reqs,
    "rps": round(m["http_reqs"]["rate"], 1),
    "latency_ms": {k: round(d[k], 2) for k in ("avg", "p(50)", "p(95)", "p(99)", "max")},
    "redis_cmds_per_req": round(redis_delta / reqs, 1),
    "sql_queries_per_req": round(sql_delta / reqs, 2),
    "check_pass_rate": m["checks"]["value"],
}
json.dump(summary, open(path.replace(".k6.json", ".summary.json"), "w"), indent=2, ensure_ascii=False)
print(json.dumps(summary, indent=2, ensure_ascii=False))
EOF
