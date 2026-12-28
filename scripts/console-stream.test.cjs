// No browser, credentials or upstream required. Drive the actual console SSE reader.
const test = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const fs = require('node:fs');
const path = require('node:path');

const js = fs.readFileSync(path.join(__dirname, '../src/main/resources/static/console/streams.js'), 'utf8');
const rid = '0123456789ABCDEFGHIJKLMNOP';
const event = (id, data) => 'id: '+id+'\r\ndata: '+data+'\r\n\r\n';
const first = event(1, '{"text":"你"}');
const rest = event(2, '{"text":"好"}') + event(3, '[DONE]');

function client(responses, simulate = false) {
  const calls = [], chunks = [], cursors = [];
  const ctx = {
    AbortController, TextDecoder, setTimeout, clearTimeout, window: new EventTarget(),
    consoleSession: {token: () => 'session'},
    async api(method, route) {
      calls.push([method, route]);
      const body = responses.shift();
      if (body === undefined) throw {status: 403};
      if (body instanceof Error) throw body;
      return new Response(body, {headers: {'X-Request-Id': rid}});
    }
  };
  vm.runInNewContext(js, ctx, {filename: 'streams.js'});
  const reader = ctx.streamDelivery({
    ticket: {ref:'original'}, key:'session',
    onConnect() {},
    onData(piece) {
      chunks.push(piece.text);
      if (simulate && chunks.length === 1) assert.equal(reader.simulateGap(), true);
    },
    onCursor: n => cursors.push(n),
    onRetry: () => queueMicrotask(() => reader.resumeIfWaiting())
  });
  return {calls, chunks, cursors, run: () => reader.receive({headers:{},body:{}})};
}

test('simulated outage resumes by GET, suppresses overlap and never resubmits', async () => {
  const c = client([first+rest, first+rest], true);
  assert.equal((await c.run()).done, true);
  assert.deepEqual(c.calls, [['POST','/api/me/chat/completions'],['GET','/api/me/streams/'+rid+'?after=1']]);
  assert.deepEqual(c.chunks, ['你','好']);
  assert.deepEqual(c.cursors, [1,2,3]);
});

test('lost response headers recover by the original stream reference', async () => {
  const c = client([new Error('lost headers'), first+rest]);
  assert.equal((await c.run()).done, true);
  assert.deepEqual(c.calls[1], ['GET','/api/me/streams/by-ref/original?after=0']);
  assert.deepEqual(c.chunks, ['你','好']);
});

test('incomplete UTF-8 and skipped event ids never advance the cursor', async () => {
  const cut = Buffer.from(first+rest);
  const c = client([cut.subarray(0,cut.indexOf('好')+1),event(3,'[DONE]'),rest]);
  assert.equal((await c.run()).done, true);
  assert.equal(c.calls.length, 3);
  for (const call of c.calls.slice(1)) assert.deepEqual(call, ['GET','/api/me/streams/'+rid+'?after=1']);
  assert.deepEqual(c.chunks, ['你','好']);
  assert.deepEqual(c.cursors, [1,2,3]);
});

test('a definitive duplicate submission ends without automatic replay', async () => {
  const error = Object.assign(new Error('duplicate'), {status:409});
  const c = client([error]);
  assert.equal((await c.run()).rejected.status,409);
  assert.equal(c.calls.length,1);
});
