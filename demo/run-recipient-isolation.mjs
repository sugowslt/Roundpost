import assert from 'node:assert/strict';
import { execFile, spawn } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { appendFileSync, createWriteStream } from 'node:fs';
import { access, mkdtemp } from 'node:fs/promises';
import { connect } from 'node:net';
import { cpus } from 'node:os';
import { resolve } from 'node:path';
import { createInterface } from 'node:readline';
import { setTimeout as delay } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';
import { parseArgs, promisify } from 'node:util';
import { p95, summarizeDeliveries, summarizeTrials } from './recipient-isolation-results.mjs';

const { values: args } = parseArgs({ options: {
  baseline: { type: 'string' },
  candidate: { type: 'string' },
  'policy-jar': { type: 'string' },
  'database-container': { type: 'string' },
  output: { type: 'string', default: '.' },
  rounds: { type: 'string', default: '5' },
  python: { type: 'string', default: 'python' },
  'crash-only': { type: 'boolean', default: false },
  'multi-worker': { type: 'boolean', default: false },
  'plan-only': { type: 'boolean', default: false },
} });
const rounds = Number(args.rounds);
assert.ok(Number.isInteger(rounds) && rounds >= 1, 'Use a positive integer for --rounds');
const multi = args['multi-worker'];
const policyJar = args['policy-jar'];
if (policyJar) assert.ok(multi && !args.baseline && !args.candidate && !args['crash-only'],
  'Use --policy-jar with --multi-worker only');
const pollMs = 1000;
const slowMs = 400;
const multiPlan = {
  workerCounts: policyJar ? [4] : [2, 4],
  artifacts: policyJar ? ['bulk', 'single', 'rotate'] : ['baseline', 'candidate'],
  conditions: ['fast', 'slow'],
  rounds, warmupPerArtifactBlock: 1,
  aEvents: 80, aSubmissionConcurrency: 8, bEvents: 40, firstBMs: 1250, bIntervalMs: 100,
  bStartLagLimitMs: 50, terminalTimeoutMs: 180_000, receiverDrainMs: 100,
  workerHttpConcurrencyPerJvm: 1, poolSizePerJvm: 4, heapMaxMiBPerJvm: 512, activeProcessorsPerJvm: 2,
  pollMs, slowMs, batchSize: 20, requestTimeoutSeconds: 5, leaseSeconds: 30,
  latency: 'API acceptedAt to receiver arrival as first HTTP attempt proxy, when all attempts are observed',
};
if (args['plan-only']) {
  assert.ok(multi, '--plan-only requires --multi-worker');
  console.log(JSON.stringify(multiPlan, null, 2));
  process.exit(0);
}

assert.ok((args.baseline || policyJar) && args['database-container'],
  'Required options: --baseline BOOT_JAR --database-container LOCAL_POSTGRES');
assert.ok(!multi || policyJar || args.candidate, '--multi-worker requires both --baseline and --candidate');
assert.match(args['database-container'], /^[a-zA-Z0-9][a-zA-Z0-9_.-]*$/);

const artifacts = policyJar ? multiPlan.artifacts.map(label => ({ label, jar: resolve(policyJar) }))
  : [{ label: 'baseline', jar: resolve(args.baseline) }];
if (args.candidate) artifacts.push({ label: 'candidate', jar: resolve(args.candidate) });
await Promise.all(artifacts.map(({ jar }) => access(jar)));
const runDirectory = await mkdtemp(resolve(args.output, 'recipient-isolation-'));
const receiverScript = fileURLToPath(new URL('./webhook-receiver.py', import.meta.url));
const workerPorts = [18220, 18223, 18224, 18225];
const localApi = port => `http://127.0.0.1:${port}`;
const api = localApi(workerPorts[0]);
const receivers = { A: 18221, B: 18222 };
const aEvents = 12;
const bEvents = 6;
const firstBMs = 1250;
const bIntervalMs = 100;
const responses = new Map();
const children = new Set();
const run = promisify(execFile);
const { stdout: postgresPort } = await run('docker', ['port', args['database-container'], '5432/tcp']);
assert.equal(postgresPort.trim(), '127.0.0.1:15432', 'Pass the local PostgreSQL test container bound to 127.0.0.1:15432');

function verifyUnusedPort(port) {
  return new Promise((resolvePort, reject) => {
    const socket = connect({ host: '127.0.0.1', port });
    socket.once('connect', () => {
      socket.destroy();
      reject(new Error(`The local experiment port ${port} is already in use`));
    });
    socket.once('error', error => {
      if (error.code === 'ECONNREFUSED') resolvePort();
      else reject(error);
    });
  });
}

async function request(url, method = 'GET', expectedStatus = 200, data, headers = {}) {
  const response = await fetch(url, {
    method,
    headers: { 'Content-Type': 'application/json', ...headers },
    body: data === undefined ? undefined : JSON.stringify(data),
    signal: AbortSignal.timeout(5000),
  });
  assert.equal(response.status, expectedStatus, `${method} ${url}: ${response.status}`);
  return response.json();
}

function launch(executable, launchArgs, logName, env, readyPattern, onLine = () => {}) {
  const child = spawn(executable, launchArgs, {
    env: { ...process.env, ...env },
    windowsHide: true,
    stdio: ['ignore', 'pipe', 'pipe'],
  });
  const service = { child, ready: false, error: null };
  children.add(child);
  const log = createWriteStream(resolve(runDirectory, `${logName}.log`));
  child.stdout.on('data', chunk => log.write(chunk));
  child.stderr.on('data', chunk => log.write(chunk));
  createInterface({ input: child.stdout }).on('line', line => {
    if (readyPattern.test(line)) service.ready = true;
    onLine(line);
  });
  child.once('error', error => { service.error = error; });
  child.once('close', () => {
    children.delete(child);
    log.end();
  });
  return service;
}

async function stop(child, signal = 'SIGTERM') {
  if (!children.has(child)) return;
  const closed = once(child, 'close');
  child.kill(signal);
  await closed;
}

async function waitFor(check, label, timeoutMs = 30_000, service) {
  const until = performance.now() + timeoutMs;
  let latestError;
  while (performance.now() < until) {
    if (service?.error) throw new Error(`${label} could not start`, { cause: service.error });
    if (service && !children.has(service.child)) throw new Error(`${label} exited before becoming ready`);
    try {
      const result = await check();
      if (result) return result;
    } catch (error) {
      latestError = error;
    }
    await delay(25);
  }
  throw new Error(`${label} timed out`, { cause: latestError });
}

function receive(recipient, line) {
  if (!line.startsWith('{')) return;
  const record = JSON.parse(line);
  const key = record.payload.orderId;
  const previous = responses.get(key) ?? [];
  previous.push({ ...record, recipient });
  responses.set(key, previous);
}

const metricPrefixes = new Map();
async function claimCount(port = workerPorts[0], outcome = 'succeeded') {
  const prefix = metricPrefixes.get(port);
  assert.ok(prefix, 'Worker startup not observed');
  const metric = await request(`${localApi(port)}/actuator/metrics/${prefix}.delivery.claim?tag=outcome:${outcome}`);
  const count = metric.measurements.find(({ statistic }) => statistic === 'COUNT')?.value;
  assert.ok(Number.isSafeInteger(count) && count >= 0, 'Missing claim count');
  return count;
}

async function database(query, schema) {
  const sql = schema ? `SET search_path TO ${schema}; ${query}` : query;
  const { stdout } = await run('docker', [
    'exec', args['database-container'], 'psql', '-X', '-v', 'ON_ERROR_STOP=1',
    '-U', 'hook_relay', '-d', 'hook_relay', '-qAtc', sql,
  ], { timeout: 10000 });
  return stdout.trim();
}

function emit(record) {
  if (policyJar) appendFileSync(resolve(runDirectory, 'trials.jsonl'), JSON.stringify(record) + '\n');
  console.log(JSON.stringify(record));
}

async function prepareTrial(condition) {
  const runId = randomUUID();
  const types = { A: `isolation.a.${runId}`, B: `isolation.b.${runId}` };
  const accepted = [];
  for (const [recipient, port] of Object.entries(receivers)) {
    const path = recipient === 'A' && condition === 'slow' ? '/webhooks/delay' : '/webhooks';
    await request(`${api}/api/v1/subscriptions`, 'POST', 201, {
      name: `isolation-${recipient}-${runId}`,
      endpointUrl: `http://127.0.0.1:${port}${path}`,
      eventTypes: [types[recipient]],
    });
  }

  async function enqueue(recipient, number, submittedAtMs) {
    const orderId = `${runId}-${recipient}-${number}`;
    const response = await request(`${api}/api/v1/events/${types[recipient]}`, 'POST', 202, {
      orderId,
    }, { 'Idempotency-Key': orderId });
    assert.equal(response.deliveryCount, 1);
    assert.equal(response.replayed, false);
    accepted.push({ recipient, orderId, submittedAtMs, ...response });
  }
  return { accepted, enqueue };
}

async function trial(artifact, round, condition) {
  const { accepted, enqueue } = await prepareTrial(condition);
  const count = await claimCount();
  const claimsBefore = await waitFor(async () => {
    const current = await claimCount();
    return current > count ? current : null;
  }, 'idle worker poll');
  const started = performance.now();
  for (let index = 0; index < aEvents; index += 1) {
    await enqueue('A', index, Math.round(performance.now() - started));
  }
  assert.ok(performance.now() - started < pollMs * 0.8, 'Could not enqueue the A backlog before the poll');
  for (let index = 0; index < bEvents; index += 1) {
    await delay(Math.max(0, started + firstBMs + index * bIntervalMs - performance.now()));
    await enqueue('B', index, Math.round(performance.now() - started));
  }

  await waitFor(() => accepted.every(event => responses.has(event.orderId)), 'all receiver arrivals');
  const ids = accepted.map(({ eventId }) => {
    assert.match(eventId, /^[a-f\d-]{36}$/);
    return `'${eventId}'`;
  }).join(', ');
  const summarySql = `
    SELECT count(*),
           count(*) FILTER (WHERE d.status = 'SUCCEEDED' AND d.attempt_count = 1),
           count(a.id) FILTER (WHERE a.attempt_number = 1 AND a.outcome = 'SUCCEEDED')
    FROM webhook_deliveries d
    LEFT JOIN webhook_delivery_attempts a ON a.delivery_id = d.id
    WHERE d.event_id IN (${ids})`;
  await waitFor(async () => await database(summarySql) === '18|18|18', 'all 18 successful DB results');
  const claimQueries = (await claimCount()) - claimsBefore;
  const samples = accepted.map(({ orderId, acceptedAt, recipient, submittedAtMs }) => {
    const attempts = responses.get(orderId);
    assert.equal(attempts.length, 1);
    const [first] = attempts;
    assert.equal(first.recipient, recipient);
    assert.equal(first.responseStatus, 204);
    if (recipient === 'A' && condition === 'slow') assert.equal(first.delayMillis, slowMs);
    const firstAttemptWaitMs = first.receivedAtEpochMillis - Date.parse(acceptedAt);
    assert.ok(firstAttemptWaitMs >= 0);
    return {
      orderId, recipient, submittedAtMs, acceptedAt, receivedAtEpochMillis: first.receivedAtEpochMillis,
      firstAttemptWaitMs, deliveryId: first.deliveryId,
    };
  });

  const aWaits = samples.filter(sample => sample.recipient === 'A').map(sample => sample.firstAttemptWaitMs);
  const bWaits = samples.filter(sample => sample.recipient === 'B').map(sample => sample.firstAttemptWaitMs);
  emit({
    artifact: artifact.label, round, condition,
    aCompleted: aWaits.length, bCompleted: bWaits.length,
    aP95Ms: p95(aWaits), bP95Ms: p95(bWaits),
    claimQueries, errors: 0, samples,
  });
}

function startApp(artifact, block, port = workerPorts[0], schema) {
  const jdbc = 'jdbc:postgresql://127.0.0.1:15432/hook_relay';
  // The archived baseline and candidate JARs predate the Roundpost rename.
  const ready = /Started (Roundpost|HookRelay)ApplicationKt in /;
  metricPrefixes.delete(port);
  let verifiedPolicy = !policyJar;
  const settings = {
    SECURITY_OPERATOR_TOKEN: 'local-demo-isolation-operator-token',
    SECURITY_ALLOWED_SCHEMES: 'http,https',
    SECURITY_ALLOW_NON_PUBLIC_TARGETS: 'true',
    WORKER_ENABLED: 'true',
    WORKER_BATCH_SIZE: '20',
    WORKER_LEASE_SECONDS: '30',
    WORKER_REQUEST_TIMEOUT_SECONDS: '5',
    WORKER_POLL_INTERVAL_MILLIS: String(pollMs),
  };
  const workerEnv = Object.fromEntries(Object.entries(settings).flatMap(([key, value]) =>
    [[`ROUNDPOST_${key}`, value], [`HOOK_RELAY_${key}`, value]]));
  return launch('java', [
    '-Xms128m', '-Xmx512m', '-XX:ActiveProcessorCount=2',
    ...(policyJar ? ['-Dexperiment.claim=' + artifact.label] : []), '-jar', artifact.jar,
    '--server.address=127.0.0.1', `--server.port=${port}`,
    ...(schema ? [`--spring.flyway.default-schema=${schema}`, `--spring.datasource.hikari.maximum-pool-size=${multiPlan.poolSizePerJvm}`] : []),
  ], `${artifact.label}-${block}${schema ? `-${port}` : ''}`, {
    DB_URL: schema ? `${jdbc}?currentSchema=${schema}` : jdbc,
    DB_USERNAME: 'hook_relay', DB_PASSWORD: 'hook_relay',
    ...workerEnv,
  }, ready, line => {
    if (line.includes('claim-experiment.policy=' + artifact.label)) verifiedPolicy = true;
    const match = ready.exec(line);
    if (match && verifiedPolicy) metricPrefixes.set(port, match[1].toLowerCase());
  });
}

function waitForApp(app, label, port = workerPorts[0]) {
  return waitFor(async () => app.ready && (await request(`${localApi(port)}/actuator/health`)).status === 'UP',
    label, 60_000, app);
}

async function runBlock(artifact, block, trials) {
  const app = startApp(artifact, block);
  try {
    await waitForApp(app, 'application startup');
    assert.equal(await database("SELECT count(*) FROM webhook_deliveries WHERE status IN ('PENDING','PROCESSING','RETRY_WAIT')"), '0');
    await trial(artifact, 0, 'fast');
    for (const { round, conditions } of trials) {
      for (const condition of conditions) await trial(artifact, round, condition);
    }
  } finally {
    await stop(app.child);
  }
}

async function claimTotals(ports) {
  const counts = await Promise.all(ports.map(port => Promise.all([
    claimCount(port, 'succeeded'),
    claimCount(port, 'failed'),
  ])));
  return {
    succeeded: counts.reduce((total, [succeeded]) => total + succeeded, 0),
    failed: counts.reduce((total, [, failed]) => total + failed, 0),
  };
}

async function readDeliveries(accepted, schema) {
  if (accepted.length === 0) return [];
  const ids = accepted.map(({ eventId }) => {
    assert.match(eventId, /^[a-f\d]{8}-(?:[a-f\d]{4}-){3}[a-f\d]{12}$/);
    return `'${eventId}'`;
  }).join(', ');
  const rows = await database(`
    SELECT coalesce(json_agg(results), '[]'::json) FROM (
      SELECT d.event_id AS "eventId", d.id AS "deliveryId", d.status, d.attempt_count AS "attemptCount",
             count(a.id)::int AS "recordedAttempts",
             (count(a.id) FILTER (WHERE a.outcome <> 'SUCCEEDED'))::int AS "failedAttempts"
      FROM webhook_deliveries d
      LEFT JOIN webhook_delivery_attempts a ON a.delivery_id = d.id
      WHERE d.event_id IN (${ids})
      GROUP BY d.id
    ) results`, schema);
  return JSON.parse(rows);
}

async function multiTrial(artifact, round, condition, ports, schema) {
  const { accepted, enqueue } = await prepareTrial(condition);
  const before = await claimTotals(ports);
  const started = performance.now();
  const submitErrors = [];
  const bStartLagMs = [];
  const scheduleViolations = [];
  let aFinishedAtMs;

  async function submit(recipient, index) {
    const submittedAtMs = Math.round(performance.now() - started);
    try {
      await enqueue(recipient, index, submittedAtMs);
    } catch (error) {
      submitErrors.push({ recipient, index, submittedAtMs, message: error.message });
    }
  }

  async function enqueueA() {
    for (let first = 0; first < multiPlan.aEvents; first += multiPlan.aSubmissionConcurrency) {
      const count = Math.min(multiPlan.aEvents - first, multiPlan.aSubmissionConcurrency);
      await Promise.all(Array.from({ length: count }, (_, index) => submit('A', first + index)));
    }
    aFinishedAtMs = Math.round(performance.now() - started);
  }

  async function enqueueB() {
    for (let index = 0; index < multiPlan.bEvents; index += 1) {
      const scheduledAt = started + multiPlan.firstBMs + index * multiPlan.bIntervalMs;
      while (performance.now() < scheduledAt) await delay(Math.ceil(scheduledAt - performance.now()));
      bStartLagMs.push(Math.round(performance.now() - scheduledAt));
      await submit('B', index);
    }
  }

  await Promise.all([enqueueA(), enqueueB()]);
  if (aFinishedAtMs > multiPlan.firstBMs) scheduleViolations.push('A submissions extended beyond the scheduled first B');
  if (Math.max(...bStartLagMs) > multiPlan.bStartLagLimitMs) scheduleViolations.push('A B submission missed its scheduled time by over 50 ms');

  const deadline = performance.now() + multiPlan.terminalTimeoutMs;
  let deliveries = [];
  let allTerminal = false;
  while (performance.now() < deadline) {
    deliveries = await readDeliveries(accepted, schema);
    allTerminal = deliveries.length === accepted.length &&
      deliveries.every(row => ['SUCCEEDED', 'FAILED', 'DEAD_LETTER'].includes(row.status));
    if (allTerminal) break;
    await delay(250);
  }
  const after = await claimTotals(ports);
  const failedClaimQueries = after.failed - before.failed;
  const claimQueries = after.succeeded - before.succeeded + failedClaimQueries;
  await delay(multiPlan.receiverDrainMs);
  const results = summarizeDeliveries(accepted, deliveries, responses);
  const completed = results.a.succeeded + results.b.succeeded;
  const row = {
    artifact: artifact.label, workers: ports.length, round, condition, schema, allTerminal,
    submitted: { a: multiPlan.aEvents, b: multiPlan.bEvents }, submitErrors,
    aFinishedAtMs, bStartLagMs, scheduleViolations, claimQueries, failedClaimQueries,
    claimQueriesPerSucceededDelivery: completed ? claimQueries / completed : null,
    ...results,
  };
  emit(row);
  for (const { orderId } of accepted) responses.delete(orderId);
  return row;
}

async function createRunSchema() {
  const schema = `isolation_${randomUUID().replaceAll('-', '')}`;
  await database(`CREATE SCHEMA ${schema}`);
  return schema;
}

async function runMultiBlock(artifact, { round, conditions }, workers, trials) {
  const schema = await createRunSchema();
  const ports = workerPorts.slice(0, workers);
  const apps = [];
  try {
    const start = async port => {
      const app = startApp(artifact, `${workers}w-${round}`, port, schema);
      apps.push(app);
      await waitForApp(app, `worker on ${port}`, port);
      assert.ok(metricPrefixes.has(port), 'Missing policy marker: build the JAR with demo/claim-policies.patch');
    };
    await start(ports[0]);
    await Promise.all(ports.slice(1).map(start));
    const warm = await multiTrial(artifact, 0, 'fast', ports, schema);
    if (!warm.allTerminal || warm.submitErrors.length) throw new Error(`Warm-up did not finish cleanly in ${schema}`);
    for (const condition of conditions) {
      const trialResult = await multiTrial(artifact, round, condition, ports, schema);
      trials.push(trialResult);
      if (!trialResult.allTerminal) break;
    }
  } finally {
    await Promise.all(apps.map(({ child }) => stop(child)));
  }
}

async function verifyCrashRecovery(artifact, workers = 1) {
  const schema = workers === 1 ? undefined : await createRunSchema();
  const apps = [startApp(artifact, `${workers}w-crash`, workerPorts[0], schema)];
  const [owner] = apps;
  try {
    await waitForApp(owner, 'application startup');
    const orderId = randomUUID();
    const eventType = `isolation.crash.${orderId}`;
    await request(`${api}/api/v1/subscriptions`, 'POST', 201, {
      name: `isolation-crash-${orderId}`,
      endpointUrl: `http://127.0.0.1:${receivers.A}/webhooks/hold-once`,
      eventTypes: [eventType],
    });
    const accepted = await request(`${api}/api/v1/events/${eventType}`, 'POST', 202, {
      orderId,
    }, { 'Idempotency-Key': orderId });
    assert.equal(accepted.deliveryCount, 1);
    const held = await waitFor(() => responses.get(orderId)?.[0], 'first receiver arrival');
    assert.equal(held.responseStatus, 'HELD');
    assert.match(held.deliveryId, /^[a-f\d-]{36}$/);
    const stateSql = `
      SELECT concat_ws('|', d.status, d.attempt_count, count(a.id),
          coalesce(extract(epoch FROM d.lease_until)::text, ''),
          coalesce(extract(epoch FROM min(a.started_at))::text, ''))
      FROM webhook_deliveries d
      LEFT JOIN webhook_delivery_attempts a ON a.delivery_id = d.id
      WHERE d.id = '${held.deliveryId}'
      GROUP BY d.id`;
    const processing = await database(stateSql, schema);
    const [state, attempts, stored, deadline] = processing.split('|');
    assert.deepEqual([state, attempts, stored], ['PROCESSING', '0', '0']);
    assert.ok(Number(deadline) * 1000 > Date.now());
    await stop(owner.child, 'SIGKILL');
    assert.equal(await database(stateSql, schema), processing);

    // Kill while the receiver is holding the first attempt, before the HTTP timeout.
    if (workers > 1) {
      await Promise.all(workerPorts.slice(1, workers).map(async port => {
        const peer = startApp(artifact, `${workers}w-crash`, port, schema);
        apps.push(peer);
        await waitForApp(peer, `peer on ${port}`, port);
      }));
      assert.ok(Number(deadline) * 1000 > Date.now(), 'Peers must be ready before lease expiry');
      assert.equal(await database(stateSql, schema), processing);
    }

    if (workers === 1) {
      const restarted = startApp(artifact, 'restarted');
      apps.push(restarted);
      await waitForApp(restarted, 'application restart');
    }
    const recovered = await waitFor(async () => {
      const current = await database(stateSql, schema);
      return current.startsWith('SUCCEEDED|') ? current : null;
    }, 'lease recovery', 45_000);
    const [finalState, completed, recorded, , started] = recovered.split('|');
    assert.deepEqual([finalState, completed, recorded], ['SUCCEEDED', '1', '1']);
    assert.ok(Number(started) >= Number(deadline));
    const delivered = responses.get(orderId);
    assert.deepEqual(delivered.map(attempt => [attempt.deliveryId, attempt.responseStatus]), [
      [held.deliveryId, 'HELD'], [held.deliveryId, 204],
    ]);
    emit({ test: 'crash recovery', artifact: artifact.label, workers, schema,
      deliveryId: held.deliveryId, before: 'PROCESSING|0|0',
      after: 'SUCCEEDED|1|1', receiverAttempts: delivered.length, reclaimedAfterLeaseExpiry: true });
  } finally {
    await Promise.all(apps.map(({ child }) => stop(child)));
  }
}

emit({
  runDirectory, mode: args['crash-only'] ? 'crash' : 'measurement',
  ...(multi ? multiPlan : { workers: 1, outboundConcurrency: 1, batchSize: 20, pollMs, slowMs,
    aEvents, bEvents, firstBMs, bIntervalMs, rounds, warmupRound: 0 }),
  hostLogicalCpus: cpus().length,
});
try {
  await Promise.all([...(multi ? workerPorts : workerPorts.slice(0, 1)), ...Object.values(receivers)].map(verifyUnusedPort));
  for (const [recipient, port] of Object.entries(receivers)) {
    const service = launch(args.python, ['-u', receiverScript], `receiver-${recipient}`, {
      WEBHOOK_LISTEN_HOST: '127.0.0.1', WEBHOOK_LISTEN_PORT: String(port), WEBHOOK_DELAY_MILLIS: String(slowMs),
    }, new RegExp(`^webhook receiver listening on ${port}$`), line => receive(recipient, line));
    await waitFor(() => service.ready && request(`http://127.0.0.1:${port}/health`),
      `receiver ${recipient} startup`, 30_000, service);
  }
  const trialSchedule = Array.from({ length: rounds }, (_, index) => ({
    round: index + 1,
    conditions: index % 2 === 0 ? ['fast', 'slow'] : ['slow', 'fast'],
  }));
  if (args['crash-only']) {
    if (multi) {
      for (const workers of multiPlan.workerCounts) {
        for (const artifact of artifacts) await verifyCrashRecovery(artifact, workers);
      }
    } else {
      await verifyCrashRecovery(artifacts.at(-1));
    }
  } else if (multi) {
    const measured = [];
    try {
      for (const scheduled of trialSchedule) {
        const first = (scheduled.round - 1) % artifacts.length;
        const order = artifacts.slice(first).concat(artifacts.slice(0, first));
        const workerOrder = scheduled.round % 2 === 1 ? multiPlan.workerCounts : [...multiPlan.workerCounts].reverse();
        for (const workers of workerOrder) {
          for (const artifact of order) await runMultiBlock(artifact, scheduled, workers, measured);
        }
      }
    } finally {
      const comparison = summarizeTrials(measured, multiPlan.workerCounts, multiPlan.artifacts, rounds, multiPlan.bEvents);
      emit({ type: 'multi-worker-comparison', comparison });
      if (comparison.some(cell => cell.observedRounds !== rounds || cell.invalidRounds > 0)) process.exitCode = 2;
    }
  } else if (artifacts.length === 1) {
    await runBlock(artifacts[0], 1, trialSchedule);
  } else {
    for (const scheduled of trialSchedule) {
      const order = scheduled.round % 2 === 1 ? artifacts : [...artifacts].reverse();
      for (const artifact of order) await runBlock(artifact, scheduled.round, [scheduled]);
    }
  }
} finally {
  for (const child of children) await stop(child);
}
