// Use a same-origin business proxy in browsers. Keep platform credentials in your backend.
export async function invokeAgent({
  base = '/cloudweave', agent, input, idempotencyKey, stream, signal,
  headers = {}, onEvent = () => {}, onRun = () => {}
}) {
  if (!/^[a-z][a-z0-9._-]{0,63}$/.test(agent) || !/^[a-zA-Z0-9._-]{8,128}$/.test(idempotencyKey))
    throw new TypeError('Supply an Agent ID and a stable idempotency key.');
  if (stream !== undefined && typeof stream !== 'boolean') throw new TypeError('Invalid stream flag');
  const root = base.replace(/\/$/, '') + '/v1';
  async function request(path, options = {}) {
    const response = await fetch(root + path, {
      ...options, signal, redirect: 'error', cache: 'no-store',
      headers: {...headers, ...options.headers}
    });
    if (!response.ok) {
      const error = await response.json().catch(() => ({}));
      throw Object.assign(new Error(error.message || 'Agent request failed'), {
        status: response.status, code: error.code, traceId: error.traceId
      });
    }
    return response;
  }

  const query = stream === undefined ? '' : '?stream=' + stream;
  let response = await request('/agents/' + agent + '/invoke' + query, {
    method: 'POST', body: JSON.stringify(input),
    headers: {'Content-Type': 'application/json', 'Idempotency-Key': idempotencyKey}
  });
  let runId, seq = 0;
  function identify(id) {
    if (!id) return;
    if (!/^[0-9a-f-]{36}$/i.test(id) || (runId && id !== runId)) throw new Error('Unexpected run ID');
    if (!runId) onRun(id);
    runId = id;
  }
  identify(response.headers.get('X-CW-Run-Id'));
  if (response.headers.get('Content-Type')?.includes('application/json')) {
    const result = await response.json();
    identify(result.run.runId);
    return result;
  }

  for (let attempt = 0; attempt < 3; attempt++) {
    if (response.status === 204) break;
    if (!response.headers.get('Content-Type')?.includes('text/event-stream'))
      throw new Error('Expected an SSE response');
    const reader = response.body.pipeThrough(new TextDecoderStream()).getReader();
    let buffer = '';
    try {
      while (true) {
        // Only transport errors are resumable. Parsing and callback errors propagate.
        let part;
        try { part = await reader.read(); }
        catch (error) {
          if (signal?.aborted || !runId) throw error;
          break;
        }
        if (part.done) break;
        const frames = (buffer + part.value).split(/\r?\n\r?\n/);
        buffer = frames.pop();
        for (const frame of frames) {
          const data = frame.split(/\r?\n/).filter(line => line.startsWith('data:'))
            .map(line => line.slice(5).trimStart()).join('\n');
          if (!data) continue;
          const event = JSON.parse(data);
          identify(event.runId);
          if (event.seq <= seq) continue;
          if (event.seq !== seq + 1) throw new Error('Non-contiguous event stream');
          seq = event.seq;
          if (event.type !== 'cursor') onEvent(event);
          if (event.result) return event.result;
          if (['run.completed', 'run.failed', 'run.cancelled'].includes(event.type))
            return (await request('/runs/' + runId + '/result')).json();
        }
      }
    } finally {
      await reader.cancel().catch(() => {});
    }
    if (!runId) throw new Error('No run ID received. Retry with the same idempotency key.');
    if (attempt < 2) response = await request('/runs/' + runId + '/events', {
      headers: {'Last-Event-ID': String(seq)}
    });
  }
  // A pending snapshot can be polled without reissuing the operation.
  return (await request('/runs/' + runId + '/result')).json();
}
