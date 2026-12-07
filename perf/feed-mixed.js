// 피드 조회와 함께 글 작성·팔로우 변경을 섞는 부하 테스트 — 피드 재구성이 몰리는 상황을 만든다.
// 사용법: k6 run -e FIRST_USER_ID=.. [-e USER_COUNT=2000 -e VUS=20 -e DURATION=30s
//                -e POST_RATE=0 -e FOLLOW_RATE=0 -e BASE_URL=..] perf/feed-mixed.js
//
// - readers: 무작위 사용자의 피드 첫 페이지 (feed-read.js와 같다)
// - writers: 초당 POST_RATE개의 글 — 팬아웃이 팔로워 약 100명의 피드에 들어가고, 재구성 중인 피드의 토큰을 바꾼다
// - churners: 초당 FOLLOW_RATE번 "팔로우 후 바로 언팔로우" — 팔로워의 피드가 두 번 무효화되고, 다음 조회가 재구성한다.
//   대상은 시드에서 팔로우하지 않는 사용자(n+1)라 끝나면 팔로우 그래프가 원래대로 돌아온다.
import http from 'k6/http';
import { check } from 'k6';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8082';
const FIRST_USER_ID = Number(__ENV.FIRST_USER_ID);
const USER_COUNT = Number(__ENV.USER_COUNT || 2000);
const POST_RATE = Number(__ENV.POST_RATE || 0);
const FOLLOW_RATE = Number(__ENV.FOLLOW_RATE || 0);
const DURATION = __ENV.DURATION || '30s';

const scenarios = {
  readers: { executor: 'constant-vus', vus: Number(__ENV.VUS || 20), duration: DURATION, exec: 'read' },
};
if (POST_RATE > 0) {
  scenarios.writers = { executor: 'constant-arrival-rate', rate: POST_RATE, timeUnit: '1s', duration: DURATION,
    preAllocatedVUs: 10, maxVUs: 50, exec: 'write' };
}
if (FOLLOW_RATE > 0) {
  scenarios.churners = { executor: 'constant-arrival-rate', rate: FOLLOW_RATE, timeUnit: '1s', duration: DURATION,
    preAllocatedVUs: 10, maxVUs: 50, exec: 'churn' };
}

export const options = {
  scenarios,
  summaryTrendStats: ['avg', 'p(50)', 'p(95)', 'p(99)', 'max'],
  // 시나리오별 지표를 요약에 남기기 위한 임계값(판정용 아님)
  thresholds: {
    'http_req_duration{scenario:readers}': ['max>=0'],
    'http_req_failed{scenario:readers}': ['rate>=0'],
    'checks{scenario:readers}': ['rate>=0'],
  },
};

function randomUser() {
  return Math.floor(Math.random() * USER_COUNT); // 0-based 번호 (시드의 n-1)
}

export function read() {
  const userId = FIRST_USER_ID + randomUser();
  const res = http.get(`${BASE_URL}/api/feed?size=20`, { headers: { 'X-USER-ID': String(userId) } });
  check(res, { 'status 200': (r) => r.status === 200 });
}

export function write() {
  const userId = FIRST_USER_ID + randomUser();
  http.post(`${BASE_URL}/api/posts`, JSON.stringify({ content: 'mixed-load' }),
    { headers: { 'X-USER-ID': String(userId), 'Content-Type': 'application/json' } });
}

export function churn() {
  const n = randomUser();
  const target = (n + 1) % USER_COUNT;
  if (target < 3) {
    return; // celebrity(시드 n=1..3)는 이미 모두가 팔로우한다
  }
  const headers = { 'X-USER-ID': String(FIRST_USER_ID + n) };
  http.post(`${BASE_URL}/api/users/${FIRST_USER_ID + target}/follow`, null, { headers });
  http.del(`${BASE_URL}/api/users/${FIRST_USER_ID + target}/follow`, null, { headers });
}
