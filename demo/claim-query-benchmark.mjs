import { execFileSync } from 'node:child_process';
import { readFileSync, writeFileSync, mkdirSync, readdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { createHash } from 'node:crypto';

// Local-only SQL microbenchmark. Start the named, isolated container separately.
const container = process.env.CLAIM_BENCH_CONTAINER ?? 'hookrelay-claim-perf-20261212';
const mode = process.argv[2] ?? 'baseline';
const dir = resolve('.tmp/claim-query');
mkdirSync(dir, { recursive: true });
function sql(input) {
  return execFileSync('docker', ['exec', '-i', container, 'psql', '-XqAt', '-v', 'ON_ERROR_STOP=1', '-U', 'postgres', '-d', 'postgres'], { input, encoding: 'utf8', maxBuffer: 20 * 1024 * 1024 }).trim();
}
function sourceQuery(fallback = false, baseline = false) {
  const path = 'src/main/kotlin/com/sugowslt/roundpost/delivery/DeliveryQueue.kt';
  const baselinePath = 'src/main/kotlin/com/sugowslt/hookrelay/delivery/DeliveryQueue.kt';
  const source = baseline ? execFileSync('git', ['show', `24f75c8:${baselinePath}`], { encoding:'utf8' }) : readFileSync(path, 'utf8');
  return source.match(new RegExp(`private val ${fallback ? 'FALLBACK_CLAIM_SQL' : 'CLAIM_SQL'} = """([\\s\\S]*?)"""`))[1];
}
const now = "'2026-12-12T00:00:00Z'::timestamptz";
function bind(query, cursor) {
  const values = { now, leaseUntil: "'2026-12-12T00:00:30Z'::timestamptz", leaseToken: "'ffffffff-ffff-ffff-ffff-ffffffffffff'::uuid", batchSize: '1', afterSubscriptionId: cursor == null ? 'NULL' : `'${cursor}'::uuid` };
  return query.replace(/:(now|leaseUntil|leaseToken|batchSize|afterSubscriptionId)\b/g, (_, name) => values[name]);
}
function initialize(schema) {
  if (sql(`SELECT count(*) FROM information_schema.schemata WHERE schema_name='${schema}'`) === '1') return;
  const migrations = readdirSync('src/main/resources/db/migration').filter(f => f.endsWith('.sql')).sort();
  sql(`CREATE SCHEMA ${schema}; SET search_path TO ${schema};\n` + migrations.filter(f => mode !== 'baseline' || !f.startsWith('V4')).map(f => readFileSync(`src/main/resources/db/migration/${f}`, 'utf8')).join('\n') + `
    INSERT INTO webhook_subscriptions SELECT md5('sub' || i)::uuid, 'fixture', 'http://localhost/fixture', 'synthetic-fixture', true, ${now}, ${now} FROM generate_series(1,1000) i;
    INSERT INTO webhook_events SELECT md5('event' || i)::uuid, 'fixture', '{}', 'fixture-' || i, repeat('0',64), ${now} FROM generate_series(1,60000) i;
    INSERT INTO webhook_deliveries (id,event_id,subscription_id,status,attempt_count,next_attempt_at,lease_until,created_at,updated_at)
    SELECT md5('delivery' || i)::uuid,md5('event' || i)::uuid,md5('sub' || (1+(i%1000)))::uuid,
      CASE i%5 WHEN 0 THEN 'PROCESSING' WHEN 1 THEN 'RETRY_WAIT' ELSE 'PENDING' END,0,
      ${now} + CASE WHEN i%5=2 THEN interval '1 day' ELSE -interval '1 hour' END,
      CASE WHEN i%5=0 THEN ${now}-interval '1 second' ELSE NULL END,${now},${now}
    FROM generate_series(1,60000) i; ANALYZE;
  `);
}
function explain(schema, query, cursor) {
  return JSON.parse(sql(`BEGIN; SET LOCAL search_path TO ${schema}; EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) ${bind(query,cursor)}; ROLLBACK;`))[0];
}
if (mode === 'baseline') {
  initialize('claim_before');
  const query = sourceQuery(false, true);
  writeFileSync(`${dir}/baseline.sql`, query);
  const plan = explain('claim_before', query, '80000000-0000-0000-0000-000000000000');
  writeFileSync(`${dir}/baseline-plan.json`, JSON.stringify(plan,null,2));
  console.log(JSON.stringify({ executionMs: plan['Execution Time'], artifact: `${dir}/baseline-plan.json` },null,2));
} else {
  initialize('claim_after');
  const before = readFileSync(`${dir}/baseline.sql`, 'utf8');
  const after = sourceQuery();
  const scenarios = { rotated: '80000000-0000-0000-0000-000000000000', wrap: 'ffffffff-ffff-ffff-ffff-ffffffffffff', oldest: null };
  const results = {};
  for (const [name,cursor] of Object.entries(scenarios)) {
    const expected = sql(`SET search_path TO claim_before; SELECT id FROM webhook_deliveries WHERE (status IN ('PENDING','RETRY_WAIT') AND next_attempt_at<=${now}) OR (status='PROCESSING' AND lease_until<=${now}) ORDER BY CASE WHEN ${cursor == null ? 'NULL' : `'${cursor}'::uuid`} IS NULL THEN 0 WHEN subscription_id > ${cursor == null ? 'NULL' : `'${cursor}'::uuid`} THEN 0 ELSE 1 END, CASE WHEN ${cursor == null ? 'NULL' : `'${cursor}'::uuid`} IS NOT NULL THEN subscription_id END,next_attempt_at,id LIMIT 1;`);
    const samples = { before: [], after: [] };
    let correct = 0;
    for (let round=-1;round<7;round++) {
      for (const side of ['before','after']) {
        const schema = `claim_${side}`;
        const query = side==='before'?before:cursor == null ? sourceQuery(true) : after;
        const actual = sql(`BEGIN; SET LOCAL search_path TO ${schema}; ${bind(query,cursor)}; ROLLBACK;`).split('|')[0];
        if (actual !== expected) throw new Error(`${name}/${side}: wrong row ${actual}, expected ${expected}`);
        if (round>=0) correct++;
        const plan = explain(schema,query,cursor);
        if (plan.Plan['Actual Rows'] !== 1) throw new Error(`${name}/${side}: timed query did not return one row`);
        if (round>=0) samples[side].push(plan['Execution Time']);
        if (round===0) writeFileSync(`${dir}/${name}-${side}-plan.json`,JSON.stringify(plan,null,2));
      }
    }
    results[name] = { samples, correct, expected:14, errors:0, summary:Object.fromEntries(Object.entries(samples).map(([k,v])=>[k,{medianMs:[...v].sort((a,b)=>a-b)[3],minMs:Math.min(...v),maxMs:Math.max(...v)}])) };
  }
  writeFileSync(`${dir}/comparison.json`,JSON.stringify(results,null,2));
  const metadata = {
    image: execFileSync('docker',['image','inspect','postgres:17-alpine','--format','{{.Id}}'],{encoding:'utf8'}).trim(),
    version:sql('SELECT version();'),
    settings:sql("SELECT name,setting FROM pg_settings WHERE name IN ('work_mem','shared_buffers','max_parallel_workers_per_gather','jit');"),
    counts:sql("SELECT status,count(*) FROM claim_after.webhook_deliveries GROUP BY status ORDER BY status;"),
    indexBytes:sql("SELECT pg_relation_size('claim_after.idx_webhook_deliveries_recipient_claim');"),
    beforeSha256:createHash('sha256').update(before).digest('hex'),
    afterSha256:createHash('sha256').update(after).digest('hex'),
    measuredPerSidePerScenario:7, warmupsPerSidePerScenario:1, concurrency:1,
    scope:'SQL execution only, includes locking, update and joins; rollback restores rows. Excludes network, JDBC, HTTP and end-to-end worker throughput.',
  };
  writeFileSync(`${dir}/metadata.json`,JSON.stringify(metadata,null,2));
  console.log(JSON.stringify(results,null,2));
}
