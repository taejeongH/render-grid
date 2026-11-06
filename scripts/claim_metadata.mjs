// 검증 기록에는 식별에 필요한 할당 정보만 남기고 복구 자격은 전달하지 않는다.
export function claimMetadata(claim) {
  const fields = ['taskId', 'attemptId', 'leaseExpiresAt', 'projectId', 'blendFile', 'sceneName',
    'frameNumber', 'renderEngine', 'device', 'inputFingerprint', 'executionRound'];
  return Object.fromEntries(fields.filter(field => Object.hasOwn(claim, field)).map(field => [field, claim[field]]));
}
