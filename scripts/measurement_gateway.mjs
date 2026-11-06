// 요청 본문을 지연시키지 않는 측정 전용 게이트다. 인증값과 파일 본문은 기록하지 않는다.
import http from 'node:http';
import { pathToFileURL } from 'node:url';

export function createGateway({ host = 'server', port = 8080, capacity = 10000, resolveAttemptWorkers = false } = {}) {
  let blocked = new Set();
  let sequence = 0;
  const events = [];
  const active = new Set();
  const attemptWorkers = new Map();
  const record = (event, fields = {}) => {
    events.push({ seq: ++sequence, at: new Date().toISOString(), event, ...fields });
    if (events.length > capacity) events.shift();
  };
  const proxy = http.createServer((request, response) => {
    const startedAt = new Date().toISOString();
    const started = process.hrtime.bigint();
    const path = request.url.split('?')[0];
    const heartbeat = path.match(/\/workers\/(\d+)\/heartbeat$/);
    const attempt = path.match(/\/attempts\/(\d+)\//);
    let workerId = heartbeat ? Number(heartbeat[1]) : Number(request.headers['x-worker-id'])
      || (resolveAttemptWorkers && attempt ? attemptWorkers.get(Number(attempt[1])) : null) || null;
    const metadata = path.endsWith('/tasks/claim') || Boolean(heartbeat);
    let body = Buffer.alloc(0);
    let reply = Buffer.alloc(0);
    let finished = false;
    const fields = () => ({ path, method: request.method, worker_id: workerId, started_at: startedAt,
      elapsed_seconds: Number(process.hrtime.bigint() - started) / 1e9 });
    const end = (event, extra) => {
      if (!finished) { finished = true; record(event, { ...fields(), ...extra }); }
    };
    const upstream = http.request({ hostname: host, port, path: request.url,
      method: request.method, headers: request.headers }, result => {
      response.writeHead(result.statusCode, result.headers);
      result.on('data', chunk => {
        if (metadata && reply.length + chunk.length <= 65536) reply = Buffer.concat([reply, chunk]);
      });
      result.on('error', error => { end('response_error', { code: error.code || 'STREAM_ERROR' }); response.destroy(); });
      result.on('end', () => {
        let detail = {};
        if (metadata && result.statusCode === 200) {
          try {
            const input = JSON.parse(body.toString());
            const output = JSON.parse(reply.toString());
            if (heartbeat) detail = { available_slots: input.availableSlots, active_attempt_ids: input.activeAttemptIds,
              rejected_attempt_ids: output.rejectedAttemptIds, renewed_leases: output.renewedLeases };
            else {
              detail = { attempt_id: output.attemptId, task_id: output.taskId, frame: output.frameNumber };
              // 복구 API에 Worker 헤더가 없어도 같은 Worker의 통신 차단 범위를 유지한다.
              if (resolveAttemptWorkers && Number.isSafeInteger(output.attemptId) && Number.isSafeInteger(workerId)) {
                attemptWorkers.set(output.attemptId, workerId);
              }
            }
          } catch { record('metadata_error', fields()); }
        }
        end('response', { status: result.statusCode, ...detail });
      });
      result.pipe(response);
    });
    const connection = { worker: () => workerId, path, method: request.method, close: () => {
      end('disconnected', {}); upstream.destroy(); request.destroy(); response.destroy();
    } };
    active.add(connection);
    upstream.on('error', error => {
      end('upstream_error', { code: error.code || 'UPSTREAM_ERROR' });
      if (!response.headersSent) response.writeHead(503);
      response.end();
    });
    upstream.setTimeout(30000, () => upstream.destroy(new Error('게이트 연결 대기 초과')));
    // 작은 claim 본문에서 Worker ID를 알아낸 뒤 전달한다. 파일은 스트리밍한다.
    if (path.endsWith('/tasks/claim')) {
      request.on('data', chunk => {
        if (body.length + chunk.length > 65536) { end('metadata_too_large', {}); request.destroy(); upstream.destroy(); }
        else body = Buffer.concat([body, chunk]);
      });
      request.on('end', () => {
        try { workerId = JSON.parse(body.toString()).workerId; }
        catch { end('metadata_error', {}); response.writeHead(400).end(); upstream.destroy(); return; }
        if (blocked.has(workerId)) { end('disconnected', {}); upstream.destroy(); response.destroy(); }
        else upstream.end(body);
      });
    } else if (blocked.has(workerId)) {
      end('disconnected', {}); upstream.destroy(); request.resume(); response.destroy();
    } else {
      if (metadata) request.on('data', chunk => {
        if (body.length + chunk.length <= 65536) body = Buffer.concat([body, chunk]);
      });
      request.pipe(upstream);
    }
    request.on('error', error => { end('request_error', { code: error.code || 'STREAM_ERROR' }); upstream.destroy(); });
    response.on('close', () => {
      active.delete(connection);
      if (!response.writableFinished) { end('client_closed', {}); upstream.destroy(); }
    });
  });
  const control = http.createServer((request, response) => {
    let body = '';
    request.on('error', () => response.destroy());
    request.on('data', chunk => {
      body += chunk;
      if (body.length > 4096) request.destroy();
    });
    request.on('end', () => {
      try {
        if (request.method === 'POST') {
          const update = JSON.parse(body);
          if (!Array.isArray(update.blocked_workers) || update.blocked_workers.some(id => !Number.isSafeInteger(id) || id < 1)) throw new Error('차단 목록 오류');
          blocked = new Set(update.blocked_workers);
          for (const connection of active) if (blocked.has(connection.worker())) connection.close();
          record('control', { blocked_workers: [...blocked] });
        }
        const after = Number(new URL(request.url, 'http://localhost').searchParams.get('after') || 0);
        response.setHeader('Content-Type', 'application/json');
        response.end(JSON.stringify({ blocked_workers: [...blocked], cursor: sequence,
          active_requests: [...active].map(connection => ({ path: connection.path,
            method: connection.method, worker_id: connection.worker() })),
          lost: Math.max(0, (events[0]?.seq || 1) - after - 1), events: events.filter(row => row.seq > after) }));
      } catch { response.writeHead(400).end('제어 요청이 유효하지 않습니다.'); }
    });
  });
  return { proxy, control };
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const { proxy, control } = createGateway({ resolveAttemptWorkers: process.env.MEASUREMENT_RESOLVE_ATTEMPT_WORKERS === 'true' });
  proxy.listen(8080, '0.0.0.0');
  control.listen(8081, '0.0.0.0');
}
