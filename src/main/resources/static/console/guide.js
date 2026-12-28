'use strict';

(() => {
  const base = location.origin + '/v1';
  const copyIcon = `<svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" aria-hidden="true">
    <rect x="8" y="8" width="13" height="13" rx="2"/><path d="M5 16H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h10a2 2 0 0 1 2 2v1"/></svg>`;
  const endpoints = [
    ['GET', '/models', '查询可用模型，读取 id、supportsStreaming 和 maxOutputTokens。'],
    ['POST', '/chat/completions', '文字对话。普通请求返回 JSON，流式请求返回 SSE。'],
    ['GET', '/streams/{rid}?after=7', '用响应头 X-Request-Id 补读第 7 个事件之后的内容。'],
    ['GET', '/streams/by-ref/{ref}?after=0', '未收到请求号时，用原 X-Stream-Ref 从头补读。'],
    ['POST', '/streams/{rid}/stop', '用请求号停止生成。请求体为 {}。'],
    ['POST', '/streams/by-ref/{ref}/stop', '用原 X-Stream-Ref 停止生成。请求体为 {}。']
  ];
  const failures = [
    ['400 / 415', '请求格式错误', '使用 application/json。检查模型 ID、文本消息和输出上限，不传工具调用或多模态内容。'],
    ['401 / 403', '凭据或权限异常', '确认成员密钥仍有效。续读与停止需要使用首次调用时的同一把密钥。'],
    ['402', '额度不足', '检查可用余额和在途预留，或调低 max_tokens。'],
    ['404 / 410', '资源不可用', '检查模型和请求号是否正确。回放在请求结束 24 小时后过期。'],
    ['409', '请求冲突', '重复提交时查找原请求号。若游标超出已保存的范围，请检查最后处理的事件 ID。'],
    ['429 / 503', '限流或暂无可用路由', '降低并发，检查渠道状态。响应提供 Retry-After 时按指定时间等待。'],
    ['502 / 504', '上游异常或超时', '先按请求号核对原单状态，避免重复发起生成。']
  ];

  function shellExample(mode, model, amount) {
    const auth = '  -H "Authorization: Bearer $TOKENHUB_API_KEY"';
    const json = `  -H 'Content-Type: application/json'`;
    if (mode === 'resume') {
      return `curl -sS -N "${base}/streams/by-ref/$ref?after=7" \\\n${auth}`;
    }
    if (mode === 'stop') {
      return `curl -sS "${base}/streams/by-ref/$ref/stop" \\\n${auth} \\\n${json} \\\n  -d '{}'`;
    }
    // Model names come from the catalog. Keep them inside a single-quoted JSON body.
    const quoted = JSON.stringify(model).replaceAll("'", '\\u0027');
    const streaming = mode === 'start';
    return `ref=$(python -c 'import uuid; print(uuid.uuid4())')
curl -sS -i${streaming ? ' -N' : ''} "${base}/chat/completions" \\
${auth} \\
${json} \\
  -H "Idempotency-Key: \${ref:?Python 3 required}" \\${streaming ? '\n  -H "X-Stream-Ref: $ref" \\' : ''}
  -d '{
    "model": ${quoted},
    "messages": [
      {"role": "user", "content": "简述流式响应的优点"}
    ],
    "max_tokens": ${amount}${streaming ? ',\n    "stream": true,\n    "stream_options": {"include_usage": true}' : ''}
  }'`;
  }

  function example(mode, model, amount) {
    if (mode === 'Python') return `import json, os, uuid
from urllib.request import Request, urlopen

payload = {
    "model": ${JSON.stringify(model)},
    "messages": [
        {"role": "user", "content": "简述流式响应的优点"}
    ],
    "max_tokens": ${amount},
}
headers = {
    "Authorization": "Bearer " + os.environ["TOKENHUB_API_KEY"],
    "Content-Type": "application/json",
    "Idempotency-Key": str(uuid.uuid4()),
}
req = Request("${base}/chat/completions",
              json.dumps(payload).encode(), headers)
with urlopen(req, timeout=90) as res:
    print(json.load(res)["choices"][0]["message"]["content"])`;
    if (mode === 'JavaScript') return `import { randomUUID } from "node:crypto"

const res = await fetch("${base}/chat/completions", {
  method: "POST",
  headers: {
    "Authorization": "Bearer " + process.env.TOKENHUB_API_KEY,
    "Content-Type": "application/json",
    "Idempotency-Key": randomUUID()
  },
  body: JSON.stringify({
    model: ${JSON.stringify(model)},
    messages: [
      { role: "user", content: "简述流式响应的优点" }
    ],
    max_tokens: ${amount}
  })
})
if (!res.ok) throw new Error(await res.text())
const data = await res.json()
console.log(data.choices[0].message.content)`;
    return shellExample(mode, model, amount);
  }

  function switches(options, active) {
    return options.map(([key, text]) => `<button type="button" data-view="${key}" aria-pressed="${key===active}">${text}</button>`).join('');
  }

  // Keep the sample text (including shell line continuations) intact for copying.
  function formatCode(text) {
    const tokens = text.split(/("(?:\\.|[^"\\\n])*"|\b(?:import|from|const|await|with|as|if|throw|new|curl)\b|\b(?:true|false|\d+)\b)/g);
    return tokens.map((part, i) => {
      if (i % 2 === 0) return esc(part);
      const type = part.startsWith('"') ? (/^\s*:/.test(tokens[i+1]) ? 'field' : 'string') :
        /^(?:true|false|\d+)$/.test(part) ? 'value' : 'keyword';
      return '<span class="guide-' + type + '">' + esc(part) + '</span>';
    }).join('');
  }

  function reference() {
    return `<h2>接口一览</h2>
      <p>路径均相对于上方的基础地址。每次请求都携带 <code>Authorization: Bearer &lt;成员密钥&gt;</code>。</p>
      <dl class="guide-rows">${endpoints.map(([method, path, help]) => `<div>
        <dt><span class="guide-method ${method==='GET'?'guide-get':''}">${method}</span><code>${path}</code></dt>
        <dd>${help}</dd></div>`).join('')}</dl>
      <h2>对话参数</h2>
      <p><code>model</code> 和 <code>messages</code> 必填。消息数组至少包含一条文本，角色可用 system、developer、user 或 assistant。每次请求生成一条回复。</p>
      <p><code>max_tokens</code> 和 <code>max_completion_tokens</code> 任选其一，使用正整数。未指定或超过模型上限时，按模型上限预留与转发。</p>
      <p>流式请求使用 <code>stream: true</code>。若需要用量，请同时将 <code>stream_options.include_usage</code> 设为 true。用量事件的 <code>choices</code> 可能为空。</p>
      <h2>重复请求</h2>
      <p>应用为每次新生成分配一个 UUID，放入 <code>Idempotency-Key</code>。同一笔调用重试时保留原值。同一把密钥重复提交已受理的幂等键会收到 409，可从 <code>X-Request-Id</code> 找到原单，不会再次生成或扣款。</p>`;
  }

  function errors() {
    return `<h2>错误处理</h2>
      <p>对话请求失败时，先看 <code>error.code</code> 和 <code>error.message</code>。若有 <code>X-Request-Id</code>，请保留它以便核查。</p>
      <dl class="guide-rows guide-errors">${failures.map(([status, issue, help]) => `<div><dt><code>${status}</code>${issue}</dt><dd>${help}</dd></div>`).join('')}</dl>
      <h2>流已连接后报错</h2><p>HTTP 200 表示连接建立。若收到带 <code>error</code> 的 SSE 事件，按事件原因处理。若连接在结束标记前中断且没有错误事件，请先补读原单。</p>`;
  }

  screens['/docs'] = async el => {
    const member = profile.role === 'MEMBER';
    el.innerHTML = `<article class="guide">
      <div class="guide-intro">
        <div><h1>API 接入指南</h1><p>通过 Chat Completions 接口调用文本模型。</p></div>
        ${member ? '<a class="btn" href="#/keys">管理 API 密钥 <span aria-hidden="true">→</span></a>' : ''}
      </div>
      <div class="guide-url"><span>基础地址</span><code>${esc(base)}</code><button type="button" data-copy="base" aria-label="复制基础地址">${copyIcon}复制</button></div>
      <nav aria-label="文档章节">${switches([['quick','快速接入'],['stream','流式与续读'],['api','接口一览'],['errors','错误处理']], 'quick')}</nav>
      <div class="guide-page"></div>
    </article>`;
    const guide = el.querySelector('.guide');
    const panel = guide.querySelector('.guide-page');
    let section='quick', language='cURL', operation='start';
    let models=[], selected='', loading=true, loadError=false;
    const hints = {
      cURL:'Bash · 通过 Python 3 生成 UUID，部分系统请改用 python3。',
      Python:'Python 3 · 仅使用标准库',
      JavaScript:'Node.js 18+ · 保存为 .mjs 文件',
      start:'Bash · 通过 Python 3 生成 UUID，部分系统请改用 python3。',
      resume:'将 after=7 换为已处理的最后一个事件号。',
      stop:'保留原请求的 ref 与密钥，停止后继续读取尾段。'
    };
    function drawExample() {
      const streaming = section==='stream';
      const mode = streaming ? operation : language;
      const model = models.find(m=>m.id===selected);
      const choices = streaming ? [['start','发起请求'],['resume','断线补读'],['stop','停止生成']] :
        [['cURL','cURL'],['Python','Python'],['JavaScript','JavaScript']];
      const needsModel = !['resume','stop'].includes(mode);
      const ready = !needsModel || model;
      const text = ready ? example(mode, selected, Math.min(128,model?.maxOutputTokens || 128)) :
        (loading ? status : '请先通过 GET /v1/models 查询可用模型。');
      const code = panel.querySelector('.guide-code');
      code.innerHTML = `<div class="guide-codebar">
          <div role="group" aria-label="${streaming?'流式操作':'代码语言'}">${switches(choices, mode)}</div>
          <button type="button" data-copy="code" aria-label="复制代码" ${ready?'':'disabled'}>${copyIcon}复制</button>
        </div>
        <pre tabindex="0" aria-label="请求示例"><code>${formatCode(text)}</code></pre>
        <div class="guide-hint">${esc(hints[mode])}</div>`;
    }

    function render() {
      for(const b of guide.querySelectorAll('nav button')) b.setAttribute('aria-pressed', String(b.dataset.view===section));
      if(section==='api' || section==='errors') {
        panel.innerHTML = section==='api' ? reference() : errors();
        return;
      }
      const streaming=section==='stream';
      const choices=models.filter(m=>!streaming || m.supportsStreaming);
      if(!choices.some(m=>m.id===selected)) selected=choices[0]?.id || '';
      const status=loading?'正在读取模型…':loadError?'未能加载模型':streaming?'暂无流式模型':'暂无可用模型';
      const select = `<select aria-label="示例模型" ${choices.length?'':'disabled'}>
        ${choices.map(m=>`<option value="${esc(m.id)}" ${m.id===selected?'selected':''}>${esc(m.id)}${m.localSimulation?' · 本地体验':''}</option>`).join('') || `<option>${status}</option>`}
      </select>`;
      const steps = streaming ? [
        ['开始接收', `${select}发送小写 UUID 作为 <code>X-Stream-Ref</code>，保存它和响应头中的 <code>X-Request-Id</code>。示例沿用终端里的 <code>$ref</code>。`],
        ['从断点补读', '按空行分隔 SSE 事件。完整处理后再保存 <code>id</code>。断线时用原密钥和最后的事件号补读，首次从 0 开始。正常结束会收到 <code>[DONE]</code>。'],
        ['主动停止', '断开连接后仍会生成和计费。如需停止，请显式调用停止接口。<code>accepted</code> 表示是否受理，最终扣款以调用记录为准。']
      ] : [
        ['准备成员密钥', `${member ? '创建或使用已有的成员密钥' : '由成员使用自己的 API 密钥'}，将它保存在服务端环境变量 <code>TOKENHUB_API_KEY</code> 中。请勿写入网页源码。`],
        ['选择模型', `${select}切换后示例会自动更新。执行代码时将按当前模型计费。`],
        ['读取回答', '从 <code>choices[0].message.content</code> 读取正文，用量见 <code>usage</code>。请保留响应头中的 <code>X-Request-Id</code> 以便查账。']
      ];
      panel.innerHTML=`<div class="guide-example">
        <div><h2>${streaming?'持续接收回答':'发送第一条消息'}</h2>
        <ol>${steps.map(([label, details])=>`<li><strong>${label}</strong><p>${details}</p></li>`).join('')}</ol></div>
        <div class="guide-code"></div>
      </div>
      <div class="guide-note">${streaming?
        '网关保留已结束的流式回答 24 小时。补读只获取已有事件，不会发起新的模型调用。':
        '示例每运行一次就发起一次新生成。若需重试同一请求，请复用原幂等键。'}</div>`;
      panel.querySelector('select').onchange = e=>{ selected=e.target.value; drawExample(); };
      drawExample();
    }

    guide.onclick = async e => {
      const button=e.target.closest('button');
      if (!button) return;
      if (button.dataset.copy) {
        const source=guide.querySelector(button.dataset.copy==='code'?'.guide-code code':'.guide-url code');
        try { await navigator.clipboard.writeText(source.textContent); toast('已复制'); }
        catch (_) {
          if(!source.isConnected) return;
          window.getSelection()?.selectAllChildren(source);
          toast('已选中内容，请手动复制');
        }
        return;
      }
      const view=button.dataset.view;
      if(button.closest('nav')) {
        section=view;
        render();
      } else {
        if(section==='stream') operation=view;
        else language=view;
        drawExample();
        panel.querySelector('.guide-code [aria-pressed="true"]').focus({preventScroll:true});
      }
    };
    render();
    try {
      const {data} = await api('GET', member ? '/api/me/models' : '/api/admin/models');
      models = member ? data.data : data.filter(m=>m.available).map(m=>({...m,id:m.name}));
    } catch (_) { loadError=true; }
    loading=false;
    if(guide.isConnected && ['quick','stream'].includes(section)) render();
  };
})();
