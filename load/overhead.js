// T9: the gateway's own added time at 100 requests per second.
// The gateway reports it per request: total time minus time spent waiting for the provider.
import http from 'k6/http';
import { check } from 'k6';
import { Trend } from 'k6/metrics';

const url = __ENV.GATEWAY_URL || 'http://localhost:8080';
const overhead = new Trend('gateway_overhead_ms', true);

export const options = {
  summaryTrendStats: ['p(50)', 'p(99)', 'max'],
  scenarios: {
    warmup: { executor: 'constant-arrival-rate', rate: 100, duration: '15s', preAllocatedVUs: 50, exec: 'warmup' },
    measured: {
      executor: 'constant-arrival-rate', rate: 100, duration: '40s', startTime: '15s', preAllocatedVUs: 50,
    },
  },
  thresholds: {
    gateway_overhead_ms: ['p(99)<20'],
    checks: ['rate==1'],
    dropped_iterations: ['count==0'],
  },
};

export function setup() {
  const admin = {
    headers: { Authorization: `Bearer ${__ENV.ADMIN_TOKEN}`, 'Content-Type': 'application/json' },
  };
  const team = http.post(`${url}/admin/teams`, JSON.stringify({
    name: `load-${Date.now()}`, monthly_limit_usd: 1000, requests_per_minute: 1000000,
  }), admin).json();
  return { key: http.post(`${url}/admin/teams/${team.id}/keys`, null, admin).json().key };
}

function call(data) {
  const reply = http.post(`${url}/v1/chat/completions`, JSON.stringify({
    model: 'demo-model', max_tokens: 100, messages: [{ role: 'user', content: 'Say hello in one short sentence.' }],
  }), { headers: { Authorization: `Bearer ${data.key}`, 'Content-Type': 'application/json' } });
  check(reply, { answered: (r) => r.status === 200 });
  return reply;
}

export function warmup(data) {
  call(data);
}

export default function (data) {
  const reply = call(data);
  if (reply.status === 200) {
    overhead.add(parseFloat(reply.headers['X-Gateway-Overhead-Ms']));
  }
}
