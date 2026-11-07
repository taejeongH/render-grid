// 로컬 HTTP만 사용하며 실제 RenderGrid나 Docker에 연결하지 않는다.
import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import { once } from 'node:events';
import { createGateway } from './measurement_gateway.mjs';

async function setup(t, handler, capacity, resolveAttemptWorkers = false) {
  const server = http.createServer(handler);
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  const gateway = createGateway({ host: '127.0.0.1', port: server.address().port, capacity, resolveAttemptWorkers });
  for (const listener of [gateway.proxy, gateway.control]) {
    listener.listen(0, '127.0.0.1');
    await once(listener, 'listening');
  }
  t.after(() => {
    for (const listener of [server, gateway.proxy, gateway.control]) {
      listener.closeAllConnections(); listener.close();
    }
  });
  return { api: `http://127.0.0.1:${gateway.proxy.address().port}`,
    control: `http://127.0.0.1:${gateway.control.address().port}` };
}

test('파일 스트리밍은 원본을 보존하고 인증/본문을 기록하지 않는다', async t => {
  const payload = Buffer.alloc(2 * 1024 * 1024, 65);
  const endpoints = await setup(t, (request, response) => request.pipe(response));
  const response = await fetch(endpoints.api + '/api/v1/internal/attempts/1/output', {
    method: 'PUT', headers: { Authorization: 'Bearer PRIVATE_TOKEN', 'X-Worker-Id': '3' }, body: payload });
  assert.deepEqual(Buffer.from(await response.arrayBuffer()), payload);
  const events = await (await fetch(endpoints.control)).json();
  assert.equal(events.events[0].status, 200);
  assert.equal(events.events[0].worker_id, 3);
  assert(!JSON.stringify(events).includes('PRIVATE_TOKEN'));
  assert(!JSON.stringify(events).includes('AAAAAA'));
});

test('복구 API도 claim에서 확인한 Worker 차단을 따르고 복구 비밀값을 기록하지 않는다', async t => {
  let recovered = 0;
  const endpoints = await setup(t, (request, response) => {
    request.resume();
    request.on('end', () => {
      if (request.url.endsWith('/tasks/claim')) {
        response.end(JSON.stringify({ attemptId: 11, taskId: 1, frameNumber: 1, recoverySecret: 'private-recovery-test' }));
      } else {
        recovered++;
        response.writeHead(204).end();
      }
    });
  }, 100, true);
  await fetch(endpoints.api + '/api/v1/internal/tasks/claim', { method: 'POST', body: JSON.stringify({ workerId: 9 }) });
  await fetch(endpoints.control, { method: 'POST', body: JSON.stringify({ blocked_workers: [9] }) });
  await assert.rejects(fetch(endpoints.api + '/api/v1/internal/attempts/11/candidate/stopped', { method: 'POST',
    headers: { 'X-Recovery-Secret': 'private-recovery-test' } }));
  assert.equal(recovered, 0);
  await fetch(endpoints.control, { method: 'POST', body: JSON.stringify({ blocked_workers: [] }) });
  assert.equal((await fetch(endpoints.api + '/api/v1/internal/attempts/11/candidate/stopped', { method: 'POST' })).status, 204);
  const data = await (await fetch(endpoints.control)).json();
  assert.equal(data.events.find(row => row.event === 'disconnected').worker_id, 9);
  assert.equal(JSON.stringify(data).includes('private-recovery-test'), false);
  assert.equal(recovered, 1);
});

test('claim의 Worker 차단과 해제는 실제 upstream 호출에 적용된다', async t => {
  let requests = 0;
  const endpoints = await setup(t, (request, response) => {
    requests++; request.resume();
    request.on('end', () => response.end(JSON.stringify({ attemptId: 10, taskId: 20, frameNumber: 1 })));
  });
  await fetch(endpoints.control, { method: 'POST', body: JSON.stringify({ blocked_workers: [3] }) });
  await assert.rejects(fetch(endpoints.api + '/api/v1/internal/tasks/claim', { method: 'POST', body: '{"workerId":3}' }));
  assert.equal(requests, 0);
  await fetch(endpoints.control, { method: 'POST', body: JSON.stringify({ blocked_workers: [] }) });
  assert.equal((await fetch(endpoints.api + '/api/v1/internal/tasks/claim', { method: 'POST', body: '{"workerId":3}' })).status, 200);
  assert.equal(requests, 1);
});

test('진행 중인 대상 요청도 단절하고 해제 이후 정상 요청은 통과한다', async t => {
  let entered;
  const seen = new Promise(resolve => { entered = resolve; });
  const endpoints = await setup(t, (request, response) => { entered(); });
  const pending = fetch(endpoints.api + '/api/v1/internal/attempts/1/output', {
    method: 'PUT', headers: { 'X-Worker-Id': '3' }, body: 'some bytes' });
  const rejected = assert.rejects(pending);
  await seen;
  await fetch(endpoints.control, { method: 'POST', body: JSON.stringify({ blocked_workers: [3] }) });
  await rejected;
});

test('heartbeat는 식별/가용 슬롯/거부 정보만 수집한다', async t => {
  const endpoints = await setup(t, (request, response) => {
    request.resume();
    request.on('end', () => response.end('{"rejectedAttemptIds":[4],"renewedLeases":[]}'));
  });
  await fetch(endpoints.api + '/api/v1/internal/workers/3/heartbeat', { method: 'POST', body: JSON.stringify({
    availableSlots: 0, activeAttemptIds: [4], cpuUsagePercent: 50 }) });
  const data = await (await fetch(endpoints.control)).json();
  assert.deepEqual(data.events[0].active_attempt_ids, [4]);
  assert.deepEqual(data.events[0].rejected_attempt_ids, [4]);
  assert.equal(data.events[0].worker_id, 3);
  assert.equal(data.events[0].cpuUsagePercent, undefined);
});

test('잘못된 제어 입력과 수집 cursor 공백을 명시한다', async t => {
  const endpoints = await setup(t, (request, response) => response.end(), 2);
  assert.equal((await fetch(endpoints.control, { method: 'POST', body: 'broken' })).status, 400);
  for (let i = 0; i < 4; i++) await fetch(endpoints.api + '/ping');
  const data = await (await fetch(endpoints.control + '/?after=0')).json();
  assert.equal(data.lost, 2);
  assert.equal(data.events.length, 2);
});

test('upstream 실패도 종료 상태와 원인을 보존한다', async t => {
  const endpoints = await setup(t, (request, response) => request.socket.destroy());
  assert.equal((await fetch(endpoints.api + '/api/v1/internal/attempts/1/start')).status, 503);
  const data = await (await fetch(endpoints.control)).json();
  assert.equal(data.events[0].event, 'upstream_error');
  assert.equal(data.events[0].code, 'ECONNRESET');
});

test('응답이 끝나기 전에 첫 바이트를 전달해 전체 파일 버퍼링을 피한다', { timeout: 5000 }, async t => {
  let release;
  const endpoints = await setup(t, (request, response) => {
    response.write('first');
    release = () => response.end('last');
  });
  const response = await fetch(endpoints.api + '/api/v1/internal/projects/1/archive');
  const pending = await (await fetch(endpoints.control)).json();
  assert.deepEqual(pending.active_requests, [{ path: '/api/v1/internal/projects/1/archive', method: 'GET', worker_id: null }]);
  const reader = response.body.getReader();
  const first = await reader.read();
  assert.equal(Buffer.from(first.value).toString(), 'first');
  release();
  let rest = '';
  for (;;) {
    const value = await reader.read();
    if (value.done) break;
    rest += Buffer.from(value.value).toString();
  }
  assert.equal(rest, 'last');
});
