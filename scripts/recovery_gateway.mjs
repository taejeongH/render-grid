// 실제 Worker 요청의 지연과 통신 단절만 주입한다. 인증 헤더와 본문은 기록하지 않는다.
import http from 'node:http';
import { claimMetadata } from './claim_metadata.mjs';

let control = {};
const pending = [];
const events = [];
const claims = new Map();
const record = (event, fields = {}) => events.push({ at: new Date().toISOString(), event, ...fields });

function forward(request, response, body) {
  const upstream = http.request({ hostname: 'server', port: 8080, path: request.url,
    method: request.method, headers: { ...request.headers, host: 'server:8080' } }, result => {
    const chunks = [];
    result.on('data', chunk => chunks.push(chunk));
    result.on('end', () => {
      const payload = Buffer.concat(chunks);
      if (request.url.endsWith('/tasks/claim') && result.statusCode === 200) {
        const claim = JSON.parse(payload);
        const metadata = claimMetadata(claim);
        claims.set(claim.attemptId, metadata);
        record('claim', { ...metadata, workerId: JSON.parse(body).workerId });
      }
      if (/\/attempts\//.test(request.url)) record('response', { path: request.url, status: result.statusCode });
      response.writeHead(result.statusCode, result.headers);
      response.end(payload);
    });
  });
  upstream.on('error', error => {
    record('upstream_error', { path: request.url, code: error.code });
    response.writeHead(503).end();
  });
  upstream.end(body);
}

http.createServer((request, response) => {
  const chunks = [];
  request.on('data', chunk => chunks.push(chunk));
  request.on('end', () => {
    const body = Buffer.concat(chunks);
    let workerId = Number(request.headers['x-worker-id']);
    const heartbeat = request.url.match(/\/workers\/(\d+)\/heartbeat/);
    if (heartbeat) workerId = Number(heartbeat[1]);
    if (request.url.endsWith('/tasks/claim')) workerId = JSON.parse(body).workerId;
    if ((control.blockedWorkers || []).includes(workerId)) {
      record('disconnected', { path: request.url, workerId });
      request.socket.destroy();
      return;
    }
    const attemptId = Number(request.url.match(/\/attempts\/(\d+)\//)?.[1]);
    const shouldHold = (control.holdStart && request.url.endsWith('/start')) ||
      (request.url.endsWith('/output') && (control.holdOutput ||
        claims.get(attemptId)?.frameNumber === control.holdOutputFrame));
    if (shouldHold) {
      record('held', { path: request.url, attemptId, workerId });
      pending.push({ request, response, body, attemptId, workerId });
    } else forward(request, response, body);
  });
}).listen(8080, '0.0.0.0');

// 제어 포트는 Compose가 호스트 루프백으로만 공개한다.
http.createServer((request, response) => {
  const chunks = [];
  request.on('data', chunk => chunks.push(chunk));
  request.on('end', () => {
    if (request.method === 'POST') {
      const update = JSON.parse(Buffer.concat(chunks));
      if (update.release) {
        for (const item of pending.splice(0)) forward(item.request, item.response, item.body);
      }
      if (update.discard) {
        for (const item of pending.splice(0)) item.response.destroy();
      }
      control = update;
      record('control', control);
    }
    response.setHeader('Content-Type', 'application/json');
    response.end(JSON.stringify({ control, pending: pending.map(({ attemptId, workerId }) => ({ attemptId, workerId })), events }));
  });
}).listen(8081, '0.0.0.0');
