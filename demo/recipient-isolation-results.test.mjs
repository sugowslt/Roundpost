import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import { p95, summarizeDeliveries, summarizeTrials } from './recipient-isolation-results.mjs';

const time = 1_800_000_000_000;
const accepted = (eventId, recipient = 'B') => ({ eventId, recipient, orderId: eventId, acceptedAt: new Date(time).toISOString() });
const attempt = (deliveryId, offset, recipient = 'B') => ({ deliveryId, recipient, receivedAtEpochMillis: time + offset });
const delivery = (eventId, status = 'SUCCEEDED', count = 1, failedAttempts = 0) =>
  ({ eventId, deliveryId: `delivery-${eventId}`, status, attemptCount: count, recordedAttempts: count, failedAttempts });

test('the frozen plan covers eight cells with 40 scheduled B requests per round and five rounds', () => {
  const script = fileURLToPath(new URL('./run-recipient-isolation.mjs', import.meta.url));
  const plan = JSON.parse(execFileSync(process.execPath, [script, '--multi-worker', '--plan-only'], { encoding: 'utf8' }));
  assert.deepEqual(plan.workerCounts, [2, 4]);
  assert.deepEqual(plan.artifacts, ['baseline', 'candidate']);
  assert.deepEqual(plan.conditions, ['fast', 'slow']);
  assert.equal(plan.rounds, 5);
  assert.equal(plan.warmupPerArtifactBlock, 1);
  assert.equal(plan.aEvents, 80);
  assert.equal(plan.bEvents, 40);
  assert.equal(plan.bIntervalMs, 100);
  assert.equal(plan.slowMs, 400);
  assert.equal(plan.requestTimeoutSeconds, 5);
});

test('policy comparison changes only the worker matrix and claim strategy', () => {
  const script = fileURLToPath(new URL('./run-recipient-isolation.mjs', import.meta.url));
  const plan = (...args) => JSON.parse(execFileSync(process.execPath,
    [script, '--multi-worker', '--plan-only', ...args], { encoding: 'utf8' }));
  assert.deepEqual(plan('--policy-jar', 'experiment.jar'), {
    ...plan(), workerCounts: [4], artifacts: ['bulk', 'single', 'rotate'],
  });
});

test('a retried delivery contributes its earliest arrival once and a hidden first attempt is excluded', () => {
  const result = summarizeDeliveries(
    [accepted('1'), accepted('2'), accepted('3'), accepted('4', 'A'), accepted('5', 'A')],
    [delivery('1', 'SUCCEEDED', 2, 1), delivery('2', 'SUCCEEDED', 2, 1), delivery('3', 'FAILED', 1, 1),
      delivery('4', 'DEAD_LETTER', 1, 1)],
    new Map([
      ['1', [attempt('delivery-1', 500), attempt('delivery-1', 40)]],
      ['2', [attempt('delivery-2', 1000)]],
      ['4', [attempt('delivery-4', 120, 'B')]],
    ]),
  );
  assert.equal(result.bP95Ms, 40);
  assert.deepEqual(result.samples.map(row => row.firstAttemptWaitMs), [40, null, null, null, null]);
  assert.deepEqual(result.b, { accepted: 3, succeeded: 2, failed: 1, unfinished: 0, missingArrival: 1,
    duplicateAttempts: 1, unexpectedArrivals: 0, failedAttempts: 3, firstAttemptSamples: 1 });
  assert.deepEqual(result.a, { accepted: 2, succeeded: 0, failed: 1, unfinished: 1, missingArrival: 1,
    duplicateAttempts: 0, unexpectedArrivals: 1, failedAttempts: 1, firstAttemptSamples: 0 });
});

test('comparison uses measured rounds only, reports incomplete cells and preserves the exact denominator', () => {
  const row = (round, wait, queries, allTerminal = true) => ({
    artifact: 'candidate', workers: 4, condition: 'slow', round, allTerminal,
    claimQueries: queries, failedClaimQueries: 0, submitErrors: [], scheduleViolations: [], bP95Ms: wait,
    samples: [{ recipient: 'B', status: 'SUCCEEDED', receiverAttempts: 1, unexpectedArrivals: 0,
      failedAttempts: 0, firstAttemptWaitMs: wait }],
  });
  const matrix = summarizeTrials([row(0, 1000, 50), row(1, 30, 5), row(2, 80, 7, false)],
    [2, 4], ['baseline', 'candidate'], 5, 40);
  assert.equal(matrix.length, 8);
  assert.equal(matrix[0].observedRounds, 0);
  assert.equal(matrix[0].claimQueriesPerSucceededDelivery, null);
  const selected = matrix.find(cell => cell.workers === 4 && cell.artifact === 'candidate' && cell.condition === 'slow');
  assert.equal(selected.bPlanned, 200);
  assert.equal(selected.b.accepted, 2);
  assert.equal(selected.b.firstAttemptSamples, 2);
  assert.equal(selected.bP95Ms, 80);
  assert.deepEqual(selected.bRoundP95Ms, { median: 55, min: 30, max: 80 });
  assert.equal(selected.claimQueriesPerSucceededDelivery, 6);
  assert.equal(selected.invalidRounds, 1);
  assert.equal(p95(Array.from({ length: 40 }, (_, index) => index + 1)), 38);
});
