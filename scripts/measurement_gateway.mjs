// #54 전용 통신 단절 게이트다. 인증값·원본 파일 본문은 기록하지 않는다.
import http from 'node:http';

let blockedWorkers = [];
let events = [];
const record = (event, fields = {}) => events.push({ at: new Date().toISOString(), event, ...fields });

http.createServer((request, response) => {
  const chunks = [];
  request.on('data', chunk => chunks.push(chunk));
  request.on('end', () => {
    const body = Buffer.concat(chunks);
    const heartbeat = request.url.match(/\/workers\/(\d+)\/heartbeat/);
    let workerId = Number(request.headers['x-worker-id']);
    if (heartbeat) workerId = Number(heartbeat[1]);
    if (request.url.endsWith('/tasks/claim')) workerId = JSON.parse(body).workerId;
    if (blockedWorkers.includes(workerId)) {
      record('disconnected', { workerId, path: request.url });
      request.socket.destroy();
      return;
    }
    const startedAt = new Date().toISOString();
    const upstream = http.request({ hostname: 'server', port: 8080, path: request.url,
      method: request.method, headers: { ...request.headers, host: 'server:8080' } }, result => {
      const parts = [];
      result.on('data', chunk => parts.push(chunk));
      result.on('end', () => {
        const payload = Buffer.concat(parts);
        const fields = { workerId, path: request.url, status: result.statusCode, startedAt };
        if (heartbeat && result.statusCode === 200) {
          const input = JSON.parse(body);
          record('heartbeat', { ...fields, activeAttemptIds: input.activeAttemptIds,
            availableSlots: input.availableSlots, response: JSON.parse(payload) });
        } else if (request.url.endsWith('/tasks/claim') && result.statusCode === 200) {
          const claim = JSON.parse(payload);
          record('claim', { ...fields, attemptId: claim.attemptId, taskId: claim.taskId,
            jobId: claim.jobId, frameNumber: claim.frameNumber });
        } else if (request.url.includes('/attempts/')) record('attempt_response', fields);
        response.writeHead(result.statusCode, result.headers);
        response.end(payload);
      });
    });
    upstream.on('error', error => {
      record('upstream_error', { workerId, path: request.url, code: error.code, startedAt });
      response.writeHead(503).end();
    });
    upstream.setTimeout(10000, () => upstream.destroy(new Error('측정 게이트 연결 시간 초과')));
    upstream.end(body);
  });
}).listen(8080, '0.0.0.0');

// 제어 포트는 호스트 루프백에만 공개하며 기존 요청을 지연시키지 않는다.
http.createServer((request, response) => {
  const chunks = [];
  request.on('data', chunk => chunks.push(chunk));
  request.on('end', () => {
    if (request.method === 'POST') {
      const update = JSON.parse(Buffer.concat(chunks));
      if (update.reset) events = [];
      blockedWorkers = update.blockedWorkers || [];
      record('control', { blockedWorkers });
    }
    response.setHeader('Content-Type', 'application/json');
    response.end(JSON.stringify({ blockedWorkers, events }));
  });
}).listen(8081, '0.0.0.0');
