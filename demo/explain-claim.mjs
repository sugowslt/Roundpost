import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { readFileSync } from 'node:fs';

const [flag, schema, ...extra] = process.argv.slice(2);
assert(flag === '--schema' && /^isolation_[0-9a-f]{32}$/.test(schema) && !extra.length,
  'Usage: node demo/explain-claim.mjs --schema isolation_<32 lowercase hex digits>');

const source = readFileSync(new URL(
  '../src/main/kotlin/com/sugowslt/roundpost/delivery/DeliveryQueue.kt', import.meta.url), 'utf8');
const now = "'2026-01-01T00:00:00Z'::timestamptz";
const a = "'00000000-0000-0000-0000-00000000000a'::uuid";
const b = "'00000000-0000-0000-0000-00000000000b'::uuid";
const token = "'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid";
const repeats = 9;
const cases = [
  { name: 'fifo20', batchSize: 20, cursor: null },
  { name: 'fifo1', batchSize: 1, cursor: null },
  { name: 'rotating1', batchSize: 1, cursor: a },
];

function claimSql({ batchSize, cursor }) {
  const key = batchSize === 1 && cursor ? 'CLAIM_SQL' : 'FALLBACK_CLAIM_SQL';
  const sql = source.match(new RegExp(`private val ${key} = """(.*?)"""\\.trimIndent\\(\\)`, 's'))?.[1];
  assert(sql && !/[;\\]/.test(sql) && /UPDATE webhook_deliveries delivery\b/.test(sql),
    `Expected one unqualified claim in ${key}`);
  const values = {
    batchSize, afterSubscriptionId: cursor ?? 'NULL', now,
    leaseUntil: `(${now} + interval '30 seconds')`, leaseToken: token,
  };
  return sql.trim().replace(/(?<!:):(\w+)/g, (_, name) => {
    assert(Object.hasOwn(values, name), `Unknown ${key} parameter: ${name}`);
    return values[name];
  });
}

// Rebuild the same indexed fixture per sample, without aborted update tuples from earlier runs.
const fixture = `
BEGIN;
SET LOCAL search_path = pg_temp, pg_catalog;
CREATE TEMP TABLE webhook_subscriptions (LIKE ${schema}.webhook_subscriptions INCLUDING INDEXES);
CREATE TEMP TABLE webhook_events (LIKE ${schema}.webhook_events INCLUDING INDEXES);
CREATE TEMP TABLE webhook_deliveries (LIKE ${schema}.webhook_deliveries INCLUDING INDEXES);

INSERT INTO webhook_subscriptions (id, name, endpoint_url, signing_secret, active, created_at, updated_at)
VALUES (${a}, 'A', 'http://localhost/a', 'fixture', true, ${now}, ${now}),
       (${b}, 'B', 'http://localhost/b', 'fixture', true, ${now}, ${now});
INSERT INTO webhook_events (id, event_type, payload, idempotency_key, request_fingerprint, created_at)
SELECT md5('event' || i)::uuid, 'fixture', '{}', 'key-' || i, repeat('0', 64),
       ${now} - (121 - i) * interval '1 second'
FROM generate_series(1, 120) i;
INSERT INTO webhook_deliveries
  (id, event_id, subscription_id, status, attempt_count, next_attempt_at, created_at, updated_at)
SELECT md5('delivery' || i)::uuid, md5('event' || i)::uuid,
       CASE WHEN i <= 80 THEN ${a} ELSE ${b} END, 'PENDING', 0, due, due, due
FROM (SELECT i, ${now} - (121 - i) * interval '1 second' AS due FROM generate_series(1, 120) i) queue;
ANALYZE webhook_subscriptions;
ANALYZE webhook_events;
ANALYZE webhook_deliveries;
`;

function sampleSql(test) {
  return `${fixture}
EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) ${claimSql(test)};
SELECT count(*) FILTER (WHERE subscription_id = ${a}),
       count(*) FILTER (WHERE subscription_id = ${b}),
       count(*) FILTER (WHERE status = 'PENDING'),
       count(*) FILTER (WHERE status = 'PROCESSING' AND lease_token = ${token}
                        AND subscription_id = ${test.cursor ? b : a})
FROM webhook_deliveries;
ROLLBACK;
`;
}

function planNodes(node) {
  const label = [node['Node Type'], node['Relation Name'], node['Index Name']].filter(Boolean).join(' ');
  return [`${label}:${node['Actual Rows']}x${node['Actual Loops']}`, ...(node.Plans ?? []).flatMap(planNodes)];
}

function summarize(test, samples) {
  const middle = Math.floor(samples.length / 2);
  function timing(key) {
    const values = samples.map(sample => sample[key]).sort((x, y) => x - y);
    return { median: values[middle], min: values[0], max: values.at(-1) };
  }
  const executionMs = timing('Execution Time');
  const { Plan: plan } = samples.find(sample => sample['Execution Time'] === executionMs.median);
  const blocks = Object.fromEntries(Object.entries(plan).filter(([key]) => key.endsWith(' Blocks')));
  return {
    name: test.name, runs: samples.length, rowsPerRun: plan['Actual Rows'],
    planningMs: timing('Planning Time'), executionMs,
    medianExecutionPlan: { blocks, nodesRowsPerLoopXLoops: planNodes(plan) },
  };
}

const schedule = [...cases]; // One unreported warm-up each. Rotate first position across measured rounds.
for (let round = 0; round < repeats; round++) {
  const start = round % cases.length;
  schedule.push(...cases.slice(start), ...cases.slice(0, start));
}
const output = execFileSync('docker', [
  'exec', '-i', 'roundpost-claim-check', 'psql', '-XqAt0', '-v', 'ON_ERROR_STOP=1',
  '-U', 'hook_relay', '-d', 'hook_relay',
], { input: schedule.map(sampleSql).join(''), encoding: 'utf8', maxBuffer: 8 * 1024 * 1024 });

const records = output.split('\0');
assert.equal(records.pop(), '', 'Incomplete psql output');
assert.equal(records.length, schedule.length * 2, 'Missing plan or queue counts');
const samples = new Map(cases.map(test => [test, []]));
for (const [i, test] of schedule.entries()) {
  const [sample] = JSON.parse(records[2 * i]);
  const label = `${test.name} round ${Math.floor(i / cases.length)}`;
  assert.equal(sample.Plan['Actual Rows'], test.batchSize, `${label}: returned rows`);
  assert.equal(records[2 * i + 1], `80|40|${120 - test.batchSize}|${test.batchSize}`, `${label}: queue counts`);
  for (const key of ['Planning Time', 'Execution Time']) {
    assert(Number.isFinite(sample[key]), `${label}: missing ${key}`);
  }
  assert(Number.isFinite(sample.Plan['Local Hit Blocks']), `${label}: missing local buffers`);
  if (i >= cases.length) samples.get(test).push(sample);
}

console.log(JSON.stringify({
  schema, queue: '80 A then 40 B, all due; rotating cursor A', warmupsPerCase: 1, concurrency: 1,
  scope: 'EXPLAIN ANALYZE with literals on indexed temp tables. No worker contention, JDBC or HTTP; not throughput.',
  results: cases.map(test => summarize(test, samples.get(test))),
}));
