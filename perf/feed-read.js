// 피드 조회(GET /api/feed) 부하 테스트.
// 사용법: k6 run -e FIRST_USER_ID=.. -e USER_COUNT=2000 [-e VUS=20 -e DURATION=30s -e BASE_URL=..] perf/feed-read.js
//
// 시드된 perf 사용자 중 무작위로 골라 첫 페이지(size=20)를 조회한다. 사용자를 무작위로 고르는 이유는
// 특정 사용자 몇 명의 캐시만 계속 데우는 비현실적인 상황을 피하기 위해서다.
import http from 'k6/http';
import { check } from 'k6';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8082';
const FIRST_USER_ID = Number(__ENV.FIRST_USER_ID);
const USER_COUNT = Number(__ENV.USER_COUNT || 2000);

export const options = {
  scenarios: {
    feed: {
      executor: 'constant-vus',
      vus: Number(__ENV.VUS || 20),
      duration: __ENV.DURATION || '30s',
    },
  },
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
  thresholds: { checks: ['rate>0.99'] },
};

export default function () {
  const userId = FIRST_USER_ID + Math.floor(Math.random() * USER_COUNT);
  const res = http.get(`${BASE_URL}/api/feed?size=20`, { headers: { 'X-USER-ID': String(userId) } });
  check(res, { 'status 200': (r) => r.status === 200 });
}
