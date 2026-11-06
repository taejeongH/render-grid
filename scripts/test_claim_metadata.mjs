import test from 'node:test';
import assert from 'node:assert/strict';
import { claimMetadata } from './claim_metadata.mjs';

test('복구 비밀값과 앞으로 추가될 자격 필드를 검증 기록에서 제외한다', () => {
  const metadata = claimMetadata({ taskId: 1, attemptId: 2, frameNumber: 3, executionRound: 1,
    recoverySecret: 'PRIVATE_RECOVERY_SECRET', otherCredential: 'PRIVATE_FUTURE_SECRET' });
  assert.deepEqual(metadata, { taskId: 1, attemptId: 2, frameNumber: 3, executionRound: 1 });
  assert(!JSON.stringify(metadata).includes('PRIVATE'));
});
