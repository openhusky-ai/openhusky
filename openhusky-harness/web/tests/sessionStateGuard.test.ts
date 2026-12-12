import test from 'node:test';
import assert from 'node:assert/strict';
import {
  createSessionStateGuard,
  type SessionDetailLike,
} from '../src/lib/sessionStateGuard.ts';

interface MockDetail extends SessionDetailLike {
  entries: string[];
}

function makeDetail(
  id: string,
  overrides: Partial<MockDetail> = {},
): MockDetail {
  return {
    id,
    modelId: 'gpt-4.1',
    reasoningEffort: 'NONE',
    permissionMode: 'approval-required',
    updatedAt: '2026-06-01T00:00:00Z',
    entries: ['e1'],
    ...overrides,
  };
}

test('switching A -> B blocks delayed field and detail responses for A from contaminating B', () => {
  const guard = createSessionStateGuard();

  // View A
  guard.beginView();
  let activeSessionId: string | null = 'session-A';
  let detail: MockDetail | null = makeDetail('session-A', {
    modelId: 'model-a0',
    permissionMode: 'approval-required',
  });

  const modelTokenA = guard.beginMutation('session-A', 'model');
  const effortTokenA = guard.beginMutation('session-A', 'effort');
  const permTokenA = guard.beginMutation('session-A', 'permission');
  const detailTokenA = guard.beginMutation('session-A', 'detail');

  // Switch to B (beginView bumps generation immediately before B even finishes loading)
  guard.beginView();
  assert.equal(guard.canApply(modelTokenA, activeSessionId), false);
  assert.equal(guard.canApply(detailTokenA, activeSessionId), false);

  // B finishes loading
  activeSessionId = 'session-B';
  const detailB = makeDetail('session-B', {
    modelId: 'model-b0',
    reasoningEffort: 'LOW',
    permissionMode: 'read-only',
    entries: ['b1'],
  });
  detail = detailB;

  // Delayed responses for A arrive while viewing B
  detail = guard.applyFieldPatch(
    detail,
    makeDetail('session-A', { modelId: 'model-a1', updatedAt: '2026-06-01T00:01:00Z' }),
    modelTokenA,
    activeSessionId,
  );
  detail = guard.applyFieldPatch(
    detail,
    makeDetail('session-A', { reasoningEffort: 'HIGH', updatedAt: '2026-06-01T00:01:01Z' }),
    effortTokenA,
    activeSessionId,
  );
  detail = guard.applyFieldPatch(
    detail,
    makeDetail('session-A', { permissionMode: 'auto-approve', updatedAt: '2026-06-01T00:01:02Z' }),
    permTokenA,
    activeSessionId,
  );
  detail = guard.applyDetail(
    detail,
    makeDetail('session-A', { modelId: 'model-a1', entries: ['a-compacted'] }),
    detailTokenA,
    activeSessionId,
  );

  assert.deepEqual(detail, detailB);
});

test('switching A -> B -> A rejects stale responses started in the earlier view of A', () => {
  const guard = createSessionStateGuard();

  guard.beginView(); // viewSeq 1 (A)
  const staleModelA = guard.beginMutation('session-A', 'model');
  const staleDetailA = guard.beginMutation('session-A', 'detail');

  guard.beginView(); // viewSeq 2 (B)
  guard.beginView(); // viewSeq 3 (back to A, freshly loaded)

  const freshA = makeDetail('session-A', { modelId: 'fresh-model', entries: ['e1', 'e2'] });
  const afterStaleField = guard.applyFieldPatch(
    freshA,
    makeDetail('session-A', { modelId: 'stale-model' }),
    staleModelA,
    'session-A',
  );
  const afterStaleDetail = guard.applyDetail(
    freshA,
    makeDetail('session-A', { modelId: 'stale-model', entries: ['old'] }),
    staleDetailA,
    'session-A',
  );

  assert.equal(afterStaleField, freshA);
  assert.equal(afterStaleDetail, freshA);
});

test('same-session out-of-order responses for the same field never roll back newer selections', () => {
  const guard = createSessionStateGuard();
  guard.beginView();

  let detail: MockDetail | null = makeDetail('session-A', {
    modelId: 'm0',
    reasoningEffort: 'NONE',
    permissionMode: 'approval-required',
  });

  // Model M1 starts before M2, but M2 resolves first
  const m1 = guard.beginMutation('session-A', 'model');
  const m2 = guard.beginMutation('session-A', 'model');

  detail = guard.applyFieldPatch(
    detail,
    makeDetail('session-A', { modelId: 'm2', updatedAt: 't2' }),
    m2,
    'session-A',
  );
  assert.equal(detail?.modelId, 'm2');

  detail = guard.applyFieldPatch(
    detail,
    makeDetail('session-A', { modelId: 'm1', updatedAt: 't1' }),
    m1,
    'session-A',
  );
  assert.equal(detail?.modelId, 'm2');
  assert.equal(detail?.updatedAt, 't2');

  // Detail D1 starts before D2, but D2 resolves first
  const d1 = guard.beginMutation('session-A', 'detail');
  const d2 = guard.beginMutation('session-A', 'detail');
  detail = guard.applyDetail(
    detail,
    makeDetail('session-A', { modelId: 'm2', entries: ['rewound-2'] }),
    d2,
    'session-A',
  );
  assert.deepEqual(detail?.entries, ['rewound-2']);

  detail = guard.applyDetail(
    detail,
    makeDetail('session-A', { modelId: 'm2', entries: ['stale-1'] }),
    d1,
    'session-A',
  );
  assert.deepEqual(detail?.entries, ['rewound-2']);
});

test('concurrent different-field updates on the same session do not clobber each other', () => {
  const guard = createSessionStateGuard();
  guard.beginView();

  let detail: MockDetail | null = makeDetail('session-A', {
    modelId: 'm0',
    reasoningEffort: 'NONE',
    permissionMode: 'approval-required',
  });

  const modelToken = guard.beginMutation('session-A', 'model');
  const permToken = guard.beginMutation('session-A', 'permission');
  const effortToken = guard.beginMutation('session-A', 'effort');

  // Permission resolves first with stale modelId='m0' & effort='NONE'
  detail = guard.applyFieldPatch(
    detail,
    makeDetail('session-A', {
      modelId: 'm0',
      reasoningEffort: 'NONE',
      permissionMode: 'auto-approve',
      updatedAt: 't-perm',
    }),
    permToken,
    'session-A',
  );
  assert.equal(detail?.permissionMode, 'auto-approve');

  // Model resolves second with stale permissionMode='approval-required'
  detail = guard.applyFieldPatch(
    detail,
    makeDetail('session-A', {
      modelId: 'm1',
      reasoningEffort: 'NONE',
      permissionMode: 'approval-required',
      updatedAt: 't-model',
    }),
    modelToken,
    'session-A',
  );
  assert.equal(detail?.modelId, 'm1');
  assert.equal(detail?.permissionMode, 'auto-approve');

  // Effort resolves third with stale modelId='m0' & permissionMode='approval-required'
  detail = guard.applyFieldPatch(
    detail,
    makeDetail('session-A', {
      modelId: 'm0',
      reasoningEffort: 'HIGH',
      permissionMode: 'approval-required',
      updatedAt: 't-effort',
    }),
    effortToken,
    'session-A',
  );
  assert.equal(detail?.modelId, 'm1');
  assert.equal(detail?.permissionMode, 'auto-approve');
  assert.equal(detail?.reasoningEffort, 'HIGH');
});

test('detail refresh preserves newer field updates and supersedes older field updates', () => {
  const guard = createSessionStateGuard();
  guard.beginView();

  let detail: MockDetail | null = makeDetail('session-A', {
    modelId: 'm0',
    entries: ['e1'],
  });

  // 1. Settings detail fetch starts before a model switch; model resolves first.
  const settingsFetch = guard.beginMutation('session-A', 'detail');
  const newerModel = guard.beginMutation('session-A', 'model');

  detail = guard.applyFieldPatch(
    detail,
    makeDetail('session-A', { modelId: 'm-new' }),
    newerModel,
    'session-A',
  );
  assert.equal(detail?.modelId, 'm-new');

  detail = guard.applyDetail(
    detail,
    makeDetail('session-A', { modelId: 'm0', entries: ['e1', 'e2'] }),
    settingsFetch,
    'session-A',
  );
  assert.deepEqual(detail?.entries, ['e1', 'e2']);
  assert.equal(detail?.modelId, 'm-new', 'Stale detail refresh must preserve newer field mutation');

  // 2. An older field mutation resolving after a newer rewind/compact detail is rejected.
  const olderPerm = guard.beginMutation('session-A', 'permission');
  const newerRewind = guard.beginMutation('session-A', 'detail');
  detail = guard.applyDetail(
    detail,
    makeDetail('session-A', { modelId: 'm-new', permissionMode: 'read-only', entries: ['e1'] }),
    newerRewind,
    'session-A',
  );
  assert.equal(detail?.permissionMode, 'read-only');

  detail = guard.applyFieldPatch(
    detail,
    makeDetail('session-A', { permissionMode: 'auto-approve' }),
    olderPerm,
    'session-A',
  );
  assert.equal(detail?.permissionMode, 'read-only');
});

test('clearSession invalidates in-flight mutations for a deleted session', () => {
  const guard = createSessionStateGuard();
  guard.beginView();

  const token = guard.beginMutation('session-A', 'model');
  assert.equal(guard.canApply(token, 'session-A'), true);

  guard.clearSession('session-A');
  assert.equal(guard.canApply(token, 'session-A'), false);
});
