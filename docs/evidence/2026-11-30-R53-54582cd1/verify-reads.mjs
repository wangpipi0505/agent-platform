import { randomUUID } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { performance } from 'node:perf_hooks';

const load = (file) => JSON.parse(readFileSync(file, 'utf8'));
const users = load(process.env.E2_IDENTITY_FILE || 'identities.json');
const plan = load(process.env.E2_PLAN_FILE || 'r53-task.json');
const gateway = process.env.E2_GATEWAY || 'http://127.0.0.1:18090';
const app = '/v1/apps/' + encodeURIComponent(process.env.E2_APP || 'r22e2-real-v2');
const task = (id) => '/v1/tasks/' + encodeURIComponent(id);

async function request(role, path, body) {
  const start = performance.now();
  const response = await fetch(new URL(path, gateway), {
    method: body === undefined ? 'GET' : 'POST',
    headers: {
      Authorization: 'Bearer ' + users[role].token,
      'Content-Type': 'application/json',
    },
    body: body === undefined ? undefined : JSON.stringify(body),
    signal: AbortSignal.timeout(20_000),
  });
  const envelope = await response.json();
  return {
    ms: Math.round((performance.now() - start) * 100) / 100,
    http: response.status,
    code: envelope.code,
    data: envelope.data,
  };
}

const paths = {
  sessions: app + '/sessions?mine=true&limit=10',
  task: task(plan.child),
  events: task(plan.child) + '/events',
  revision: task(plan.parent) + '/plans/' + encodeURIComponent(plan.planId) + '/revisions/1',
  memory: app + '/memories?q=r53',
};

for (const [series, path] of Object.entries(paths)) {
  const warmup = [];
  const samples = [];
  let bad = 0;
  for (let index = 0; index < 260; index++) {
    const result = await request('ADMIN', path);
    if (index < 20) {
      warmup.push(result.ms);
    } else {
      samples.push(result.ms);
      if (result.http !== 200) bad++;
    }
  }
  const sorted = [...samples].sort((a, b) => a - b);
  const percentile = (percent) => sorted[Math.ceil(sorted.length * percent / 100) - 1];
  console.log(JSON.stringify({
    series, warmup, samples, bad,
    p50: percentile(50), p95: percentile(95), p99: percentile(99),
  }));
}

const tasks = {};
for (const role of ['USER', 'ADMIN']) {
  const result = await request(role, app + '/tasks', {
    mode: 'PLAN',
    requestId: randomUUID(),
    goal: 'Public isolation marker ' + role,
  });
  if (result.http !== 200 || !result.data?.taskId) {
    throw new Error('Failed to create the ' + role + ' test task: ' + result.code);
  }
  tasks[role] = result.data.taskId;
}

async function measureIsolation(role, ownTask) {
  const otherRole = role === 'ADMIN' ? 'USER' : 'ADMIN';
  const taskId = tasks[ownTask ? role : otherRole];
  const counts = { role, own: 0, denied: 0, leaked: 0, unexpected: 0 };
  for (let index = 0; index < 25; index++) {
    const result = await request(role, task(taskId));
    if (ownTask && result.http === 200 && result.data?.taskId === taskId) {
      counts.own++;
    } else if (!ownTask && [403, 404].includes(result.http) && result.data?.goal == null) {
      counts.denied++;
    } else if (!ownTask && result.data?.goal) {
      counts.leaked++;
    } else {
      counts.unexpected++;
    }
  }
  return counts;
}

const parallel = await Promise.all([
  measureIsolation('ADMIN', true),
  measureIsolation('USER', true),
  measureIsolation('ADMIN', false),
  measureIsolation('USER', false),
]);
console.log(JSON.stringify({ parallel }));
