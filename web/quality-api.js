'use strict';

// This surface deliberately has no URL, credential or principal input. Authentication
// stays in the console, and all traffic targets the same origin and the published route.
function qualityApi(root, key, draft, active) {
  const path = '/v1/agents/' + encodeURIComponent(key);
  const host = make('div', '', 'qaApi');
  const loading = make('p', '正在读取当前账号的发布契约…');
  root.replaceChildren(host);
  host.append(loading);
  let disposed = false, subscription = null;
  const live = () => !disposed && root.contains(host) && active();

  function errorLabel(err) {
    const help = {
      TOOL_APPROVAL_REQUIRED: '请先在工作台按原请求完成独立审批，联调台不会代为批准。',
      OUTPUT_MODE_NOT_ALLOWED: '返回模式与已发布策略不匹配，请刷新契约。',
      INPUT_INVALID: '请核对参数名、类型和必填项。',
      ACCESS_DENIED: '当前调用身份无权访问此资源。',
      CONFLICT: '请求内容或发布版本冲突，请先核对原运行。',
      RATE_LIMITED: '请求受到限流，请稍后再试。'
    };
    const code = /^[A-Z0-9_]{1,64}$/.test(err.code) ? err.code : '';
    const trace = /^[a-z0-9-]{8,64}$/i.test(err.traceId) ? '追踪号 ' + err.traceId : '';
    const status = err.status ? 'HTTP ' + err.status : '';
    return [status, code, help[code] || (status ? '请求未完成，请检查权限和配置。' :
      '连接或响应异常，请核对原运行。'), trace].filter(Boolean).join(' · ');
  }

  async function load() {
    if (typeof key !== 'string' || !keyPattern.test(key)) {
      loading.textContent = '请先选择有效的 Agent。';
      return;
    }
    try {
      const contract = await api(path + '/contract');
      if (live()) render(contract);
    } catch (err) {
      if (!live()) return;
      loading.textContent = err.status === 404 ? '当前账号没有可用的发布契约，请先发布或检查访问权限。' : errorLabel(err);
      host.replaceChildren(loading, action('重新读取', load));
    }
  }

  function render(contract) {
    const node = (tag, id, label, css) => {
      const item = make(tag, label, css);
      if (id) item.id = 'qaApi' + id;
      return item;
    };
    const button = (id, label, css) => {
      const control = node('button', id, label, css);
      control.type = 'button';
      return control;
    };
    const box = (css, ...children) => {
      const item = make('div', '', css);
      item.append(...children);
      return item;
    };
    function fold(title, ...children) {
      const group = make('details');
      group.append(make('summary', title), ...children);
      return group;
    }
    function field(label, control) {
      const wrapper = make('label', label);
      wrapper.append(control);
      return wrapper;
    }
    const policy = contract.apiOutput;
    const mode = node('select', 'Mode');
    mode.add(new Option('按契约自动选择', 'AUTO'));
    mode.add(new Option('SSE · 增量事件', 'SSE'));
    mode.add(new Option('JSON · 聚合结果', 'JSON'));
    for (const option of mode.options)
      option.disabled = option.value !== 'AUTO' && policy.mode !== 'AUTO' && option.value !== policy.mode;
    const contractMode = policy.mode === 'AUTO' ? 'SSE / JSON' : '仅 ' + policy.mode;
    const reload = button('Reload', '刷新契约');
    const summary = box('qaApiIntro',
      box('', make('h3', '生产线接口联调'), make('p', '使用当前账号 ' + me.user + ' 的权限 · 线上版本 ' + contract.releaseId)),
      make('b', contractMode, 'qaApiBadge'), reload);
    const channels = node('div', 'Channels', '', 'qaApiChannels');
    const sample = node('pre', 'Sample');
    const copy = button('Copy', '复制无密钥示例');
    const schema = Object.fromEntries(['fields','input','output','apiOutput'].map(k => [k, contract[k]]));
    const schemaPanel = fold('查看契约与接入示例', make('p', '在业务后端注入访问凭证。每个新操作生成独立幂等键，重试沿用原键。'),
      sample, copy, make('pre', JSON.stringify(schema, null, 2)));
    const message = node('textarea', 'Message');
    message.rows = 3;
    message.maxLength = 16000;
    message.placeholder = '输入获准使用的合成测试问题';
    const inputs = node('textarea', 'Inputs');
    inputs.rows = contract.fields.length ? 5 : 2;
    inputs.value = JSON.stringify(Object.fromEntries(contract.fields.map(k => [k,''])), null, 2);
    inputs.spellcheck = false;
    const consent = node('input', 'Consent');
    consent.type = 'checkbox';
    const ack = make('label', '', 'qaApiAck');
    ack.append(consent, '确认只使用获准的合成数据和只读工具。联调会真实调用已发布版本，产生运行记录并消耗额度。');
    const send = button('Send', '发送新请求', 'primary');
    const replay = button('Replay', '原键重放');
    const stop = button('Stop', '停止接收');
    const request = box('qaApiCard', field('返回模式', mode), field('测试消息', message),
      field('业务参数 · JSON 对象', inputs), schemaPanel, ack, box('qaApiActions', send, replay, stop),
      make('small', '原键重放沿用上次消息、参数和返回模式。停止接收不会取消后台运行。'));
    const state = node('output', 'Status', '等待发送');
    state.setAttribute('aria-live', 'polite');
    const first = node('b', 'First', '—'), elapsed = node('b', 'Elapsed', '—'), seq = node('b', 'Seq', '—');
    const metric = (title, counter) => box('', make('small', title), counter);
    const values = box('qaApiValues', metric('首个可见事件', first), metric('用时', elapsed), metric('末次事件序号', seq));
    const answer = node('pre', 'Answer', '发送后在这里核对最终回答。');
    const notes = node('pre', 'Notes');
    const thinking = fold('模型思考', notes);
    const notice = node('output', 'ReasoningNotice');
    notice.setAttribute('aria-live', 'polite');
    notice.dataset.tone = 'error';
    notice.hidden = true;
    const list = node('ol', 'Steps');
    const timeline = fold('Agent 执行过程', list);
    thinking.hidden = policy.reasoning === 'OFF';
    timeline.hidden = policy.steps === 'OFF';
    const details = node('p', 'Ids');
    const actual = node('small', 'Actual');
    actual.hidden = true;
    const probe = button('Probe', '验证断点续读');
    const refresh = button('Result', '查询运行结果');
    const checks = node('output', 'Checks');
    checks.setAttribute('aria-live', 'polite');
    const response = box('qaApiCard', box('qaApiRow', make('h3','响应'), state), values, actual, details,
      notice, thinking, timeline, make('b','最终回答'), answer, box('qaApiActions', refresh, probe), checks);
    host.replaceChildren(summary, channels, box('qaApiGrid', request, response));

    const channelNames = {reasoning:'模型思考', steps:'Agent 步骤', answer:'最终回答'};
    const delivery = {STREAM:'流式', FINAL:'结束返回', OFF:'关闭'};
    const isJson = () => mode.value === 'JSON' || (mode.value === 'AUTO' && policy.mode === 'JSON');
    function explain() {
      copy.textContent = '复制无密钥示例';
      channels.replaceChildren(...Object.entries(channelNames).map(([name, label]) => {
        const value = policy[name];
        return box('', make('span',label), make('b', delivery[isJson() && value === 'STREAM' ? 'FINAL' : value]));
      }));
      const params = Object.fromEntries(contract.fields.map(k => [k,'<授权测试值>']));
      const query = mode.value === 'AUTO' ? '' : '?stream=' + (mode.value === 'SSE');
      sample.textContent = [
        'POST ' + path + '/invoke' + query, 'Content-Type: application/json',
        'Authorization: Bearer <server-token>', 'Idempotency-Key: <operation-id>', '',
        JSON.stringify({message:'合成联调', inputs:params}, null, 2)
      ].join('\n');
    }
    mode.onchange = explain;
    copy.onclick = async () => {
      try { await navigator.clipboard.writeText(sample.textContent); copy.textContent = '已复制示例'; }
      catch { copy.textContent = '请手动选择示例复制'; }
    };
    explain();
    let session = null, stale = false;
    function sync() {
      const busy = !!subscription;
      mode.disabled = message.disabled = inputs.disabled = consent.disabled = reload.disabled = busy;
      send.disabled = busy || stale || !consent.checked || !message.value.trim();
      replay.disabled = busy || !session || !consent.checked;
      refresh.disabled = busy || !session?.run;
      probe.disabled = busy || !session?.terminal;
      stop.hidden = !busy;
    }
    message.oninput = consent.onchange = sync;
    reload.onclick = () => { host.replaceChildren(loading); load(); };
    sync();

    const duration = ms => Math.round(ms) + ' ms';
    const terminal = new Set(['run.completed','run.failed','run.cancelled']);
    function status(label, tone = '') {
      state.textContent = label;
      state.dataset.tone = tone;
    }
    function identity() {
      details.textContent = '运行号 ' + (session.run || '待确认') + '　·　幂等键 ' + session.id;
    }
    // STREAM ends without a reasoning array. Keep its gap markers until an authoritative
    // snapshot arrives, even when the answer is complete and the fold stays closed.
    let missing = false, truncated = false;
    function clearReasoning() {
      missing = truncated = false;
      notes.textContent = notice.textContent = '';
      notice.hidden = true;
    }
    function observePiece(piece) {
      missing ||= typeof piece.text !== 'string';
      truncated ||= piece.truncated === true;
      if (typeof piece.text === 'string') notes.append(document.createTextNode(piece.text));
    }
    function showGaps(incomplete = false) {
      if (!missing && !truncated && !incomplete) return;
      const reason = missing && truncated ? '缺失或被截断' : missing ? '缺失' : truncated ? '被截断' : '暂不可用';
      const label = '模型思考不完整，部分片段' + reason + '。';
      if (notice.textContent !== label) notice.textContent = label;
      notice.hidden = false;
    }
    function reset() {
      answer.textContent = checks.textContent = '';
      clearReasoning();
      list.replaceChildren();
      actual.hidden = true;
      thinking.open = false;
      thinking.hidden = policy.reasoning === 'OFF';
      timeline.hidden = policy.steps === 'OFF';
      first.textContent = elapsed.textContent = seq.textContent = '—';
      identity();
    }
    function step(event) {
      if (list.childElementCount >= 80) list.firstChild.remove();
      const type = event.type === 'step.started' ? event.kind : event.type;
      list.append(make('li', '#' + event.seq + '　' + type));
    }
    function observe(event, start) {
      if (!live()) return;
      if (first.textContent === '—') first.textContent = duration(performance.now() - start);
      seq.textContent = event.seq;
      if (terminal.has(event.type)) {
        session.terminal = {seq:event.seq,type:event.type};
      } else if (event.type === 'answer.delta') {
        answer.append(document.createTextNode(event.text || ''));
      } else if (event.type === 'reasoning.delta') {
        if (!thinking.hidden) {
          observePiece(event);
          showGaps();
        }
      } else if (!timeline.hidden && event.type !== 'run.started') step(event);
    }
    function present(result) {
      const run = result.run;
      if (run.runId !== session.run || run.agentKey !== key) throw Error('Run mismatch');
      if (run.releaseId !== contract.releaseId) {
        stale = true;
        checks.textContent = '实际运行版本与当前契约不同，请核对灰度或发布变更后刷新契约。';
      }
      details.textContent = '运行号 ' + run.runId + '　·　幂等键 ' + session.id + '　·　执行版本 ' + run.releaseId;
      const view = result.apiOutput;
      const wire = session.stream ?? (view.mode !== 'JSON');
      const output = Object.entries(channelNames).map(([key,label]) => {
        const configured = view[key];
        return label + ' ' + delivery[!wire && configured === 'STREAM' ? 'FINAL' : configured];
      });
      actual.textContent = '本次 ' + (wire ? 'SSE' : 'JSON') + ' · ' + output.join(' · ');
      actual.hidden = false;
      thinking.hidden = view.reasoning === 'OFF';
      timeline.hidden = view.steps === 'OFF';
      if (thinking.hidden || Array.isArray(result.reasoning)) clearReasoning();
      if (!thinking.hidden) {
        if (Array.isArray(result.reasoning)) result.reasoning.forEach(observePiece);
        showGaps(result.reasoningIncomplete);
        if (!notes.textContent && notice.hidden) notes.textContent = '本次没有可展示的模型片段。';
      }
      if (timeline.hidden) list.replaceChildren();
      if (result.steps && !timeline.hidden) {
        list.replaceChildren();
        for (const event of result.steps) step(event);
      }
      answer.textContent = run.answer || '';
      if (run.status === 'completed') status('已完成', 'ok');
      else if (run.status === 'queued' || run.status === 'running') status('仍在执行，请查询结果');
      else status(run.error ? errorLabel(run.error) : '已停止 · ' + run.status, 'error');
    }

    async function execute(task) {
      if (subscription || !live()) return;
      const controller = new AbortController();
      subscription = controller;
      sync();
      checks.textContent = '';
      try { await task(controller.signal); }
      catch (error) {
        if (!live()) return;
        if (controller.signal.aborted) status('接收已停止，请核对运行号或原键。');
        else status(errorLabel(error), 'error');
      } finally {
        subscription = null;
        if (live()) sync();
      }
    }
    stop.onclick = () => {
      subscription?.abort();
      status('接收已停止，请核对运行号或原键。');
    };

    function requestInput() {
      const obj = JSON.parse(inputs.value);
      if (!obj || Array.isArray(obj) || typeof obj !== 'object') throw TypeError();
      const pairs = Object.entries(obj).map(([name, value]) => {
        if (!contract.fields.includes(name) || value == null) throw TypeError();
        const item = typeof value === 'string' ? value : JSON.stringify(value);
        if (item.length > 512) throw RangeError();
        return [name, item];
      });
      return {message:message.value.trim(), inputs:Object.fromEntries(pairs)};
    }

    async function invoke(signal, retry) {
      if (!consent.checked) return;
      let input;
      if (!retry) {
        try { input = requestInput(); }
        catch {
          status('请检查业务参数。只允许契约内字段，每项编码后不超过 512 个字符。', 'error');
          return;
        }
      }
      status('正在核验契约…');
      let client;
      try { client = await import('/invoke.mjs'); }
      catch { status('无法加载接入客户端，请检查静态资源配置。', 'error'); return; }
      if (!live() || signal.aborted) return;
      if (!retry || !session.run) {
        const latest = await api(path+'/contract');
        if (!live() || signal.aborted) return;
        if (latest.releaseId !== contract.releaseId || JSON.stringify(latest.apiOutput) !== JSON.stringify(policy)) {
          stale = true;
          status('发布契约已变化，本次未发送。请刷新契约。', 'error');
          return;
        }
      }
      if (!retry) {
        session = {id:crypto.randomUUID(), input, stream:mode.value === 'AUTO' ? undefined : mode.value === 'SSE'};
      }
      const previous = session.run;
      session.terminal = null;
      reset();
      status(retry ? '重放原请求…' : '正在请求…');
      const start = performance.now();
      const result = await client.invokeAgent({
        base:'', agent:key, input:session.input, stream:session.stream, signal,
        idempotencyKey:session.id, headers:{Authorization:'Bearer ' + token},
        onRun(id) {
          if (previous && id !== previous) throw Error('Replay mismatch');
          if (!live()) return;
          session.run = id;
          identity();
        },
        onEvent:event=>observe(event,start)
      });
      if (!live() || signal.aborted) return;
      elapsed.textContent = duration(performance.now() - start);
      present(result);
      if (retry && !stale) checks.textContent = previous ?
        '幂等一致 · 运行号与上次相同' : '已使用原键恢复请求，首次运行号未知。';
    }
    send.onclick = () => execute(signal=>invoke(signal,false));
    replay.onclick = () => execute(signal=>invoke(signal,true));

    function read(signal, tail, extra = {}) {
      return fetch('/v1/runs/' + session.run + tail, {
        signal, cache:'no-store', redirect:'error',
        headers:{Authorization:'Bearer ' + token, ...extra}
      }).then(async response => {
        if (response.ok) return response;
        const problem = await response.json().catch(()=>({}));
        throw Object.assign(Error(), {code:problem.code, traceId:problem.traceId, status:response.status});
      });
    }
    refresh.onclick = () => execute(async signal => {
      const result = await (await read(signal, '/result')).json();
      if (live() && !signal.aborted) present(result);
    });

    // Ask for precisely the last frame. This verifies real server cursor semantics
    // without replaying a business action or duplicating the rendered transcript.
    probe.onclick = () => execute(async signal => {
      const end = session.terminal;
      const cursor = end.seq - 1;
      const res = await read(signal,'/events', {'Last-Event-ID':String(cursor)});
      const frames = (await res.text()).split(/\r?\n\r?\n/)
        .map(frame=>frame.split(/\r?\n/).find(s=>s.startsWith('data:')))
        .filter(Boolean).map(line=>JSON.parse(line.slice(5)));
      if (!live() || signal.aborted) return;
      if (frames.length !== 1 || frames[0].runId !== session.run ||
          frames[0].seq !== end.seq || frames[0].type !== end.type) {
        checks.textContent = '续读校验失败，请检查代理和游标转发。';
        return;
      }
      checks.textContent = '续读通过 · Last-Event-ID ' + cursor + ' → #' + end.seq + ' · 同一运行的唯一终帧';
    });
  }
  load();
  return () => {
    disposed = true;
    subscription?.abort();
    host.remove();
  };
}
