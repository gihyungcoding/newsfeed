#!/usr/bin/env bash
# 피드 조회 1건이 어떤 Redis 명령과 SQL을 몇 번 실행하는지 종류별로 분해한다.
# 무작위 사용자 N명의 피드를 한 번씩 조회한 뒤, 명령·쿼리 종류별 증가량을 N으로 나눈다.
#
# 사용법: perf/breakdown.sh <first_user_id> [user_count] [samples]
set -euo pipefail

FIRST_USER_ID=${1:?first_user_id}
USER_COUNT=${2:-2000}
SAMPLES=${3:-200}
BASE_URL=${BASE_URL:-http://localhost:8082}
MYSQL_ROOT=(docker exec newsfeed-mysql mysql -uroot -proot -N)

redis_stats() {
  docker exec newsfeed-redis redis-cli INFO commandstats \
    | awk -F'[=,:]' '/^cmdstat_/ {sub("cmdstat_", "", $1); print $1, $3}'
}

"${MYSQL_ROOT[@]}" -e "TRUNCATE performance_schema.events_statements_summary_by_digest" 2>/dev/null
before=$(redis_stats)

for _ in $(seq 1 "$SAMPLES"); do
  echo $((FIRST_USER_ID + RANDOM % USER_COUNT))
done | xargs -P 10 -I{} curl -s -o /dev/null -H "X-USER-ID: {}" "$BASE_URL/api/feed?size=20"

after=$(redis_stats)

echo "== 피드 조회 1건당 Redis 명령 (종류별)"
join -a2 -e0 -o 0,1.2,2.2 <(echo "$before" | sort) <(echo "$after" | sort) \
  | awk -v n="$SAMPLES" '$1 !~ /^(info|ping|config)$/ { d = $3 - $2; if (d > 0) printf "  %-16s %6.1f\n", $1, d / n }' \
  | sort -k2 -rn

echo "== 피드 조회 1건당 SQL (유형별)"
"${MYSQL_ROOT[@]}" -e "
  SELECT ROUND(COUNT_STAR / $SAMPLES, 2), LEFT(DIGEST_TEXT, 110)
  FROM performance_schema.events_statements_summary_by_digest
  WHERE SCHEMA_NAME = 'newsfeed' AND DIGEST_TEXT NOT LIKE 'SHOW%' AND DIGEST_TEXT NOT LIKE 'SET%'
  ORDER BY COUNT_STAR DESC LIMIT 8" 2>/dev/null | sed 's/^/  /'
