// node --test scripts/invoke_test.mjs — network-free tests for business integrations.
import test from 'node:test';
import assert from 'node:assert/strict';
import {invokeAgent} from '../integrations/agent/invoke.mjs';

const runId = '12345678-1234-4567-8901-123456789012';
const another = '12345678-1234-4567-8901-123456789013';
const input = {message: '查单'};
const args = {agent: 'line-desk', idempotencyKey: 'ticket-01', input};
const result = {run: {runId, status: 'completed', answer: '已受理'}};
const frame = (seq, type, extra = {}) =>
  'data: ' + JSON.stringify({runId, seq, type, ...extra}) + '\r\n\r\n';
function stream(text) {
  const bytes = new TextEncoder().encode(text);
  return new Response(new ReadableStream({
    start(controller) {
      for (const byte of bytes) controller.enqueue(Uint8Array.of(byte));
      controller.close();
    }
  }), {headers: {'Content-Type': 'text/event-stream', 'X-CW-Run-Id': runId}});
}

test('missing or coerced identifiers must never reach the network', async t => {
  const fetch = t.mock.method(globalThis, 'fetch', async () => Response.json(result));
  for (const invalid of [
    {idempotencyKey: undefined}, {idempotencyKey: ['ticket-01']}, {idempotencyKey: 12345678},
    {agent: undefined}, {agent: null}, {agent: ['line-desk']}, {stream: 'false'}
  ]) await assert.rejects(invokeAgent({...args, ...invalid}), TypeError);
  assert.equal(fetch.mock.callCount(), 0);
});

test('JSON preserves caller headers and sends one explicit idempotency key', async t => {
  t.mock.method(globalThis, 'fetch', async (url, options) => {
    assert.equal(url, '/cloudweave/v1/agents/line-desk/invoke?stream=false');
    const headers = new Headers(options.headers);
    assert.equal(headers.get('idempotency-key'), args.idempotencyKey);
    assert.equal(headers.get('x-client'), 'portal');
    assert.equal(headers.get('content-type'), 'application/json');
    return Response.json(result);
  });
  const headers = new Headers({'x-client': 'portal', 'idempotency-key': 'previous'});
  assert.deepEqual(await invokeAgent({...args, stream: false, headers}), result);
  assert.equal(headers.get('idempotency-key'), 'previous');
});

test('UTF-8 fragments, filtered cursor and same-run resume deliver one answer', async t => {
  const ids = [], emitted = [];
  const fetch = t.mock.method(globalThis, 'fetch', async (url, options) => {
    if (options.method === 'POST') return stream(frame(1,'cursor') + frame(2,'answer.delta',{text:'专线'}) + 'data: {');
    assert.equal(url, '/cloudweave/v1/runs/' + runId + '/events');
    assert.equal(new Headers(options.headers).get('Last-Event-ID'), '2');
    return stream(frame(2,'answer.delta',{text:'专线'}) + frame(3,'run.completed',{result}));
  });
  assert.deepEqual(await invokeAgent({...args, onRun:id=>ids.push(id), onEvent:e=>emitted.push(e)}), result);
  assert.deepEqual(ids, [runId]);
  assert.deepEqual(emitted.map(e=>e.type), ['answer.delta','run.completed']);
  assert.equal(emitted[0].text,'专线');
  assert.equal(fetch.mock.callCount(),2);
});

test('terminal payload and result queries must belong to the expected run', async t => {
  const wrong = {run: {...result.run, runId: another}};
  for (const embedded of [true, false]) {
    const fetch = t.mock.method(globalThis, 'fetch', async url => url.endsWith('/result')
      ? Response.json(wrong) : stream(frame(1,'run.completed',embedded?{result:wrong}:{})));
    let emitted = 0;
    await assert.rejects(invokeAgent({...args,onEvent:()=>emitted++}), /Unexpected run ID/);
    if (embedded) assert.equal(emitted,0);
    fetch.mock.restore();
  }
});

test('event gaps and application errors do not trigger a replay', async t => {
  for (const [seq, error] of [[2,/Non-contiguous/],[1,/render failed/]]) {
    const fetch = t.mock.method(globalThis,'fetch',async()=>stream(frame(seq,'run.started')));
    await assert.rejects(invokeAgent({...args,onEvent(){throw Error('render failed');}}),error);
    assert.equal(fetch.mock.callCount(),1);
    fetch.mock.restore();
  }
});

test('a transport error resumes with the same run ID, never a second POST', async t => {
  const calls = [];
  t.mock.method(globalThis, 'fetch', async (url, options) => {
    calls.push([url,options.method||'GET']);
    if (options.method === 'POST') {
      return new Response(new ReadableStream({start(c){ c.error(Error('connection lost')); }}),
        {headers: {'Content-Type':'text/event-stream','X-CW-Run-Id':runId}});
    }
    if (url.endsWith('/events')) return new Response(null,{status:204});
    return Response.json(result);
  });
  assert.deepEqual(await invokeAgent(args),result);
  assert.deepEqual(calls,[
    ['/cloudweave/v1/agents/line-desk/invoke','POST'],
    ['/cloudweave/v1/runs/'+runId+'/events','GET'],
    ['/cloudweave/v1/runs/'+runId+'/result','GET']
  ]);
});

test('abort stops recovery even when the run ID is available', async t => {
  const control = new AbortController();
  const fetch = t.mock.method(globalThis,'fetch',async () => {
    const body = new ReadableStream({start(c){
      control.abort();
      c.error(control.signal.reason);
    }});
    return new Response(body,{headers:{'Content-Type':'text/event-stream','X-CW-Run-Id':runId}});
  });
  await assert.rejects(invokeAgent({...args,signal:control.signal}), {name:'AbortError'});
  assert.equal(fetch.mock.callCount(),1);
});
