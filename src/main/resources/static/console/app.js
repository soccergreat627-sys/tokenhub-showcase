/* TokenHub console: hash router + fetch helpers + one render function per screen. No framework, no build. */
'use strict';

// ---------- state & helpers ----------
const $ = (sel, root = document) => root.querySelector(sel);
let profile=null;
const memberAuth=()=>consoleSession.token();
const esc = (s) => String(s ?? '').replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
const money = (s) => s == null ? '-' : (String(s).replace(/(\.\d*?)0+$/, '$1').replace(/\.$/,'') || '0');
const when = (s) => s ? s.replace('T', ' ').replace(/\.\d+Z$/, 'Z') : '-';
const mask = (k) => k ? k.slice(0, 10) + '…' + k.slice(-4) : '';
const statusTag = (s) => s==='EXPIRED'?'<span class="tag warning">已过期</span>':`<span class="tag ${s === 'ACTIVE' ? 'success' : s === 'DISABLED' ? 'error' : ''}">${esc(s)}</span>`;
const stateTag = (s) => `<span class="tag ${({ SUCCEEDED: 'success', FAILED: 'error', IN_FLIGHT: 'blue', RESERVED: 'warning' })[s] || ''}">${esc(s)}</span>`;

const coolTag = (sec) => sec > 0 ? `<span class="tag warning">冷却中，还剩 ${sec} 秒</span>` : '<span class="muted">-</span>';
const attemptTag = (s) => `<span class="tag ${({ COMPLETED: 'success', FAILED: 'error', UNKNOWN: 'warning' })[s] || ''}">${esc(s)}</span>`;
/** The state_reason codes of docs/api/08, section 3.2, in words. */
const REASONS = {
  RECOVERED:'网关中断后自动恢复', OUTPUT_LIMIT:'达到输出上限', NO_USAGE_LIMIT:'达到输出上限且缺少用量',
  UPSTREAM_BROKEN: '上游说到一半断了', UPSTREAM_STALLED: '上游没动静了', UPSTREAM_TIMEOUT: '到总时限了',
  UPSTREAM_BAD_RESPONSE: '上游发来的东西看不懂', UPSTREAM_BAD_STATUS: '上游回了错误码', UPSTREAM_UNREACHABLE: '连不上上游',
  GLM_STREAM_STOP_LIMIT: '有停止成本待核，请降低输出上限', GLM_STREAM_USER_RISK: '成员风险额度不足',
  GLM_STREAM_PROVIDER_RISK: '渠道风险额度不足', GLM_STREAM_BUDGET_REQUIRED: '未启用渠道采购预算',
  STOPPING: '停止中', AWAITING_USAGE: '已停止，等待核账', CLIENT_STOP: '用户主动停止', CLIENT_GONE: '客户端断开连接', NO_USAGE: '上游未返回有效用量', NO_ROUTE: '没有能用的上游', INTERNAL_ERROR: '网关自己出错',
};
/** The three codes a broken-off stream can end with, section 3.6. */
const CUT_OFF = { upstream_error: '上游断了', upstream_timeout: '上游太久没动静，或者到总时限了', internal_error: '网关自己出错了' };
// A paid request can still have an incomplete answer (client stop or old tariff).
const isStopping=r=>['RESERVED','IN_FLIGHT'].includes(r.state)&&['STOPPING','CLIENT_STOP'].includes(r.reason??r.stateReason);
const awaitingUsage=r=>r.state==='IN_FLIGHT'&&(r.reason??r.stateReason)==='AWAITING_USAGE';
const canContinue=r=>!awaitingUsage(r)&&['RESERVED','IN_FLIGHT'].includes(r.state);
const tailNotice='继续接收网关已收到的尾段，随后显示本单结算进度。';
const stopRule='首段前停止免收。有正文时按上游确认的输入和已生成的输出计费，可能包含未收到的部分。只有逐笔总量时按较低单价计费，超时未核实则按输入和已保存的正文估算。实收不超过预留。';
const totalRule='这笔账单只有总量，未拆分输入和输出。全部按两种单价中较低的一种计算。';
const stopNotes=r=>({
  STOP_RECEIPT:'按上游最终回执计费，已生成的输出可能多于收到的正文。',
  STOP_STATEMENT:'按上游逐笔明细计费，已生成的输出可能多于收到的正文。',
  STOP_TOTAL:totalRule,
  STOP_BPE:'智谱缺少最终用量，按本地分词估算输入和已保存的正文。多人共享的账单差额不扣入个人钱包。',
  STOP_TEXT:'缺少可核实的逐笔用量，按输入和已保存的全部正文（含尾段）保守估算。',
  STOP_MOCK:'按模拟上游规则计算输入和已保存的全部正文（含尾段）。'
}[r.estimateRule]||'');
function settleTime(r) {
  const ms=Date.parse(r.settleBy);
  return Number.isFinite(ms)?new Date(ms).toLocaleString('zh-CN',{hour12:false}):'';
}
function awaitingNotice(r) {
  const until=settleTime(r);
  return '已停止 · 待核账 · 本单预留 '+money(r.holdAmount)+'，尚未扣款。'+
    (until?'核账截止时间 '+until+'（本地时间）。':'')+'到期仍无逐笔用量则按文本估算。可在「我的调用」查看结果。';
}
function resultName(r) {
  const reason=r.reason??r.stateReason;
  if(isStopping(r))return '停止中';
  if(awaitingUsage(r))return '主动停止';
  if(r.state==='RESERVED')return '已预留';
  if(r.state==='IN_FLIGHT')return '生成中';
  if(reason==='OUTPUT_LIMIT'||reason==='NO_USAGE_LIMIT')return '达到输出上限';
  if(reason==='CLIENT_STOP')return '主动停止';
  if(reason==='CLIENT_GONE')return '客户端断开';
  if(reason==='RECOVERED')return '中断后恢复';
  if(['UPSTREAM_STALLED','UPSTREAM_TIMEOUT'].includes(reason))return '响应超时';
  if(reason==='UPSTREAM_BROKEN'||(r.state==='FAILED'&&(r.delivered??r.deliveredTokens)>0))return '回答中断';
  return r.state==='SUCCEEDED'?'正常结束':'调用失败';
}
function billingName(r) {
  if(awaitingUsage(r))return r.charged==null?'待核账':'需核对';
  if(r.state==='FAILED')return r.charged!=null?'需核对':'未扣款';
  if(r.state!=='SUCCEEDED')return '待结算';
  return 'charged' in r && r.charged==null?'待核对':'已结算';
}
function resultTag(r) {
  const name=resultName(r);
  const tone=name==='正常结束'?'success':name==='调用失败'?'error':
    ['已预留','生成中','停止中'].includes(name)?'blue':'warning';
  return '<span class="tag '+tone+'">'+esc(name)+'</span>';
}
const duration = (ms) => ms < 1000 ? `${Math.round(ms)} 毫秒` : `${(ms / 1000).toFixed(1)} 秒`;

function toast(text, isErr) {
  const t = $('#toast');
  t.textContent = text; t.className = 'toast' + (isErr ? ' err' : ''); t.hidden = false;
  clearTimeout(toast.timer); toast.timer = setTimeout(() => { t.hidden = true; }, 2600);
}
function print(kind, text) {
  const log = $('#log');
  if (log.classList.contains('muted')) { log.classList.remove('muted'); log.textContent = ''; }
  const span = document.createElement('span'); span.className = kind; span.textContent = text + '\n';
  log.appendChild(span); while(log.childElementCount>160) log.firstElementChild.remove(); log.scrollTop = log.scrollHeight;
}


/** Successful stream responses stay unread so the caller can render them as they arrive. */
async function api(method, path, body, key = consoleSession.token(), extraHeaders = {}, streamSignal = null) {
  const headers = { ...extraHeaders };
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  if (key) headers['Authorization'] = `Bearer ${key}`;
  print('req', `→ ${method} ${path}` + (key ? `   Authorization: Bearer ${"***"}` : '   (无 Authorization)') + (body !== undefined ? `\n  ${JSON.stringify(body, (name, v) => ['apiKey','password','providerResponseId'].includes(name) && v ? '***' : v)}` : ''));   // a provider's key must not stay readable on the screen
  let res;
  try {
    const stop=method==='POST' && /^\/api\/me\/requests\/(?:stop-pending|[^/]+\/stop)$/.test(path);
    res = await fetch(path, { method, headers, body: body !== undefined ? JSON.stringify(body) : undefined,
      ...(streamSignal ? {signal:streamSignal,cache:'no-store',redirect:'error'} : {}),
      ...(stop ? {keepalive:true,signal:AbortSignal.timeout(12000)} : {}) });
  } catch (e) {
    if (streamSignal) throw e; // Delivery failures have inline feedback and retries.
    print('err', `← 网络错误：${e.message}（程序没启动？）`);
    toast('连不上后端：' + e.message, true);
    throw e;
  }
  if (res.status===401 && key===consoleSession.token()) {
    consoleSession.signOut();
    throw Object.assign(new Error('请重新登录'),{status:401});
  }
  if (streamSignal && res.ok) return res;
  const text = await res.text().catch(e=>{if(res.ok)throw e;return '';});
  let data = text;
  try { data = text ? JSON.parse(text) : null; } catch (_) { /* keep text */ }
  const shown = data?.items && data?.summary && path.includes('/usage?') ? {rows:data.items.length,summary:data.summary} : data?.token ? { ...data, token:'***' } : (data && typeof data === 'object' && data.key) ? { ...data, key: mask(data.key) + '（明文只在弹窗里）' } : data;
  print(res.ok ? 'ok' : 'err', `← ${res.status}` + (res.headers.get('X-Request-Id') ? `   X-Request-Id: ${res.headers.get('X-Request-Id')}` : '') + `\n  ${typeof shown === 'string' ? shown : JSON.stringify(shown, null, 2)}`);
  if (!res.ok) {
    const msg = data && data.error ? `${data.error.type}: ${data.error.message}` : data && data.code ? `${data.code}: ${data.message}` : `${res.status}`;
    if(!streamSignal || (method==='POST' && data?.error?.code!=='client_stop'))toast(msg, true);
    const err = new Error(msg); err.status = res.status; err.data = data; err.headers = res.headers; throw err;
  }
  return { data, headers: res.headers, status: res.status };
}

// ---------- modal ----------
function openModal({ title, body, submitText = '确定', onSubmit, extraButtons = [] }) {
  const dlg = $('#modal');
  $('#modalTitle').textContent = title;
  $('#modalBody').innerHTML = body;
  const foot = $('#modalFoot');
  foot.innerHTML = '';
  const cancel = document.createElement('button'); cancel.type = 'button'; cancel.className = 'btn'; cancel.textContent = '关闭';
  cancel.onclick = () => dlg.close();
  foot.appendChild(cancel);
  for (const b of extraButtons) {
    const btn = document.createElement('button'); btn.type = 'button'; btn.className = 'btn'; btn.textContent = b.text; btn.title = b.title || '';
    btn.onclick = () => b.onClick(dlg);
    foot.appendChild(btn);
  }
  if (onSubmit) {
    const ok = document.createElement('button'); ok.type = 'submit'; ok.className = 'btn btn-primary'; ok.textContent = submitText;
    foot.appendChild(ok);
  }
  $('#modalForm').onsubmit = async (e) => {
    e.preventDefault();
    if (!onSubmit) { dlg.close(); return; }
    const ok = foot.querySelector('button[type="submit"]');
    ok.disabled = true;                        // a double click must not submit the form twice
    try { const keep = await onSubmit(dlg); if (!keep) dlg.close(); } catch (_) { /* toast already shown */ }
    finally { ok.disabled = false; }
  };
  dlg.showModal();
  const first = dlg.querySelector('input, select, textarea'); if (first) first.focus();
  return dlg;
}
const field = (label, inputHtml, help) => `<div class="field"><label>${esc(label)}</label>${inputHtml}${help ? `<div class="help">${esc(help)}</div>` : ''}</div>`;

// ---------- screens ----------
const screens = {};
let detachPlayground = null;
window.addEventListener('pagehide', () => detachPlayground?.());

screens['/overview'] = async el => {

  const {data:d}=await api('GET','/api/admin/overview');
  if(location.hash && location.hash!=='#/overview')return;
  const end=Number(d.succeeded)+Number(d.failed);
  const items=[['请求总量',d.requests,'流式 '+d.streams+' 次'],['正常结束率',end?(100*d.completed/end).toFixed(1)+'%':'—',d.completed+' 次正常结束 · '+end+' 次已结束'],['估算结算',d.estimated,'缺少上游用量的已结算请求'],['额度包待发',d.pending,'全部活动 · 已抢到尚未到账']];
  const slots=Array.from({length:24},(_,i)=>d.hours.find(h=>Number(h.ago)===23-i)||{total:0,failed:0});
  const max=Math.max(...slots.map(h=>Number(h.total)),1);
  el.innerHTML=`<div class="dash-banner"><div><div class="kicker">TOKENHUB &nbsp; / &nbsp; OVERVIEW</div><h1>调用概览</h1><p>近 24 小时 · ${d.users} 个启用账号 · ${d.models} 个上架模型 · ${d.providers} 家可用配置</p></div>
    <div class="actions"><button id="reload" class="btn">刷新</button><a class="btn btn-primary" href="#/playground">打开调用台 ↗</a></div></div>
    <div class="stats" id="stats">${items.map(([name,n,sub])=>`<div class="stat"><span class="stat-title">${name}</span><strong class="stat-value">${n}</strong><span class="stat-foot">${sub}</span></div>`).join('')}</div>
    <div class="charts"><section class="card"><div class="card-title"><h2>请求趋势</h2><span class="legend">请求量 <i></i> 失败</span></div>
    <div class="hist">${slots.map((h,i)=>`<button type="button" aria-label="${24-i} 至 ${23-i} 小时前，${h.total} 次请求，${h.failed} 次失败" class="bar" data-hour="${i}"><span style="height:${100*h.total/max}%"><i style="height:${h.total?100*h.failed/h.total:0}%"></i></span></button>`).join('')}</div>
    <div class="ticks"><span>24 小时前</span><span>18 小时前</span><span>12 小时前</span><span>6 小时前</span><span>现在</span></div>
    <div id="slice" aria-live="polite"></div></section>
    <section class="card shortcuts"><h2>日常操作</h2>
    <a href="#/members">成员与额度 <span>加额度、发密钥 ↗</span></a>
    <a href="#/models">模型与上游 <span>路由、调价 ↗</span></a>
    <a href="#/campaigns">活动管理 <span>发布限时额度包 ↗</span></a>
    <a href="#/ops">对账与恢复 <span>${d.leased?d.leased+' 个有效租约':'查看账目'} ↗</span></a>
    </section></div>
    <section class="card"><div class="card-title"><h2>最近调用</h2><a href="#/requests">全部记录 →</a></div>
    <div class="table-wrap"><table><thead><tr><th>单号</th><th>模型</th><th>调用结果</th><th>计费状态</th><th>来源</th><th>耗时</th></tr></thead><tbody>${d.recent.map(r=>`<tr><td><button class="link mono" data-rid="${esc(r.rid)}">…${esc(r.rid.slice(-10))}</button></td><td>${esc(r.model)} ${r.stream?'<span class="tag">流式</span>':''}</td><td>${resultTag(r)}</td><td>${billingName(r)}</td><td>${usageName(r.source)}</td><td>${r.ms==null?'—':duration(r.ms)}</td></tr>`).join('')||'<tr><td colspan="6" class="empty">还没有记录，试试调用台。</td></tr>'}</tbody></table></div></section>`;
  $('#reload',el).onclick=route;
  const inspect=b=>{ $('#slice',el).textContent=b.getAttribute('aria-label'); };
  el.querySelectorAll('.bar').forEach(b=>{b.onfocus=b.onmouseover=b.onclick=()=>inspect(b);});
  inspect(el.querySelector('.bar:last-child'));
  el.onclick=e=>{const b=e.target.closest('[data-rid]');if(b)requestDialog(b.dataset.rid);};
};

const meterName = rule => ({STOP_RECEIPT:'上游最终回执',STOP_STATEMENT:'上游逐笔明细',STOP_TOTAL:'上游总量按低价计费',STOP_BPE:'智谱本地分词估算',STOP_TEXT:'文本估算',STOP_MOCK:'模拟上游计量',OUTPUT_ONLY:'输入免费'}[rule] || '历史计量');
const cancelName = mode => ({DISCONNECT:'断开上游连接',UNSUPPORTED:'仅非流式',UNVERIFIED:'取消未验证'}[mode] || '历史渠道');
const costName = source => ({REPORTED:'上游用量',QUOTED_USAGE:'账单用量',INVOICE:'供应商金额',NO_COST:'无费用'}[source] || '待核对');
const usageName=s=>s==='ESTIMATED'?'本地估算':s==='REPORTED'?'上游报告':'—';
screens['/members'] = async (el) => {
  el.innerHTML = `<section class="card">
    <div class="toolbar"><div class="toolbar-left"><h2>成员与额度</h2><span class="muted">GET /api/admin/users</span></div>
      <div class="toolbar-right"><button class="btn" id="reload">刷新</button><input type="search" class="input" id="who" aria-label="搜索成员" placeholder="用户名或编号"><button class="btn btn-primary" id="create">新建成员</button></div></div>
    <div class="table-wrap"><table><thead><tr><th>id</th><th>用户名</th><th>角色</th><th>状态</th><th class="num">余额</th><th class="num">预留</th><th class="num">可用</th><th>创建时间</th><th>操作</th></tr></thead>
    <tbody id="rows"><tr><td colspan="9" class="empty">加载中…</td></tr></tbody></table></div>
  </section>`;
  const load = async () => {
    const rows = $('#rows', el);
    try {
      const { data } = await api('GET', '/api/admin/users');
      const filter=$('#who',el);
      if(!filter)return;
      filter.oninput=()=>{
        const q=filter.value.trim().toLowerCase();
        for(const tr of rows.rows)tr.hidden=![...tr.cells].slice(0,2).some(td=>td.textContent.toLowerCase().includes(q));
      };
      rows.innerHTML = data.length ? data.map(u => {
        const avail = u.available;
        return `<tr>
          <td class="num">${u.id}</td><td>${esc(u.username)}</td><td><span class="tag ${u.role === 'ADMIN' ? 'blue' : ''}">${esc(u.role)}</span></td><td>${statusTag(u.status)}</td>
          <td class="num">${money(u.balance)}</td><td class="num">${money(u.reserved)}</td><td class="num">${money(avail)}</td><td class="muted">${when(u.createdAt)}</td>
          <td><div class="actions">
            <button class="link" data-act="password" data-id="${u.id}" data-name="${esc(u.username)}">设置密码</button>
            <button class="link" data-act="grant" data-id="${u.id}" data-name="${esc(u.username)}">加额度</button>
            <button class="link" data-act="ledger" data-id="${u.id}" data-name="${esc(u.username)}">流水</button>
            <button class="link" data-act="newkey" data-id="${u.id}" data-name="${esc(u.username)}">发 key</button>
            <button class="link" data-act="keys" data-id="${u.id}" data-name="${esc(u.username)}">key 列表</button>
            <button class="link ${u.status === 'ACTIVE' ? 'danger' : ''}" data-act="toggle" data-id="${u.id}" data-status="${u.status}">${u.status === 'ACTIVE' ? '禁用' : '启用'}</button>
          </div></td></tr>`;
      }).join('') : '<tr><td colspan="9" class="empty">还没有成员</td></tr>';
      filter.oninput();
    } catch (e) { rows.innerHTML = `<tr><td colspan="9" class="empty">加载失败：${esc(e.message)}</td></tr>`; }
  };
  $('#reload', el).onclick = load;
  $('#create', el).onclick = () => openModal({
    title: '新建成员  POST /api/admin/users',
    body: field('用户名', '<input class="input" name="username" placeholder="3–64 位字母、数字、下划线" required>') + field('角色', '<select class="select" name="role"><option value="MEMBER">MEMBER</option><option value="ADMIN">ADMIN</option></select>'),
    submitText: '创建',
    onSubmit: async (dlg) => { const f = new FormData(dlg.querySelector('form')); await api('POST', '/api/admin/users', { username: f.get('username'), role: f.get('role') }); toast('已创建'); load(); },
  });
  el.onclick = async (e) => {
    const b = e.target.closest('button[data-act]'); if (!b) return;
    const id = b.dataset.id, name = b.dataset.name;
    if(b.dataset.act==='password')return passwordDialog(id,name);
    if (b.dataset.act === 'toggle') {
      const next = b.dataset.status === 'ACTIVE' ? 'DISABLED' : 'ACTIVE';
      try { await api('PATCH', `/api/admin/users/${id}/status`, { status: next }); toast(`已${next === 'ACTIVE' ? '启用' : '禁用'}`); load(); } catch (_) {}
    } else if (b.dataset.act === 'grant') grantDialog(id, name, load);
    else if (b.dataset.act === 'ledger') ledgerDialog(`/api/admin/wallets/${id}/ledger`, `${name} 的流水`, consoleSession.token());
    else if (b.dataset.act === 'newkey') newKeyDialog(id, name);
    else if (b.dataset.act === 'keys') keysDialog(id, name);
  };
  load();
};

/** The idempotency key is made when the dialog opens, not on click: one dialog = one intended grant.
 *  A double click or a retry reuses it, so the server answers 409 instead of granting twice. */
function grantDialog(userId, name, after) {
  const idempotencyKey = `grant-${Date.now()}-${Math.random().toString(36).slice(2, 10)}`;
  const path = `/api/admin/wallets/${userId}/grants`;
  const payload = (dlg) => { const f = new FormData(dlg.querySelector('form')); return { amount: f.get('amount'), idempotencyKey, note: f.get('note') || null }; };
  openModal({
    title: `给 ${name} 加额度  POST ${path}`,
    body: field('金额', '<input class="input mono" name="amount" value="10" required>', '最多 12 位整数 + 12 位小数，只能是正数')
      + field('备注', '<input class="input" name="note" placeholder="可选">'),
    submitText: '提交',
    extraButtons: [{ text: '连发两次（测幂等）', title: '同一个幂等键同时提交两次，应该只有一次成功', onClick: async (dlg) => {
      const body = payload(dlg);
      const results = await Promise.allSettled([api('POST', path, body), api('POST', path, body)]);
      dlg.close();
      toast('两次的结果：' + results.map(r => r.status === 'fulfilled' ? r.value.status : r.reason.status).sort().join(' 和 '));
      after();
    } }],
    onSubmit: async (dlg) => { const r = await api('POST', path, payload(dlg)); toast(`已加额度，余额 ${money(r.data.balanceAfter)}`); after(); },
  });
}

function receiptLink(x){
  if(x.entryType!=='CHARGE'||!/^charge:[A-Z0-9]{26}$/.test(x.idemKey))return esc(x.idemKey);
  return '<button type="button" class="link mono" data-receipt="'+x.idemKey.slice(7)+'" title="'+x.idemKey+'">查看调用 · …'+x.idemKey.slice(-10)+'</button>';
}

async function ledgerDialog(path, title, key) {
  const dlg = openModal({ title, body: '<div class="table-wrap"><table><thead><tr><th>id</th><th>类型</th><th class="num">金额</th><th>幂等键</th><th>备注</th><th>操作人</th><th>时间</th></tr></thead><tbody id="ledgerRows"><tr><td colspan="7" class="empty">加载中…</td></tr></tbody></table></div><div id="more"></div>' });
  let cursor = null;
  const rows = $('#ledgerRows', dlg), more = $('#more', dlg);
  rows.onclick=e=>{
    const button=e.target.closest('[data-receipt]');
    if(button){dlg.close();requestDialog(button.dataset.receipt);}
  };
  const page = async () => {
    const { data } = await api('GET', path + `?size=20${cursor ? '&cursor=' + cursor : ''}`, undefined, key);
    const html = data.items.map(x => `<tr><td class="num">${x.id}</td><td><span class="tag ${x.entryType === 'GRANT' ? 'success' : x.entryType === 'CHARGE' ? 'blue' : ''}">${esc(x.entryType==='PAYMENT'?'支付到账':x.entryType==='REFUND'?'退款冲正':x.entryType)}</span></td><td class="num">${money(x.amount)}</td><td class="mono">${receiptLink(x)}</td><td>${esc(x.note ?? '')}</td><td>${x.createdBy ?? '-'}</td><td class="muted">${when(x.createdAt)}</td></tr>`).join('');
    if (cursor === null) rows.innerHTML = html || '<tr><td colspan="7" class="empty">没有流水</td></tr>'; else rows.insertAdjacentHTML('beforeend', html);
    cursor = data.nextCursor;
    more.innerHTML = cursor ? '<button class="btn btn-sm" id="moreBtn" type="button">加载更多（游标分页）</button>' : '';
    if (cursor) $('#moreBtn', dlg).onclick = page;
  };
  try { await page(); } catch (_) { rows.innerHTML = '<tr><td colspan="7" class="empty">加载失败</td></tr>'; }
}

function newKeyDialog(userId, name) {
  openModal({
    title: `给 ${name} 发 key  POST /api/admin/users/${userId}/keys`,
    body: field('名字', '<input class="input" name="name" value="laptop" required>', '给人看的，比如 laptop、agent') +
      field('到期时间（本地时间）', '<input class="input" name="expiresAt" type="datetime-local">', '留空表示不设到期时间') +
      '<label><input type="checkbox" name="requireIdempotency"> 每次调用都必须提供幂等键</label><div id="keyResult"></div>',
    submitText: '发 key',
    onSubmit: async (dlg) => {
      const f = new FormData(dlg.querySelector('form'));
      if($('#plain',dlg))return true;
      const expiration=f.get('expiresAt');
      if(expiration&&new Date(expiration).getTime()<=Date.now()){toast('到期时间应晚于现在',true);return true;}
      const { data } = await api('POST', `/api/admin/users/${userId}/keys`, { name: f.get('name'),expiresAt:expiration?new Date(expiration).toISOString():null,requireIdempotency:f.has('requireIdempotency') });
      dlg.querySelector('button[type="submit"]').hidden=true;
      $('#modalBody',dlg).innerHTML='<div id="keyResult"></div>';
      $('#keyResult', dlg).innerHTML = `<div class="note">明文只显示这一次，关掉就再也查不到。</div><div class="secret" id="plain">${esc(data.key)}</div>
        <div class="actions" style="margin-top:8px"><button class="btn btn-sm" type="button" id="copyKey">复制</button></div>`;
      $('#copyKey', dlg).onclick = () => { navigator.clipboard.writeText(data.key); toast('已复制'); };
      return true;   // keep the dialog open so the key can be copied
    },
  });
}

async function keysDialog(userId, name) {
  const dlg = openModal({ title: `${name} 的 key  GET /api/admin/users/${userId}/keys`, body: '<div class="table-wrap"><table><thead><tr><th>id</th><th>名字</th><th>前缀</th><th>状态</th><th>创建</th><th>有效期至</th><th>最近使用</th><th>幂等策略</th><th>操作</th></tr></thead><tbody id="keyRows"></tbody></table></div>' });
  try {
    const { data } = await api('GET', `/api/admin/users/${userId}/keys`);
    $('#keyRows',dlg).onclick=async e=>{
      const b=e.target.closest('button');if(!b)return;
      const path='/api/admin/users/'+userId+'/keys/'+(b.dataset.policy||b.dataset.revoke);
      try{
        if(b.dataset.policy)await api('PUT',path+'/idempotency',{required:b.dataset.next==='true'});
        else {if(!confirm('停用这把密钥后，使用它的应用将无法继续调用。确认停用？'))return;await api('DELETE',path);}
        dlg.close();await keysDialog(userId,name);
      }catch(_){}
    };
    $('#keyRows', dlg).innerHTML = data.length ? data.map(k => `<tr><td class="num">${k.id}</td><td>${esc(k.name)}</td><td class="mono">${esc(k.keyHint)}</td><td>${statusTag(k.status)}</td><td class="muted">${when(k.createdAt)}</td><td class="muted">${k.expiresAt?esc(new Date(k.expiresAt).toLocaleString()):'长期有效'}</td><td class="muted">${when(k.lastUsedAt)}</td><td><button class="link" data-policy="${k.id}" data-next="${!k.requireIdempotency}">${k.requireIdempotency?'必填 · 改可选':'可选 · 改必填'}</button></td><td>${k.status==='ACTIVE'?'<button class="link danger" data-revoke="'+k.id+'">停用</button>':k.status==='EXPIRED'?'已过期':'已停用'}</td></tr>`).join('') : '<tr><td colspan="9" class="empty">还没有 key</td></tr>';
  } catch (_) {}
}

function procurementLabel(pricing,route) {
  const input=route.costInputPerMillion, output=route.costOutputPerMillion;
  if(input==null||output==null)return '<small class="tag warning">缺采购价</small>';
  // Compare fixed point integers, avoiding precision loss at large model prices.
  const micros=s=>{const [a,b='']=String(s).split('.');return BigInt(a+b.padEnd(12,'0').slice(0,12));};
  const low=pricing&&(micros(input)>micros(pricing.inputPerMillion)||micros(output)>micros(pricing.outputPerMillion));
  return '<small class="tag '+(low?'error':'')+'">采购 '+money(input)+' / '+money(output)+(low?' · 存在价格倒挂':'')+'</small>';
}
screens['/models'] = async (el) => {
  el.innerHTML = `<section class="card">
    <div class="toolbar"><div class="toolbar-left"><h2>上游</h2><span class="muted">GET /api/admin/providers</span></div>
      <div class="toolbar-right"><button class="btn" id="legacy">加密历史密钥</button><button class="btn" id="setupStream" title="建 4 个模型：demo-cut 说到一半断、demo-stall 说到一半没动静、demo-mute 第一家不开口就换下一家、demo-nousage 不报用量；已经有的不动">一键配置流式演示</button><button class="btn" id="setupFailover" title="建 mock-a（必然 500）、mock-b（正常）和模型 demo-failover，优先走 A">一键配置换上游演示</button><button class="btn" id="setupMock" title="建 mock 上游、demo-chat 模型、一条路由、一个价格版本；第二次点应该 409">一键配置模拟上游</button><button class="btn btn-primary" id="newProvider">新建上游</button></div></div>
    <div class="table-wrap"><table><thead><tr><th>id</th><th>名字</th><th>地址</th><th>状态</th><th>冷却</th><th>流式策略</th><th>操作</th></tr></thead><tbody id="providerRows"></tbody></table></div>
    <div class="note">上游的 key 存进去就不再返回，列表里看不到。接真实 DeepSeek：新建上游填 https://api.deepseek.com/v1 和它的 key，再建模型、加路由（上游那边叫 deepseek-chat）、定价。</div>
  </section>
  <section class="card">
    <div class="toolbar"><div class="toolbar-left"><h2>模型</h2><span class="muted">GET /api/admin/models</span></div>
      <div class="toolbar-right"><button class="btn" id="reloadModels">刷新</button><button class="btn btn-primary" id="newModel">新建模型</button></div></div>
    <div class="table-wrap"><table><thead><tr><th>id</th><th>对外名字</th><th class="num">最大输出</th><th>状态</th><th>当前价（输入 / 输出，每百万 token）</th><th>路由（优先级小的先走）</th><th>操作</th></tr></thead><tbody id="modelRows"></tbody></table></div>
  </section>`;
  let providers = [];
  const load = async () => {
    try {
      const [p, m] = await Promise.all([api('GET', '/api/admin/providers'), api('GET', '/api/admin/models')]);
      providers = p.data;
      $('#providerRows', el).innerHTML = p.data.length ? p.data.map(x => `<tr><td class="num">${x.id}</td><td>${esc(x.name)}</td><td class="mono">${esc(x.baseUrl)}</td><td>${statusTag(x.status)}</td><td>${coolTag(x.coolingSeconds)}</td><td><button class="link" data-act="policy" data-id="${x.id}">${cancelName(x.cancellationMode)}</button><br><small>${x.inputMeter==='MOCK_UTF8'?'模拟计量':'保守计量'}</small></td><td><button class="link" data-act="rotate" data-id="${x.id}">更换密钥</button> <button class="link ${x.status === 'ACTIVE' ? 'danger' : ''}" data-act="provider" data-id="${x.id}" data-status="${x.status}">${x.status === 'ACTIVE' ? '禁用' : '启用'}</button></td></tr>`).join('') : '<tr><td colspan="7" class="empty">还没有上游</td></tr>';
      $('#modelRows', el).innerHTML = m.data.length ? m.data.map(x => `<tr>
        <td class="num">${x.id}</td><td class="mono">${esc(x.name)}</td><td class="num">${x.maxOutputTokens}</td><td><span class="tag ${x.available?'success':'warning'}">${x.status!=='ACTIVE'?'已下架':!x.pricing?'未定价':!x.available?'无可用路由':x.supportsStreaming?'支持流式':'仅非流式'}</span><br><small>有效路由 ${x.availableRouteCount} / ${x.routes.length}</small></td>
        <td class="mono">${x.pricing ? `${money(x.pricing.inputPerMillion)} / ${money(x.pricing.outputPerMillion)} <span class="muted">v${x.pricing.id}</span>` : '<span class="tag warning">没定价，不能卖</span>'}</td>
        <td>${(x.routes || []).map(r => `<div class="model-route"><span class="tag ${r.available?'blue':'warning'}">${esc(r.providerName)} → ${esc(r.upstreamModel)} · p${r.priority} · ${r.status!=='ACTIVE'?'路由已停':r.providerStatus!=='ACTIVE'?'上游已停':r.supportsStreaming?'支持流式':'仅非流式'}</span> ${procurementLabel(x.pricing,r)}
          <button class="link" data-act="route-state" data-id="${x.id}" data-route-id="${r.id}" data-status="${r.status}">${r.status==='ACTIVE'?'停用':'启用'}路由</button></div>`).join('') || '<span class="tag warning">尚未添加路由</span>'}</td>
        <td><div class="actions"><button class="link" data-act="model-state" data-id="${x.id}" data-status="${x.status}">${x.status==='ACTIVE'?'下架':'上架'}</button><button class="link" data-act="route" data-id="${x.id}" data-name="${esc(x.name)}">加路由</button><button class="link" data-act="price" data-id="${x.id}" data-name="${esc(x.name)}">调价</button></div></td></tr>`).join('') : '<tr><td colspan="7" class="empty">还没有模型</td></tr>';
    } catch (e) { $('#modelRows', el).innerHTML = `<tr><td colspan="7" class="empty">加载失败：${esc(e.message)}</td></tr>`; }
  };
  $('#reloadModels', el).onclick = load;
  /** The provider with this name on the local fake provider, made if it is not there yet. The three demo buttons share them, whichever is clicked first. */
  const mockProvider = async (name) => (await api('GET', '/api/admin/providers')).data.find(p => p.name === name)
    || (await api('POST', '/api/admin/providers', { name, baseUrl: 'http://localhost:19001/v1', apiKey: null })).data;
  $('#setupMock', el).onclick = async () => {
    try {
      const p = await mockProvider('mock');
      const m = await api('POST', '/api/admin/models', { name: 'demo-chat', maxOutputTokens: 1024 });
      await api('POST', `/api/admin/models/${m.data.id}/routes`, { providerId: p.id, upstreamModel: 'mock-small', priority: 100 });
      await api('POST', `/api/admin/models/${m.data.id}/pricing`, { inputPerMillion: '1.000000', outputPerMillion: '2.000000' });
      toast('模拟上游配好了');
    } catch (_) {}
    load();
  };
  $('#setupFailover', el).onclick = async () => {
    try {
      const a = await mockProvider('mock-a'), b = await mockProvider('mock-b');
      const m = await api('POST', '/api/admin/models', { name: 'demo-failover', maxOutputTokens: 1024 });
      await api('POST', `/api/admin/models/${m.data.id}/routes`, { providerId: a.id, upstreamModel: 'mock-500', priority: 10 });
      await api('POST', `/api/admin/models/${m.data.id}/routes`, { providerId: b.id, upstreamModel: 'mock-small', priority: 20, costInputPerMillion: '0.5', costOutputPerMillion: '1' });
      await api('POST', `/api/admin/models/${m.data.id}/pricing`, { inputPerMillion: '1.000000', outputPerMillion: '2.000000' });
      toast('配好了，到调用台选 demo-failover 试试');
    } catch (_) {}
    load();
  };
  /** Looks first and adds only what is missing, so it can be clicked again. */
  $('#setupStream', el).onclick = async () => {
    try {
      const mock = await mockProvider('mock'), a = await mockProvider('mock-a'), b = await mockProvider('mock-b');
      const { data: models } = await api('GET', '/api/admin/models');
      const demos = {
        'demo-cut': [[mock, 'mock-cut', 10]],
        'demo-stall': [[mock, 'mock-stall', 10]],
        'demo-mute': [[a, 'mock-mute', 10], [b, 'mock-small', 20]],      // two providers, because a model may have only one route to each
        'demo-nousage': [[mock, 'mock-nousage', 10]],
      };
      for (const [name, routes] of Object.entries(demos)) {
        const m = models.find(x => x.name === name) || (await api('POST', '/api/admin/models', { name, maxOutputTokens: 1024 })).data;
        for (const [p, upstreamModel, priority] of routes) {
          if (m.routes.some(r => r.providerId === p.id)) continue;
          await api('POST', `/api/admin/models/${m.id}/routes`, { providerId: p.id, upstreamModel, priority, costInputPerMillion: '0.5', costOutputPerMillion: '1' });
        }
        if (!m.pricing) await api('POST', `/api/admin/models/${m.id}/pricing`, { inputPerMillion: '1.000000', outputPerMillion: '2.000000' });
      }
      toast('配好了，到调用台选 demo-cut、demo-stall、demo-mute、demo-nousage 试试');
    } catch (_) {}
    load();
  };
  $('#legacy',el).onclick=()=>openModal({
    title:'加密历史上游密钥',
    body:'将所有旧明文凭证用当前主密钥加密。请先确认已备份主密钥，所有网关均使用同一份配置。',
    onSubmit:async()=>{const {data}=await api('POST','/api/admin/providers/encrypt-legacy',{});toast('已转换 '+data.migrated+' 条');}
  });
  $('#newProvider', el).onclick = () => openModal({
    title: '新建上游  POST /api/admin/providers',
    body: field('名字', '<input class="input" name="name" placeholder="deepseek" required>') + field('地址（到 /v1 为止）', '<input class="input mono" name="baseUrl" placeholder="https://api.deepseek.com/v1" required>') + field('上游的 key', '<input class="input mono" name="apiKey" placeholder="模拟上游留空">', '使用主密钥加密，模拟上游请留空'),
    submitText: '创建',
    onSubmit: async (dlg) => { const f = new FormData(dlg.querySelector('form')); await api('POST', '/api/admin/providers', { name: f.get('name'), baseUrl: f.get('baseUrl'), apiKey: f.get('apiKey') || null }); toast('已创建'); load(); },
  });
  $('#newModel', el).onclick = () => openModal({
    title: '新建模型  POST /api/admin/models',
    body: field('对外名字', '<input class="input mono" name="name" placeholder="deepseek-chat" required>', '成员在请求里写的 model') + field('最大输出 token', '<input class="input mono" name="maxOutputTokens" value="4096" required>', '客户端没传 max_tokens 时的上限，估算用'),
    submitText: '创建',
    onSubmit: async (dlg) => { const f = new FormData(dlg.querySelector('form')); await api('POST', '/api/admin/models', { name: f.get('name'), maxOutputTokens: Number(f.get('maxOutputTokens')) }); toast('已创建，记得加路由和定价'); load(); },
  });
  el.onclick = async (e) => {
    const b = e.target.closest('button[data-act]'); if (!b) return;
    const id = b.dataset.id, name = b.dataset.name;
    if (['model-state','route-state'].includes(b.dataset.act)) {
      const route=b.dataset.act==='route-state', active=b.dataset.status==='ACTIVE';
      if(active&&!confirm(route?'确认停用此路由？后续请求将改走其他可用路由。':'确认下架此模型？它将从调用台和 SDK 列表移除。'))return;
      b.disabled=true;
      try{
        await api('PATCH','/api/admin/models/'+id+(route?'/routes/'+b.dataset.routeId:'')+'/status',{status:active?'DISABLED':'ACTIVE'});
        await load();
        toast('模型和路由状态已更新');
      }catch(_){b.disabled=false;}
      return;
    }
    if (b.dataset.act === 'policy') {
      const provider=providers.find(p=>String(p.id)===String(id));
      const choices=(values,selected)=>values.map(([k,v])=>`<option value="${k}" ${k===selected?'selected':''}>${v}</option>`).join('');
      return openModal({title:'流式策略 · '+provider.name,
        body:field('取消能力','<select name="mode" class="select">'+choices([['UNVERIFIED','未验证 · 尝试断开'],['DISCONNECT','主动断开 · 停算时间由供应商决定'],['UNSUPPORTED','不支持取消 · 仅非流式']],provider.cancellationMode)+'</select>','关闭连接后，供应商已生成且用户尚未收到的部分仍可能计费。请先确认渠道计费规则。')+
             field('主动停止的输入计量','<select name="meter" class="select">'+choices([['CONSERVATIVE','保守文本估算'],['MOCK_UTF8','本地模拟上游 UTF-8 规则']],provider.inputMeter)+'</select>','仅影响新尝试。上游异常中断整单免收。'),
        onSubmit:async dlg=>{
          await api('PATCH','/api/admin/providers/'+id+'/stream-policy',{cancellationMode:$('[name=mode]',dlg).value,inputMeter:$('[name=meter]',dlg).value});
          toast('已更新流式策略');await load();
        }});
    }
    if (b.dataset.act === 'rotate') return openModal({title:'更换上游密钥',body:field('新密钥','<input type="password" class="input" maxlength="255" required autocomplete="off">','保存时加密，不会自动启用已停用的上游。'),onSubmit:async dlg=>{await api('PUT','/api/admin/providers/'+id+'/secret',{apiKey:$('input',dlg).value});toast('密钥已更新');load();}});
    if (b.dataset.act === 'provider') {
      try { await api('PATCH', `/api/admin/providers/${id}/status`, { status: b.dataset.status === 'ACTIVE' ? 'DISABLED' : 'ACTIVE' }); load(); } catch (_) {}
      return;
    }
    if (b.dataset.act === 'route') openModal({
      title: `给 ${name} 加路由  POST /api/admin/models/${id}/routes`,
      body: field('上游', `<select class="select" name="providerId">${providers.map(p => `<option value="${p.id}">${esc(p.name)} · ${esc(p.baseUrl)}</option>`).join('')}</select>`) + field('上游那边的模型名', '<input class="input mono" name="upstreamModel" placeholder="deepseek-chat / mock-small" required>') + field('优先级', '<input class="input mono" name="priority" value="100">', '数小的先走') + field('进价：输入 / 输出（每百万 token，可不填）', '<div class="form-grid"><input class="input mono" name="costIn" placeholder="0.5"><input class="input mono" name="costOut" placeholder="1"></div>', '我们付给上游的价，不填就算不出平台成本'),
      submitText: '添加',
      onSubmit: async (dlg) => { const f = new FormData(dlg.querySelector('form')); await api('POST', `/api/admin/models/${id}/routes`, { providerId: Number(f.get('providerId')), upstreamModel: f.get('upstreamModel'), priority: Number(f.get('priority')), costInputPerMillion: f.get('costIn') || null, costOutputPerMillion: f.get('costOut') || null }); toast('已添加'); load(); },
    });
    if (b.dataset.act === 'price') openModal({
      title: `给 ${name} 定价  POST /api/admin/models/${id}/pricing`,
      body: field('输入价（每百万 token）', '<input class="input mono" name="inputPerMillion" value="1.000000" required>', '最多 6 位小数') + field('输出价（每百万 token）', '<input class="input mono" name="outputPerMillion" value="2.000000" required>') + '<div class="note">调价就是加一个新版本，旧版本不改，历史账按当时的版本算。</div>',
      submitText: '生效',
      onSubmit: async (dlg) => { const f = new FormData(dlg.querySelector('form')); await api('POST', `/api/admin/models/${id}/pricing`, { inputPerMillion: f.get('inputPerMillion'), outputPerMillion: f.get('outputPerMillion') }); toast('新价格已生效'); load(); },
    });
  };
  load();
};

screens['/playground'] = async (el) => {
  const key = memberAuth(), owner=profile.username;
  el.innerHTML = `<div class="grid-2">
    <section class="card">
      <div class="card-title"><h2>调用台 <span class="sub">使用当前账号的额度</span></h2><button class="btn btn-sm" id="reloadModels">刷新模型</button></div>
      <div id="callNotice" class="note" hidden></div>
      <label class="field">调用密钥<select id="callKey" class="select" aria-label="调用密钥"></select></label>
      <div class="form-grid">
        ${field('模型', '<select class="select mono" id="model"><option>加载中…</option></select>')}
        ${field('max_tokens', '<input class="input mono" id="maxTokens" value="64">', '写死进转发的请求，决定预留多少')}
        ${field('Idempotency-Key（可选）', '<input class="input mono" id="idem" placeholder="留空就不带">', '同一个键第二次发应该 409')}
        <div class="field"><label for="stream">流式</label><input type="checkbox" role="switch" class="switch" id="stream" checked><div class="help">字一段一段出来，不用等全部写完</div></div>
      </div>
      ${field('消息', '<textarea class="textarea" id="msg">用一句话介绍一下你自己</textarea>')}
      <div class="actions"><button class="btn btn-primary" id="send" disabled>发送</button><button class="btn" id="reconnect" hidden>重新连接</button><button class="btn" id="burst" title="同时发 70 个请求，看限流拦下几个">连发 70 次（测限流）</button><span class="muted" id="timing"></span></div>
      <p class="note" id="streamPolicy">断网、刷新或关闭页面后，服务器会继续生成，成功保存的回复照常计费。断线后会自动重连，也可在 24 小时内从<a href="#/history">我的调用</a>找回回复。<br>点「停止」后可能收到尾段。${stopRule}上游异常断流或超时免收。</p>
      <div id="result" hidden>
        <div id="savedReply" class="card-title" hidden><h2>原调用的回复 <span id="replyModel" class="sub"></span></h2><a href="#/history">返回我的调用</a></div>
        <dl class="kv"><dt>状态</dt><dd id="rStatus"></dd><dt>X-Request-Id</dt><dd id="rRid"></dd>
          <dt class="only-stream">第一个字</dt><dd class="only-stream" id="rFirst"></dd><dt class="only-stream">一共</dt><dd class="only-stream" id="rTotal"></dd>
          <dt>usage</dt><dd id="rUsage"></dd><dt>回复</dt><dd id="rText" class="answer"></dd></dl>
        <div id="rEnd" hidden></div>
        <div id="receipt" role="status" aria-live="polite"></div>
      </div>
    </section>
    <section class="card">
      <div class="card-title"><h2>我的额度 <span class="sub">GET /api/me/wallet</span></h2><button class="btn btn-sm" id="reloadWallet">刷新</button></div>
      <div class="stats" id="walletStats"><div class="stat"><div class="stat-title">可用</div><div class="stat-value">-</div></div></div>
      <div class="card-title"><h2>同一个请求用 SDK 怎么发</h2></div>
      <pre class="code" id="snippet"></pre>
    </section>
  </div>`;
  const btn = $('#send', el), timing = $('#timing', el), result = $('#result', el), wallet = $('#walletStats', el), streamRows = el.querySelectorAll('.only-stream');
  const reconnect=$('#reconnect',el), burst=$('#burst',el), policy=$('#streamPolicy',el);
  const savedReply=$('#savedReply',el), replyModel=$('#replyModel',el);
  const [rStatus, rRid, rFirst, rTotal, rUsage, rText, rEnd] = ['#rStatus', '#rRid', '#rFirst', '#rTotal', '#rUsage', '#rText', '#rEnd'].map(s => $(s, el));
  let preferredStream=true, running=null, catalogueReady=false, sending=false, changedAt=-1000;
  function updateActions(){
    btn.disabled=running?running.stopping:!catalogueReady||sending;
    btn.textContent=running?(running.finishing?'接收中…':running.stopping?'停止中…':'停止'):'发送';
    btn.classList.toggle('btn-primary',!running);
    btn.classList.toggle('btn-danger',!!running);
    burst.hidden=!!running;
    burst.disabled=!catalogueReady||sending;
    policy.hidden=!running&&!$('#stream',el).checked;
  }
  const updateSelection=()=>{
    const selected=$('#model',el)?.selectedOptions[0],stream=$('#stream',el),notice=$('#callNotice',el);
    if(!stream||!selected)return;
    stream.disabled=!selected.value||selected.dataset.streaming==='false';
    stream.checked=preferredStream&&!stream.disabled;
    updateActions();
    notice.hidden=!stream.disabled;
    if(stream.disabled)notice.textContent=selected.value?'该模型当前只有非流式路由，已切换为一次性返回。':'暂时没有已定价且路由启用的模型，请联系管理员。';
    const limit=selected.dataset.limit;
    const hint=$('#maxTokens',el).closest('.field').querySelector('.help');
    if(limit)hint.textContent='模型上限 '+limit+' token。超出时按上限预留并转发。';
    const required=$('#callKey',el).selectedOptions[0]?.dataset.required==='true';
    $('#idem',el).required=required;
    $('#idem',el).placeholder=required?'留空自动生成本次幂等键':'留空表示不使用幂等键';
    const label=$('#idem',el).closest('.field').querySelector('label');
    label.textContent=required?'Idempotency-Key（必填）':'Idempotency-Key（可选）';
    snippet();
  };
  const loadModels = async () => {
    const sel = $('#model', el);
    const selector=$('#callKey',el), notice=$('#callNotice',el);
    catalogueReady=false;
    updateActions();
    let keys;
    try{({data:keys}=await api('GET','/api/me/keys'));}
    catch(_){notice.hidden=false;notice.textContent='调用密钥加载失败，请刷新模型后重试。';return;}
    if(!selector.isConnected)return;
    const previousKey=selector.value;
    selector.replaceChildren(...keys.map(k=>{
      const option=new Option(k.name+' · '+k.keyHint+(k.expiresAt?' · 到期 '+new Date(k.expiresAt).toLocaleString():'')+(k.requireIdempotency?' · 需幂等键':''),k.id);
      option.dataset.required=String(k.requireIdempotency);
      return option;
    }));
    if(keys.some(k=>String(k.id)===previousKey))selector.value=previousKey;
    notice.hidden=keys.length>0;
    if(!keys.length) {
      notice.textContent=profile.role==='ADMIN'?'请先在「成员与额度」给自己的账号签发调用密钥。':'当前账号没有调用密钥，请联系管理员开通。';
      selector.add(new Option('暂无可用密钥',''));
      sel.replaceChildren(new Option('暂无可用密钥',''));
      return;
    }
    try {
      const {data}=await api('GET','/api/me/models',undefined,key);
      if(!sel.isConnected)return;
      const old=sel.value;
      sel.replaceChildren(...data.data.map(m=>{
        const choice=new Option(m.id+(m.supportsStreaming?'':' · 仅非流式'),m.id);
        choice.dataset.streaming=String(m.supportsStreaming);
        choice.dataset.limit=String(m.maxOutputTokens);
        return choice;
      }));
      if(data.data.some(m=>m.id===old))sel.value=old;
      if(!data.data.length)sel.add(new Option('暂无可用模型',''));
      catalogueReady=!!data.data.length;
      updateSelection();
    }catch(_){
      if(!sel.isConnected)return;
      sel.replaceChildren(new Option('加载模型失败',''));
      notice.hidden=false;notice.textContent='模型目录加载失败，请刷新模型后重试。';
    }
  };
  const receipt = $('#receipt',el);
  let walletVersion=0, attempt=0, timer;
  const drawWallet = (data,version) => {
    if(!wallet.isConnected || version!==walletVersion)return;
    wallet.innerHTML = [['可用', data.available], ['余额', data.balance], ['预留中', data.reserved]]
      .map(([t,v])=>'<div class="stat"><div class="stat-title">'+t+'</div><div class="stat-value">'+money(v)+'</div></div>').join('');
  };
  const loadWallet = async () => {
    if(!key || !wallet.isConnected)return;
    const version=++walletVersion;
    try {
      const {data}=await api('GET','/api/me/wallet',undefined,key);
      drawWallet(data,version);
      return data;
    } catch (_) {}
  };
  const trackSettlement = (id,rid,stopped) => {
    // Never infer a single charge from a shared wallet's balance delta.
    const active=()=>id===attempt && receipt.isConnected;
    const hasId=/^[A-Z0-9]{26}$/.test(rid);
    if(!active())return;
    if(!hasId && !stopped){loadWallet();return;}
    const started=Date.now();
    let checking=false;
    const refresh=async()=>{
      if(!active())return;
      try {
        let pending=false;
        if(hasId){
          const version=++walletVersion;
          const {data:d}=await api('GET','/api/me/requests/'+rid,undefined,key);
          if(!active())return;
          drawWallet(d,version);
          if(!savedReply.hidden)replyModel.textContent=d.model||'';
          pending=d.state==='RESERVED'||d.state==='IN_FLIGHT';
          checking=awaitingUsage(d);
          if(checking) {
            receipt.textContent=awaitingNotice(d);
            rUsage.textContent='待核账 · 交付估算 '+(d.delivered??'—')+' token，计费用量待确认';
          }
          else if(pending)receipt.textContent=(isStopping(d)?'停止中 · ':'')+'结算中 · 本单预留 '+money(d.holdAmount)+'，正在同步钱包';
          else if(d.state==='FAILED'){
            receipt.textContent=resultName(d)+' · '+billingName(d)+' · 本单预留已释放';
            rUsage.textContent='交付估算 '+(d.delivered??0)+' token · '+billingName(d);
          }
          else if(d.charged==null)receipt.textContent='未查到扣款流水，请核对请求记录';
          else {
            const totalOnly=d.estimateRule==='STOP_TOTAL';
            const counts=totalOnly?'总量 '+d.totalOnlyTokens+' token':'输入 '+d.inputTokens+' / 输出 '+d.outputTokens+' token';
            receipt.textContent=resultName(d)+' · 已结算 · 实收 '+money(d.charged)+' · '+(totalOnly?'按总量估算':usageName(d.source))+' · '+counts+' · 预留已释放';
            // Interim counters and the number of delivered fragments are not final usage.
            if((d.reason??d.stateReason)==='CLIENT_STOP' && stopNotes(d)){
              receipt.textContent+='。'+stopNotes(d);
              rUsage.textContent=meterName(d.estimateRule)+' · '+counts;
            }else if(d.source==='ESTIMATED'){
              rUsage.textContent=d.billedOutput==null?'按历史估算规则结算':meterName(d.estimateRule)+' · 计费输入 '+d.inputTokens+' · 交付估算 '+d.delivered+' token · 按 '+d.billedOutput+' 个输出 token 计费';
            }
          }
          if(!pending&&(d.reason??d.stateReason)==='CLIENT_STOP'&&d.charged==null&&d.state==='FAILED'&&!d.delivered)
            receipt.textContent+=' · 首段前停止免收';
        }else{
          const w=await loadWallet();
          if(!active())return;
          pending=!w || money(w.reserved)!=='0' || Date.now()-started<2000;
          receipt.textContent=pending?'已中断接收，正在核实网关状态':'未收到单号，请在「我的调用」核对本次扣款';
        }
        if(!pending)return;
      }catch(e){
        if(!active())return;
        receipt.textContent='暂时无法查询本次结算，请稍后查看「我的调用」';
        if(e.status && e.status<500 && e.status!==429)return;
      }
      const elapsed=Date.now()-started;
      if(elapsed>660000){receipt.textContent='结算仍待确认，请到「我的调用」查询';return;}
      // A stopped generation does not hold the Send button while its bill is pending.
      const delay=checking?(elapsed<15000?3000:elapsed<120000?10000:30000):(elapsed<5000?500:elapsed<90000?2000:10000);
      timer=setTimeout(refresh,delay);
    };
    refresh();
  };
  const snippet = () => {
    const model = $('#model', el).value, max = Number($('#maxTokens', el).value), msg = JSON.stringify($('#msg', el).value);
    if(!model){$('#snippet',el).textContent='请选择可用模型';return;}
    const idem=$('#idem',el).value.trim(),required=$('#idem',el).required;
    const extra=idem||required?', extra_headers={"Idempotency-Key": '+(idem?JSON.stringify(idem):'str(uuid.uuid4())')+'}':'';
    const ask = `model=${JSON.stringify(model)}, messages=[{"role": "user", "content": ${msg}}], max_tokens=${max}${extra}`;
    $('#snippet', el).textContent = `${required&&!idem?'import uuid\n':''}from openai import OpenAI
client = OpenAI(base_url="${location.origin}/v1", api_key="sk-th-…成员的 key")
` + ($('#stream', el).checked ? `stream = client.chat.completions.create(${ask},
    stream=True, stream_options={"include_usage": True})
for chunk in stream:       # 说到一半断了，这里会抛 openai.APIError
    if chunk.choices:      # 报用量的那一段，choices 可能是空的
        print(chunk.choices[0].delta.content or "", end="", flush=True)
    if chunk.usage:
        print("\\n", chunk.usage)` : `reply = client.chat.completions.create(${ask})
print(reply.choices[0].message.content, reply.usage)`);
  };
  $('#model',el).onchange=updateSelection;
  $('#callKey',el).onchange=updateSelection;
  $('#stream',el).onchange=()=>{preferredStream=$('#stream',el).checked;updateActions();snippet();};
  ['#maxTokens', '#msg', '#idem'].forEach(s => { $(s, el).oninput = snippet; $(s, el).onchange = snippet; });
  $('#reloadModels', el).onclick = loadModels;
  $('#reloadWallet', el).onclick = loadWallet;
  const usageText = (u) => u ? `prompt ${u.prompt_tokens} · completion ${u.completion_tokens} · total ${u.total_tokens}` : '-';
  /** An answer that arrived in one go: the switch is off, or it is an error from before the first word (plain JSON either way). */
  const showWhole = (t0, status, rid, data) => {
    savedReply.hidden=true;
    result.hidden = false; rEnd.hidden = true; streamRows.forEach(x => { x.hidden = true; });
    rStatus.textContent = status; rRid.textContent = rid || '-'; rUsage.textContent = usageText(data && data.usage);
    rText.textContent = data && data.choices ? (data.choices[0]?.message?.content ?? '-') : data && data.error ? `${data.error.type}: ${data.error.message}` : '-';
    timing.textContent = `${Math.round(performance.now() - t0)} ms`;
  };

  detachPlayground=()=>{
    if(!running && location.hash!=='#/playground')consoleSession.forgetStream();
    clearTimeout(timer);
    running?.delivery.detach();
    running=null;
    attempt++;
  };
  reconnect.onclick=()=>{
    if(!running)return;
    rStatus.textContent=(running.stopping&&!running.finishing?'停止中 · ':'')+'正在重新连接…';
    running.delivery.reconnect();
  };
  async function showStream(ticket,id,submission){
    const start=performance.now();
    let first, pieces=0, usage, connected=false;
    const showTimes=ended=>{
      const elapsed=duration(performance.now()-start);
      rFirst.textContent=first?duration(first-start):ended?'—':'等待中';
      rTotal.textContent=(submission?'':'本次读取 ')+elapsed+' · '+pieces+' 段';
    };
    const delivery=streamDelivery({
      ticket,key,
      onConnect(){
        consoleSession.rememberStream(owner,ticket);
        rRid.textContent=ticket.rid;
        rStatus.textContent=current.finishing?'正在读取最终结果':current.stopping?'停止中 · 继续接收尾段':connected?'已重连 · 继续接收':submission?'正在接收':'正在读取已保存的回复';
        reconnect.hidden=false;
        reconnect.textContent='重新连接';
        receipt.textContent=current.stopping&&!current.finishing?tailNotice:'接收同一笔调用，重连和查看回复不另收费';
        if(!connected)loadWallet();
        connected=true;
      },
      onData(piece){
        if(piece.usage)usage=piece.usage;
        const {content,reasoning_content:thinking}=piece.choices?.[0]?.delta??{};
        if(!content&&!thinking)return;
        first??=performance.now();
        pieces++;
        if(thinking)rText.insertAdjacentHTML('beforeend','<span class="muted">'+esc(thinking)+'</span>');
        if(content)rText.append(content);
      },
      onRetry(seconds){
        rStatus.textContent=(current.stopping&&!current.finishing?'停止中 · ':'')+'连接中断 · '+seconds+' 秒后自动重连';
        receipt.textContent=current.finishing?'正在找回原回复，无需再次发送。':current.stopping?'重连后将'+tailNotice:'服务器可能仍在生成。正在找回原回复，无需再次发送。';
        reconnect.hidden=false;
        reconnect.textContent='立即重连';
      }
    });
    const current=running={delivery,ticket,stopping:!!(ticket.stopping||ticket.closed),finishing:!!ticket.closed};
    consoleSession.rememberStream(owner,ticket);
    updateActions();
    result.hidden=false;
    savedReply.hidden=!!submission;
    if(!submission){
      $('#msg',el).value='';
      $('#msg',el).placeholder='在此输入新消息。下方显示原调用的回复。';
      btn.scrollIntoView({block:'start'});
    }
    rEnd.hidden=true;
    streamRows.forEach(x=>{x.hidden=false;});
    rStatus.textContent=current.stopping&&!current.finishing?'停止中 · 正在找回回复…':submission?'等待服务器响应':'正在找回回复…';
    if(current.stopping&&!current.finishing)receipt.textContent=tailNotice;
    rRid.textContent=ticket.rid||'-';
    rUsage.textContent='-';
    rText.textContent='';
    timing.textContent=current.stopping&&!current.finishing?tailNotice:'';
    rText.classList.add('live');
    showTimes();
    const clock=setInterval(showTimes,200);
    let outcome;
    try{outcome=await delivery.receive(submission);}
    finally{clearInterval(clock);}
    if(!outcome||running!==current||key!==consoleSession.token())return;
    running=null;
    timing.textContent='';
    if(!outcome.rejected&&!outcome.unavailable){
      ticket.closed=true;
      delete ticket.stopping;
      consoleSession.rememberStream(owner,ticket);
    }
    changedAt=performance.now();
    updateActions();
    reconnect.hidden=true;
    rText.classList.remove('live');
    receipt.textContent='';
    const {rejected,unavailable,error}=outcome;
    if(rejected||unavailable)consoleSession.forgetStream();
    if(rejected){
      const rid=rejected.headers?.get('X-Request-Id');
      showWhole(start,rejected.status,rid,rejected.data);
      if(rejected.data?.error?.code==='client_stop'){
        rStatus.textContent='已主动停止';
        rText.textContent='首段前已停止';
        trackSettlement(id,rid,true);
      }else loadWallet();
      return;
    }
    showTimes(true);
    rUsage.textContent=usage?usageText(usage):'—';
    const stopped=error?.code==='client_stop';
    if(stopped){
      receipt.textContent='已主动停止 · 正在确认结算';
      if(!pieces)rText.textContent='首段前已停止';
    }
    const missing={
      404:ticket.rid?'这笔调用没有可读取的回复，请在「我的调用」查看结算详情。':'暂未查到本次请求，请先在「我的调用」核实，避免重复发送。',
      410:'回复已超过 24 小时保存期，仍可在「我的调用」查看结算详情。',
      403:'当前账号无权查看这条回复。'
    };
    rStatus.textContent=outcome.done?(submission?'200':'回复已找回'):stopped?'已主动停止':unavailable?'无法找回回复':'回答中断';
    if(outcome.done&&submission)timing.textContent='接收完成';
    rEnd.textContent=unavailable?missing[unavailable.status]||'回复读取失败，请稍后在「我的调用」重试。':
      error&&!stopped?'没说完：'+(CUT_OFF[error.code]??error.message):'';
    rEnd.hidden=!rEnd.textContent;
    rEnd.className='note err';
    print(rEnd.hidden?'ok':'err','← '+rStatus.textContent+'   X-Request-Id: '+rRid.textContent+'   '+pieces+' 段');
    if(unavailable?.status===403||!ticket.rid)loadWallet();
    else trackSettlement(id,ticket.rid,stopped);
  }

  // A local disconnect never means "stop". Wait for acknowledgement and keep
  // reading until the terminal event so a failed stop does not hide a live answer.
  async function stopCurrent(){
    const current=running;
    if(!current||current.stopping)return;
    current.stopping=true;
    updateActions();
    rStatus.textContent='停止中…';
    timing.textContent=tailNotice;
    receipt.textContent='正在请求停止。'+tailNotice;
    const {ticket}=current;
    try {
      for(const delay of [0,150,400,800,1200,2000,3000]){
        if(delay)await new Promise(resolve=>setTimeout(resolve,delay));
        if(running!==current||key!==consoleSession.token())return;
        const rid=ticket.rid;
        const {data}=rid?await api('POST','/api/me/requests/'+rid+'/stop',undefined,key):
          await api('POST','/api/me/requests/stop-pending',{ref:ticket.ref},key);
        if(running!==current||key!==consoleSession.token())return;
        if(!rid&&!data.rid)continue;
        if(ticket.rid&&data.rid&&ticket.rid!==data.rid)throw Error('停止回执单号不匹配');
        if(data.rid){
          ticket.rid=data.rid;
          rRid.textContent=data.rid;
        }
        ticket.stopping=!!data.accepted;
        current.finishing=!data.accepted;
        updateActions();
        consoleSession.rememberStream(owner,ticket);
        rStatus.textContent=data.accepted?'停止中 · 继续接收尾段':'正在读取最终结果';
        receipt.textContent=data.accepted?'服务器已收到停止请求。'+tailNotice:'请求已结束或正在结算，正在读取结果';
        current.delivery.resumeIfWaiting();
        return;
      }
    } catch(_) { /* A missing acknowledgement is not a cancellation. */ }
    if(running!==current)return;
    current.stopping=false;
    updateActions();
    timing.textContent='停止未确认，请重试或核对调用记录。';
    rStatus.textContent='停止未确认 · 继续接收';
    receipt.textContent='停止未确认，可能仍在生成。请重试停止或在「我的调用」核实。';
  }
  btn.onclick = async () => {
    if (running) { stopCurrent(); return; }
    if (performance.now() - changedAt < 500) return;
    if(!$('#msg',el).value.trim()){toast('请先填写消息',true);$('#msg',el).focus();return;}
    $('#msg',el).placeholder='';
    const body = { model: $('#model', el).value, messages: [{ role: 'user', content: $('#msg', el).value }], max_tokens: Number($('#maxTokens', el).value) };
    if(!Number.isSafeInteger(body.max_tokens)||body.max_tokens<1||body.max_tokens>2147483647){toast('最大输出必须为正整数',true);return;}
    const idem = $('#idem', el).value.trim()||($('#idem',el).required?crypto.randomUUID():''), headers = {'X-Console-Key-Id':$('#callKey',el).value,...(idem ? { 'Idempotency-Key': idem } : {})};
    clearTimeout(timer);
    const id=++attempt;
    receipt.textContent='';
    if ($('#stream', el).checked) {
      const ref=crypto.randomUUID();
      showStream({ref},id,{body:{...body,stream:true,stream_options:{include_usage:true}},headers:{...headers,'X-Stream-Ref':ref}});
      return;
    }
    consoleSession.forgetStream();
    sending=true;
    updateActions();
    const t0 = performance.now();
    try {
      const r = await api('POST', '/api/me/chat/completions', body, key, headers);
      showWhole(t0, r.status, r.headers.get('X-Request-Id'), r.data);
      trackSettlement(id,rRid.textContent,false);
    } catch (e) { if (e.status) showWhole(t0, e.status, e.headers?.get('X-Request-Id'), e.data); loadWallet(); }
    finally { sending=false;if(btn.isConnected)updateActions(); }
  };
  $('#burst', el).onclick = async () => {
    const btn = $('#burst', el);
    if(!confirm('将向当前模型发送 70 次请求，成功的调用会消耗当前账号额度。确认继续？'))return;
    btn.disabled = true;
    const body = JSON.stringify({ model: $('#model', el).value, messages: [{ role: 'user', content: 'hi' }], max_tokens: 1 });
    print('req', `→ POST /api/me/chat/completions   连发 70 次，每次 max_tokens = 1`);
    try {
      const results = await Promise.all(Array.from({ length: 70 }, () => fetch('/api/me/chat/completions', { method: 'POST', headers: { 'Content-Type': 'application/json','X-Console-Key-Id':$('#callKey',el).value,'Idempotency-Key':crypto.randomUUID(), Authorization: `Bearer ${key}` }, body }).then(async r => r.ok ? '成功' : ({ rate_limited: '429 问得太快', too_many_running: '429 没跑完的太多', insufficient_credit: '402 额度不够' })[(await r.json()).error.code] || String(r.status))));
    if(results.includes('401')){consoleSession.signOut();return;}
    const count = {}; results.forEach(r => { count[r] = (count[r] || 0) + 1; });
    const text = Object.entries(count).map(([s, n]) => `${s} × ${n}`).join('，');
    print('ok', `← ${text}`); $('#timing', el).textContent = text;
    }catch(_){toast('部分请求未能确认，请在我的调用中核对费用',true);}
    finally{btn.disabled=false;loadWallet();}
  };
  const saved=consoleSession.currentStream(owner);
  if(saved)showStream(saved,++attempt);
  await loadModels(); loadWallet();
};

screens['/me'] = async (el) => {
  const key = memberAuth();
  el.innerHTML = `<div class="stats" id="walletStats"></div>
  <section class="card"><div class="card-title"><h2>我的流水 <span class="sub">GET /api/me/ledger</span></h2><button class="btn btn-sm" id="reload">刷新</button></div>
    <div class="table-wrap"><table><thead><tr><th>id</th><th>类型</th><th class="num">金额</th><th>幂等键</th><th>备注</th><th>时间</th></tr></thead><tbody id="rows"></tbody></table></div><div id="more"></div>
  </section>`;
  $('#rows',el).onclick=e=>{
    const button=e.target.closest('[data-receipt]');
    if(button)memberReceipt(button.dataset.receipt);
  };
  let cursor = null;
  const load = async (reset = true) => {
    if (!key) return;
    if (reset) cursor = null;
    try {
      const w = await api('GET', '/api/me/wallet', undefined, key);
      $('#walletStats', el).innerHTML = [['可用', w.data.available, 'balance − reserved'], ['余额', w.data.balance, '流水之和'], ['预留中', w.data.reserved, '生成中或待结算的请求']].map(([t, v, f]) => `<div class="stat"><div class="stat-title">${t}</div><div class="stat-value">${money(v)}</div><div class="stat-foot">${f}</div></div>`).join('');
      const { data } = await api('GET', `/api/me/ledger?size=20${cursor ? '&cursor=' + cursor : ''}`, undefined, key);
      const html = data.items.map(x => `<tr><td class="num">${x.id}</td><td><span class="tag ${x.entryType === 'GRANT' ? 'success' : 'blue'}">${esc(x.entryType==='PAYMENT'?'支付到账':x.entryType==='REFUND'?'退款冲正':x.entryType)}</span></td><td class="num">${money(x.amount)}</td><td class="mono">${receiptLink(x)}</td><td>${esc(x.note ?? '')}</td><td class="muted">${when(x.createdAt)}</td></tr>`).join('');
      if (reset) $('#rows', el).innerHTML = html || '<tr><td colspan="6" class="empty">没有流水</td></tr>'; else $('#rows', el).insertAdjacentHTML('beforeend', html);
      cursor = data.nextCursor;
      $('#more', el).innerHTML = cursor ? '<button class="btn btn-sm" id="moreBtn">加载更多</button>' : '';
      if (cursor) $('#moreBtn', el).onclick = () => load(false);
    } catch (_) {}
  };
  $('#reload', el).onclick = () => load(true);
  load(true);
};

/** What only a streamed request has. The reported numbers stand next to ours, to see how well we count. */
function streamFacts(r) {
  if (!r.firstContentAt) return [['第一个字', r.state === 'FAILED' ? '一个字都没给，没收钱' : '还没说']];
  const answered = r.attemptList.find(a => a.state === 'COMPLETED');
  const beside = (ours, reported) => (ours ?? '-') + (answered ? `（上游报的是 ${reported}）` : '');
  return [
    ['第一个字', `等了 ${new Date(r.firstContentAt) - new Date(r.createdAt)} 毫秒`],
    ['计费依据', awaitingUsage(r)?'待核账，尚未扣款':r.estimateRule==='STOP_TOTAL'?'上游总量 '+r.totalOnlyTokens+' token，按较低单价计费':r.billedOutputTokens!=null?meterName(r.estimateRule)+'，输入 '+r.billedInputTokens+'，输出按 '+r.billedOutputTokens+' token 计费': { REPORTED: '上游报的', ESTIMATED: '我们数的' }[r.usageSource] ?? (r.state === 'FAILED' ? '没收钱' : '还没结账')],
    ['我们估的输入', beside(r.estPromptTokens, answered?.promptTokens)],
    ['我们数的输出', beside(r.deliveredTokens, answered?.completionTokens) + (r.state === 'IN_FLIGHT' && !awaitingUsage(r) ? `（记到 ${when(r.lastCheckpointAt)} 为止）` : '')],
  ];
}

async function requestDialog(rid) {
  let r;
  try { r = (await api('GET', `/api/admin/requests/${rid}`)).data; } catch (_) { return; }
  const kv = [['单号', r.requestId], ['成员', r.username], ['模型', r.model], ['调用结果', resultName(r)], ['计费状态', billingName(r)], ['内部状态', r.state + (r.stateReason ? ` · ${r.stateReason} ${REASONS[r.stateReason] ?? ''}` : '')], ['预留', money(r.hold)], ['实收', money(r.charged) + (r.estimateRule==='STOP_TOTAL'?'（总量按低价）':r.usageSource === 'ESTIMATED' ? '（估算）' : '')], ['价格版本', r.pricingId], ['输入字节 / 输出上限', `${r.inputBytes ?? '-'} / ${r.maxOutputTokens ?? '-'}`], ['幂等键', r.idempotencyKey]];
  const list = (rows) => `<dl class="kv">${rows.map(([k, v]) => `<dt>${k}</dt><dd>${esc(v ?? '-')}</dd>`).join('')}</dl>`;
  // This action is separate from the cost-only JSONL import. Never guess a retry.
  const attempts=r.attemptList.filter(a=>a.state==='UNKNOWN'&&a.errorType==='CLIENT_STOP');
  if(awaitingUsage(r)&&settleTime(r))kv.push(['核账截止（本地时间）',settleTime(r)]);
  openModal({
    title: '请求详情',
    extraButtons:awaitingUsage(r)&&attempts.length===1?[{text:'提交逐笔凭证',onClick:dlg=>{
      dlg.close();
      stopUsageDialog(r,attempts[0]);
    }}]:[],
    body: `${list(kv)}${r.stream ? `<h2>流式</h2>${list(streamFacts(r))}` : ''}
      <h2>上游调用（${r.attemptList.length} 次）</h2>
      <div class="table-wrap"><table><thead><tr><th>尝试号</th><th>上游</th><th>模型</th><th>结果</th><th>HTTP</th><th>错误</th><th class="num">用量</th><th class="num">平台成本</th></tr></thead><tbody>${r.attemptList.map(a => `<tr><td class="mono">${esc(a.attemptId)}</td><td>${esc(a.provider)}<br><small>${cancelName(a.cancellationMode)}</small></td><td class="mono">${esc(a.upstreamModel)}</td><td>${attemptTag(a.state)}</td><td class="num">${a.httpStatus ?? '-'}</td><td class="mono">${esc(a.errorType ?? '')}</td><td class="num">${a.promptTokens == null ? '-' : a.promptTokens + ' + ' + a.completionTokens}</td><td class="num">${a.settledCost==null?'—':money(a.settledCost)}<br><small>${costName(a.costSource)}</small></td></tr>`).join('') || '<tr><td colspan="8" class="empty">没有调用过上游</td></tr>'}</tbody></table></div>`,
  });
}
/** What each check compares, and which columns to show when it finds something. The server decides what is wrong; this is only labels. */
const CHECKS = {
  BALANCE: ['钱包 ↔ 流水', { username: '成员', balance: '余额', ledgerTotal: '流水加起来' }],
  RESERVED: ['钱包 ↔ 请求单', { username: '成员', reserved: '占着的钱', openHolds: '没结束的单占的钱' }],
  OVERDRAWN: ['钱包自己', { username: '成员', balance: '余额', reserved: '占着的钱' }],
  CHARGE_PER_SUCCESS: ['请求单 → 流水', { requestId: '单号', username: '成员', hold: '占的钱', amount: '扣款流水', chargedUserId: '扣了谁' }],
  SUCCESS_PER_CHARGE: ['流水 → 请求单', { ledgerId: '流水 id', username: '成员', amount: '金额', idemKey: '幂等键', state: '那张单的状态' }],
  CHARGE_AMOUNT: ['流水 ↔ 用量 × 价格', { requestId: '单号', username: '成员', usageSource: '按谁的数收的', charged: '扣了', expected: '应该扣' }],
  ONE_ANSWER: ['请求单 ↔ 调用记录', { requestId: '单号', username: '成员', usageSource: '按谁的数收的', calls: '调用次数', answered: '成功的次数' }],
  STUCK: ['提醒', { requestId: '单号', username: '成员', state: '状态', hold: '占着的钱', createdAt: '创建时间' }],
  PAYMENT_LEDGER: ['支付与冲正', {orderId:'订单号',userId:'成员',state:'状态',amount:'金额'}],
  REFUND_PENDING: ['待处理退款', {orderId:'订单号',userId:'成员',state:'状态',amount:'金额',updatedAt:'更新时间'}],
  PLATFORM_PAID: ['提醒', { provider: '上游', state: '状态', errorType: '原因', calls: '次数', cost: '我们的成本' }],
  UNDER_HELD: ['提醒', { requestId: '单号', username: '成员', hold: '占的钱', actual: '实际花费' }],
};
const MONEY = new Set(['balance', 'ledgerTotal', 'reserved', 'openHolds', 'hold', 'amount', 'charged', 'expected', 'cost', 'actual']);
const checkCell = (name, v) => v == null ? `<span class="muted">${name === 'cost' ? '不知道' : '没有'}</span>`
  : name === 'requestId' ? `<button class="link mono" data-rid="${esc(v)}">…${esc(v.slice(-8))}</button>`
  : name === 'createdAt' ? when(v) : name === 'state' ? stateTag(v) : MONEY.has(name) ? money(v) : esc(v);
const checkResult = (c) => c.level === 'MUST'
  ? `<span class="tag ${c.ok ? 'success' : 'error'}">${c.ok ? '对得上' : '对不上'}</span>`
  : `<span class="tag ${c.ok ? '' : 'warning'}">${c.ok ? '没有' : '有'}</span>`;

screens['/ops'] = async (el) => {
  el.innerHTML = `<section class="card">
    <div class="toolbar"><div class="toolbar-left"><h2>对账</h2><span class="muted">GET /api/admin/reconciliation</span></div>
      <div class="toolbar-right"><select class="select" id="who" style="width:180px"><option value="">所有成员</option></select><button class="btn btn-primary" id="run">对一次账</button></div></div>
    <div id="verdict" class="verdict">正在对…</div>
    <div class="table-wrap"><table><thead><tr><th style="width:90px">结果</th><th>检查什么</th><th>拿什么和什么对</th></tr></thead><tbody id="rows"></tbody></table></div>
  </section>
  <section class="card"><div class="card-title"><h2>停流与采购保护</h2><span class="muted">本节点自启动以来 · 渠道预算全局共享</span></div>
    <div id="protection" aria-live="polite"></div>
    <p class="help">预算按 UTC 日累计每次尝试的保守估值，与用户余额和实际采购账单分开核对。轮询接管不一定是故障，请结合通知错误、停流延迟与采购差额排查。</p></section>
  <section class="card"><div class="card-title"><h2>调用毛利</h2><span class="muted">近 24 小时 · 同一成员筛选 · 最近 50 笔明细</span></div>
    <div id="margins" aria-live="polite"></div>
    <p class="help">每单合并所有重试成本。缺少任一笔成本时，整单暂不计入毛利。已知成本按供应商账单或用量与采购价计算，不含运维开销。</p></section>
  <section class="card"><div class="card-title"><h2>崩溃恢复</h2><button id="recover" class="btn">扫描过期订单</button></div><p id="recoverStats"></p></section>
  <section class="card"><div class="card-title"><h2>上游成本核对</h2></div><p class="note">需要结算待核账的停止订单时，请前往<a href="#/requests">请求记录</a>，筛选「待核账」，查看单笔详情并提交逐笔凭证。</p><p class="muted">选择 JSONL，最多 1000 条，先预览再确认。每行包含 attemptId、promptTokens、completionTokens。可提供十进制字符串 amount，否则按当时采购价计算。只登记平台成本，不改用户钱包。</p><div class="actions"><input type="file" id="truth"><button class="btn" id="confirmCost" disabled>确认登记成本</button></div><p id="diff" role="status"></p></section>`;
  bindOperations(el);
  const verdict = $('#verdict', el), rows = $('#rows', el), btn = $('#run', el);
  const run = async () => {
    btn.disabled = true;
    const who = $('#who', el).value;
    loadMargins(el,who);
    loadProtection(el);
    try {
      const { data: r } = await api('GET', '/api/admin/reconciliation' + (who ? '?userId=' + who : ''));
      const wrong = r.checks.filter(c => c.level === 'MUST' && !c.ok).length, notices = r.checks.filter(c => c.level === 'NOTICE' && !c.ok).length;
      const t = r.totals;
      verdict.className = 'verdict ' + (r.ok ? 'ok' : 'err');
      verdict.innerHTML = `<b>${r.ok ? '账是平的' : `账对不上，有 ${wrong} 条检查没过`}${notices ? `，另外有 ${notices} 条提醒` : ''}</b>
        <span>这次对了 ${t.wallets} 个钱包、${t.requests} 张单、${t.ledgerEntries} 条流水、${t.upstreamCalls} 次上游调用${t.tooOldToCheckCalls ? `。有 ${t.tooOldToCheckCalls} 张老单，那时还不记调用，只对了钱` : ''}</span>`;
      rows.innerHTML = r.checks.map(c => {
        const [compares, columns] = CHECKS[c.code] || ['', {}];
        const names = Object.keys(columns);
        const detail = c.ok ? '' : `<tr class="detail"><td></td><td colspan="2"><table><thead><tr>${names.map(n => `<th${MONEY.has(n) ? ' class="num"' : ''}>${columns[n]}</th>`).join('')}</tr></thead>
          <tbody>${c.rows.map(row => `<tr>${names.map(n => `<td${MONEY.has(n) ? ' class="num"' : ''}>${checkCell(n, row[n])}</td>`).join('')}</tr>`).join('')}</tbody></table>${c.more ? '<div class="muted">只列了前 100 条，后面还有</div>' : ''}</td></tr>`;
        return `<tr><td>${checkResult(c)}</td><td>${esc(c.title)}</td><td class="muted">${compares}</td></tr>${detail}`;
      }).join('');
    } catch (e) { verdict.className = 'verdict err'; verdict.textContent = '没对成：' + e.message; rows.innerHTML = ''; }
    finally { btn.disabled = false; }
  };
  btn.onclick = run;
  $('#who', el).onchange = run;
  el.onclick = (e) => { const b = e.target.closest('button[data-rid]'); if (b) requestDialog(b.dataset.rid); };
  try {
    const { data: users } = await api('GET', '/api/admin/users');
    $('#who', el).insertAdjacentHTML('beforeend', users.map(u => `<option value="${u.id}">${esc(u.username)}</option>`).join(''));
  } catch (_) { /* the reconciliation call below shows the same error */ }
  run();
};


// ---------- router ----------
const titles = { '/history':'我的调用', '/campaigns':'活动管理','/packs':'限时额度包', '/overview': '概览', '/members': '成员与额度', '/models': '模型与上游', '/requests': '请求记录', '/ops': '对账与恢复', '/playground': '调用台', '/me': '我的钱包' };
async function route() {
  detachPlayground?.();
  detachPlayground=null;
  clearTimeout(packTimer);
  if(!profile || !consoleSession.token())return;
  const admin=profile.role==='ADMIN';
  const landing=admin?'/overview':'/me';
  const requested=location.hash.slice(1);
  const restricted=['/overview','/members','/models','/requests','/ops','/campaigns'];
  const path=Object.hasOwn(screens,requested) && (admin||!restricted.includes(requested))?requested:landing;
  if(requested!==path)history.replaceState(null,'','#'+path);
  $('.menu-group').hidden=!admin;
  $('#adminChip').textContent=profile.username+' · '+(admin?'管理员':'成员');
  document.querySelectorAll('.menu-item').forEach(a=>{a.hidden=!admin&&restricted.includes(a.dataset.route);});
  const screen=screens[path];
  document.querySelectorAll('.menu-item').forEach(a => a.dataset.route === path ? a.setAttribute('aria-current', 'page') : a.removeAttribute('aria-current'));
  $('#crumb').textContent = titles[path] || '概览';
  const page = $('#page');
  page.onclick = null;
  page.innerHTML = '<section class="card"><div class="muted">加载中…</div></section>';
  try { await screen(page); } catch (e) { page.innerHTML = `<section class="card"><div class="empty">页面出错：${esc(e.message)}</div></section>`; }
}
window.addEventListener('hashchange', route);
$('#toggleLog').onclick = () => { $('#logcard').hidden = !$('#logcard').hidden; };
$('#clearLog').onclick = () => { const l = $('#log'); l.textContent = ''; };
