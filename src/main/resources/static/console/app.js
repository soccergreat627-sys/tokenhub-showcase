/* TokenHub console: hash router + fetch helpers + one render function per screen. No framework, no build. */
'use strict';

// ---------- state & helpers ----------
const $ = (sel, root = document) => root.querySelector(sel);
let profile=null;
const memberAuth=()=>consoleSession.token();
const esc = (s) => String(s ?? '').replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
const money = (s) => s == null ? '-' : (String(s).replace(/(\.\d*?)0+$/, '$1').replace(/\.$/,'') || '0');
const when = (s) => s ? s.replace('T', ' ').replace(/\.\d+Z$/, 'Z') : '-';
const statusTag = (s) => s==='EXPIRED'?'<span class="tag warning">已过期</span>':`<span class="tag ${s === 'ACTIVE' ? 'success' : s === 'DISABLED' ? 'error' : ''}">${esc(({ACTIVE:'启用中',DISABLED:'已停用'})[s]||s)}</span>`;
const stateTag = (s) => `<span class="tag ${({ SUCCEEDED: 'success', FAILED: 'error', IN_FLIGHT: 'blue', RESERVED: 'warning' })[s] || ''}">${esc(s)}</span>`;

const coolTag = (sec) => sec > 0 ? `<span class="tag warning">冷却中，还剩 ${sec} 秒</span>` : '<span class="muted">-</span>';
const attemptTag = (s) => `<span class="tag ${({ COMPLETED: 'success', FAILED: 'error', UNKNOWN: 'warning' })[s] || ''}">${esc(s)}</span>`;
/** The state_reason codes of docs/api/08, section 3.2, in words. */
const REASONS = {
  RECOVERED:'网关中断后自动恢复', OUTPUT_LIMIT:'达到输出上限', NO_USAGE_LIMIT:'达到输出上限且缺少用量',
  UPSTREAM_BROKEN: '上游连接中断', UPSTREAM_STALLED: '上游响应超时', UPSTREAM_TIMEOUT: '超过请求时限',
  UPSTREAM_BAD_RESPONSE: '上游响应格式异常', UPSTREAM_BAD_STATUS: '上游返回错误状态', UPSTREAM_UNREACHABLE: '无法连接上游',
  GLM_STREAM_STOP_LIMIT: '有停止成本待核，请降低输出上限', GLM_STREAM_USER_RISK: '用户风险额度不足',
  GLM_STREAM_PROVIDER_RISK: '渠道风险额度不足', GLM_STREAM_BUDGET_REQUIRED: '未启用渠道采购预算',
  STOPPING: '停止中', AWAITING_USAGE: '已停止，等待核账', CLIENT_STOP: '用户主动停止', CLIENT_GONE: '客户端断开连接', NO_USAGE: '上游未返回有效用量', NO_ROUTE: '没有可用渠道', INTERNAL_ERROR: '网关内部异常',
};
/** The three codes a broken-off stream can end with, section 3.6. */
const CUT_OFF = { upstream_error: '上游连接中断', upstream_timeout: '上游响应超时', internal_error: '网关内部异常' };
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
/** Successful stream responses stay unread so the caller can render them as they arrive. */
async function api(method, path, body, key = consoleSession.token(), extraHeaders = {}, streamSignal = null) {
  const headers = { ...extraHeaders };
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  if (key) headers['Authorization'] = `Bearer ${key}`;
  let res;
  try {
    const stop=method==='POST' && /^\/api\/me\/requests\/(?:stop-pending|[^/]+\/stop)$/.test(path);
    res = method==='GET'&&!streamSignal?await consoleSession.read(path,headers):await fetch(path, { method, headers, body: body !== undefined ? JSON.stringify(body) : undefined,
      ...(streamSignal ? {signal:streamSignal,cache:'no-store',redirect:'error'} : {}),
      ...(stop ? {keepalive:true,signal:AbortSignal.timeout(12000)} : {}) });
  } catch (e) {
    if (streamSignal) throw e; // Delivery failures have inline feedback and retries.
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
  if (!res.ok) {
    const msg = data && data.error ? `${data.error.type}: ${data.error.message}` : data && data.code ? `${data.code}: ${data.message}` : `${res.status}`;
    if(!streamSignal || (method==='POST' && data?.error?.code!=='client_stop'))toast(msg, true);
    const err = new Error(msg); err.status = res.status; err.data = data; err.headers = res.headers; throw err;
  }
  return { data, headers: res.headers, status: res.status };
}

// ---------- modal ----------
// Keep one-time secrets and credential inputs out of the DOM after close.
$('#modal').addEventListener('close',()=>{
  if($('#modal').open)return;
  $('#modalBody').replaceChildren();
  $('#modalFoot').replaceChildren();
  $('#modalForm').onsubmit=null;
});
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
    if(!ok||ok.disabled)return;
    ok.disabled = true;                        // a double click must not submit the form twice
    try { const keep = await onSubmit(dlg); if (!keep&&ok.isConnected) dlg.close(); } catch (_) { /* toast already shown */ }
    finally { ok.disabled = false; }
  };
  if(!dlg.open)dlg.showModal();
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
  el.innerHTML=`<div class="dash-banner"><div><div class="kicker">TOKENHUB &nbsp; / &nbsp; OVERVIEW</div><h1>调用概览</h1><p>近 24 小时 · ${d.users} 个启用账号 · ${d.models} 个上架模型 · ${d.providers} 个已启用渠道</p></div>
    <div class="actions"><button id="reload" class="btn">刷新</button><a class="btn btn-primary" href="#/requests">查看请求记录</a></div></div>
    <div class="stats" id="stats">${items.map(([name,n,sub])=>`<div class="stat"><span class="stat-title">${name}</span><strong class="stat-value">${n}</strong><span class="stat-foot">${sub}</span></div>`).join('')}</div>
    <div class="charts"><section class="card"><div class="card-title"><h2>请求趋势</h2><span class="legend">请求量 <i></i> 失败</span></div>
    <div class="hist">${slots.map((h,i)=>`<button type="button" aria-label="${24-i} 至 ${23-i} 小时前，${h.total} 次请求，${h.failed} 次失败" class="bar" data-hour="${i}"><span style="height:${100*h.total/max}%"><i style="height:${h.total?100*h.failed/h.total:0}%"></i></span></button>`).join('')}</div>
    <div class="ticks"><span>24 小时前</span><span>18 小时前</span><span>12 小时前</span><span>6 小时前</span><span>现在</span></div>
    <div id="slice" aria-live="polite"></div></section>
    <section class="card shortcuts"><h2>日常操作</h2>
    <a href="#/members">用户与额度 <span>分配额度与密钥 ↗</span></a>
    <a href="#/models">模型与渠道 <span>路由、调价 ↗</span></a>
    <a href="#/campaigns">活动管理 <span>发布限时额度包 ↗</span></a>
    <a href="#/ops">对账与恢复 <span>${d.leased?d.leased+' 个有效租约':'查看账目'} ↗</span></a>
    </section></div>
    <section class="card"><div class="card-title"><h2>最近调用</h2><a href="#/requests">全部记录 →</a></div>
    <div class="table-wrap"><table><thead><tr><th>单号</th><th>模型</th><th>调用结果</th><th>计费状态</th><th>来源</th><th>耗时</th></tr></thead><tbody>${d.recent.map(r=>`<tr><td><button class="link mono" data-rid="${esc(r.rid)}">…${esc(r.rid.slice(-10))}</button></td><td>${esc(r.model)} ${r.stream?'<span class="tag">流式</span>':''}</td><td>${resultTag(r)}</td><td>${billingName(r)}</td><td>${usageName(r.source)}</td><td>${r.ms==null?'—':duration(r.ms)}</td></tr>`).join('')||'<tr><td colspan="6" class="empty">暂无用户调用记录</td></tr>'}</tbody></table></div></section>`;
  $('#reload',el).onclick=route;
  const inspect=b=>{ $('#slice',el).textContent=b.getAttribute('aria-label'); };
  el.querySelectorAll('.bar').forEach(b=>{b.onfocus=b.onmouseover=b.onclick=()=>inspect(b);});
  inspect(el.querySelector('.bar:last-child'));
  el.onclick=e=>{const b=e.target.closest('[data-rid]');if(b)requestDialog(b.dataset.rid);};
};

const meterName = rule => ({STOP_RECEIPT:'上游最终回执',STOP_STATEMENT:'上游逐笔明细',STOP_TOTAL:'上游总量按低价计费',STOP_BPE:'智谱本地分词估算',STOP_TEXT:'文本估算',STOP_MOCK:'本地用量',OUTPUT_ONLY:'输入免费'}[rule] || '历史计量');
const cancelName = mode => ({DISCONNECT:'支持主动停止',UNSUPPORTED:'仅非流式',UNVERIFIED:'停止能力待确认'}[mode] || '历史渠道');
const costName = source => ({REPORTED:'上游用量',QUOTED_USAGE:'账单用量',INVOICE:'供应商金额',NO_COST:'无费用'}[source] || '待核对');
const usageName=s=>s==='ESTIMATED'?'本地估算':s==='REPORTED'?'上游报告':'—';
screens['/members'] = async (el) => {
  el.innerHTML = `<section class="card">
    <div class="toolbar"><div class="toolbar-left"><h2>用户与额度</h2></div>
      <div class="toolbar-right"><button class="btn" id="reload">刷新</button><input type="search" class="input" id="who" aria-label="搜索用户" placeholder="用户名或编号"><button class="btn btn-primary" id="create">新建用户</button></div></div>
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
      const users=data.filter(u=>!profile.localSimulation||u.username!=="stream_tester");
      rows.innerHTML = users.length ? users.map(u => {
        const avail = u.available;
        const member = u.role==='MEMBER';
        return `<tr>
          <td class="num">${u.id}</td><td>${esc(u.username)}</td><td><span class="tag ${u.role === 'ADMIN' ? 'blue' : ''}">${u.role==='ADMIN'?'管理员':'用户'}</span></td><td>${statusTag(u.status)}</td>
          ${[u.balance,u.reserved,avail].map(n=>'<td class="num">'+(member?money(n):'—')+'</td>').join('')}<td class="muted">${when(u.createdAt)}</td>
          <td><div class="actions">
            <button class="link" data-act="password" data-id="${u.id}" data-name="${esc(u.username)}">设置密码</button>
            ${member?`<button class="link" data-act="grant" data-id="${u.id}" data-name="${esc(u.username)}">加额度</button>
            <button class="link" data-act="ledger" data-id="${u.id}" data-name="${esc(u.username)}">流水</button>
            <button class="link" data-act="newkey" data-id="${u.id}" data-name="${esc(u.username)}">签发密钥</button>
            <button class="link" data-act="keys" data-id="${u.id}" data-name="${esc(u.username)}">密钥列表</button>`:''}
            <button class="link ${u.status === 'ACTIVE' ? 'danger' : ''}" data-act="toggle" ${u.username===profile.username?'hidden':''} data-id="${u.id}" data-status="${u.status}">${u.status === 'ACTIVE' ? '禁用' : '启用'}</button>
          </div></td></tr>`;
      }).join('') : '<tr><td colspan="9" class="empty">暂无用户</td></tr>';
      filter.oninput();
    } catch (e) { rows.innerHTML = `<tr><td colspan="9" class="empty">加载失败：${esc(e.message)}</td></tr>`; }
  };
  $('#reload', el).onclick = load;
  $('#create', el).onclick = () => openModal({
    title: '新建账号',
    body: field('用户名', '<input class="input" name="username" placeholder="3–64 位字母、数字、下划线" required>') + field('角色', '<select class="select" name="role"><option value="MEMBER">用户</option><option value="ADMIN">管理员</option></select>'),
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
  const idempotencyKey = 'grant-'+crypto.randomUUID();
  const path = `/api/admin/wallets/${userId}/grants`;
  const payload = (dlg) => { const f = new FormData(dlg.querySelector('form')); return { amount: f.get('amount'), idempotencyKey, note: f.get('note') || null }; };
  openModal({
    title: `为 ${name} 增加额度`,
    body: field('金额', '<input class="input mono" name="amount" value="10" required>', '最多 12 位整数 + 12 位小数，只能是正数')
      + field('备注', '<input class="input" name="note" placeholder="可选">'),
    submitText: '提交',
    onSubmit: async (dlg) => { const r = await api('POST', path, payload(dlg)); toast(`已加额度，余额 ${money(r.data.balanceAfter)}`); after(); },
  });
}

function receiptLink(x){
  if(x.entryType!=='CHARGE'||!/^charge:[A-Z0-9]{26}$/.test(x.idemKey))return esc(x.idemKey);
  return '<button type="button" class="link mono" data-receipt="'+x.idemKey.slice(7)+'" title="'+x.idemKey+'">查看调用 · …'+x.idemKey.slice(-10)+'</button>';
}

async function ledgerDialog(path, title, key) {
  const dlg = openModal({ title, body: '<div class="table-wrap"><table><thead><tr><th>id</th><th>类型</th><th class="num">金额</th><th>关联记录</th><th>备注</th><th>操作人</th><th>时间</th></tr></thead><tbody id="ledgerRows"><tr><td colspan="7" class="empty">加载中…</td></tr></tbody></table></div><div id="more"></div>' });
  let cursor = null;
  const rows = $('#ledgerRows', dlg), more = $('#more', dlg);
  rows.onclick=e=>{
    const button=e.target.closest('[data-receipt]');
    if(button){dlg.close();requestDialog(button.dataset.receipt);}
  };
  const page = async () => {
    const { data } = await api('GET', path + `?size=20${cursor ? '&cursor=' + cursor : ''}`, undefined, key);
    const html = data.items.map(x => `<tr><td class="num">${x.id}</td><td><span class="tag ${x.entryType === 'GRANT' ? 'success' : x.entryType === 'CHARGE' ? 'blue' : ''}">${esc(x.entryType==='GRANT'?'额度发放':x.entryType==='CHARGE'?'调用扣款':x.entryType==='PAYMENT'?'支付到账':x.entryType==='REFUND'?'退款冲正':x.entryType)}</span></td><td class="num">${money(x.amount)}</td><td class="mono">${receiptLink(x)}</td><td>${esc(x.note ?? '')}</td><td>${x.createdBy ?? '-'}</td><td class="muted">${when(x.createdAt)}</td></tr>`).join('');
    if (cursor === null) rows.innerHTML = html || '<tr><td colspan="7" class="empty">没有流水</td></tr>'; else rows.insertAdjacentHTML('beforeend', html);
    cursor = data.nextCursor;
    more.innerHTML = cursor ? '<button class="btn btn-sm" id="moreBtn" type="button">加载更多（游标分页）</button>' : '';
    if (cursor) $('#moreBtn', dlg).onclick = page;
  };
  try { await page(); } catch (_) { rows.innerHTML = '<tr><td colspan="7" class="empty">加载失败</td></tr>'; }
}

async function keysDialog(userId, name) {
  const dlg = openModal({ title: `${name} 的 API Key`, body: '<div class="table-wrap"><table><thead><tr><th>id</th><th>名字</th><th>密钥提示</th><th>状态</th><th>创建</th><th>有效期至</th><th>最近 API 访问</th><th>SDK 防重策略</th><th>操作</th></tr></thead><tbody id="keyRows"></tbody></table></div>' });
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
    $('#keyRows', dlg).innerHTML = data.length ? data.map(k => `<tr><td class="num">${k.id}</td><td>${esc(k.name)}</td><td class="mono">${esc(k.keyHint)}</td><td>${statusTag(k.status)}</td><td class="muted">${when(k.createdAt)}</td><td class="muted">${k.expiresAt?esc(new Date(k.expiresAt).toLocaleString()):'长期有效'}</td><td class="muted">${when(k.lastUsedAt)}</td><td><button class="link" data-policy="${k.id}" data-next="${!k.requireIdempotency}">${k.requireIdempotency?'必填 · 改可选':'可选 · 改必填'}</button></td><td>${k.status==='ACTIVE'?'<button class="link danger" data-revoke="'+k.id+'">停用</button>':k.status==='EXPIRED'?'已过期':'已停用'}</td></tr>`).join('') : '<tr><td colspan="9" class="empty">暂未签发密钥</td></tr>';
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
screens['/me'] = async (el) => {
  const key = memberAuth();
  el.innerHTML = `<div class="stats" id="walletStats"></div>
  <section class="card"><div class="card-title"><h2>我的流水 </h2><button class="btn btn-sm" id="reload">刷新</button></div>
    <div class="table-wrap"><table><thead><tr><th>id</th><th>类型</th><th class="num">金额</th><th>关联记录</th><th>备注</th><th>时间</th></tr></thead><tbody id="rows"></tbody></table></div><div id="more"></div>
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
      $('#walletStats', el).innerHTML = [['可用', w.data.available, '可直接使用的额度'], ['余额', w.data.balance, '包含已预留的额度'], ['预留中', w.data.reserved, '生成中或待结算的请求']].map(([t, v, f]) => `<div class="stat"><div class="stat-title">${t}</div><div class="stat-value">${money(v)}</div><div class="stat-foot">${f}</div></div>`).join('');
      const { data } = await api('GET', `/api/me/ledger?size=20${cursor ? '&cursor=' + cursor : ''}`, undefined, key);
      const html = data.items.map(x => `<tr><td class="num">${x.id}</td><td><span class="tag ${x.entryType === 'GRANT' ? 'success' : 'blue'}">${esc(x.entryType==='GRANT'?'额度发放':x.entryType==='CHARGE'?'调用扣款':x.entryType==='PAYMENT'?'支付到账':x.entryType==='REFUND'?'退款冲正':x.entryType)}</span></td><td class="num">${money(x.amount)}</td><td class="mono">${receiptLink(x)}</td><td>${esc(x.note ?? '')}</td><td class="muted">${when(x.createdAt)}</td></tr>`).join('');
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
  const kv = [['单号', r.requestId], ['用户', r.username], ['模型', r.model], ['调用结果', resultName(r)], ['计费状态', billingName(r)], ['内部状态', r.state + (r.stateReason ? ` · ${r.stateReason} ${REASONS[r.stateReason] ?? ''}` : '')], ['预留', money(r.hold)], ['实收', money(r.charged) + (r.estimateRule==='STOP_TOTAL'?'（总量按低价）':r.usageSource === 'ESTIMATED' ? '（估算）' : '')], ['价格版本', r.pricingId], ['输入字节 / 输出上限', `${r.inputBytes ?? '-'} / ${r.maxOutputTokens ?? '-'}`], ['幂等键', r.idempotencyKey]];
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
  BALANCE: ['钱包 ↔ 流水', { username: '用户', balance: '余额', ledgerTotal: '流水合计' }],
  RESERVED: ['钱包 ↔ 请求单', { username: '用户', reserved: '预留金额', openHolds: '未完成订单预留' }],
  OVERDRAWN: ['余额与预留', { username: '用户', balance: '余额', reserved: '预留金额' }],
  CHARGE_PER_SUCCESS: ['请求单 → 流水', { requestId: '单号', username: '用户', hold: '预留金额', amount: '扣款流水', chargedUserId: '扣款用户 ID' }],
  SUCCESS_PER_CHARGE: ['流水 → 请求单', { ledgerId: '流水 ID', username: '用户', amount: '金额', idemKey: '幂等键', state: '订单状态' }],
  CHARGE_AMOUNT: ['流水 ↔ 用量 × 价格', { requestId: '单号', username: '用户', usageSource: '用量来源', charged: '实扣', expected: '应扣' }],
  ONE_ANSWER: ['请求单 ↔ 调用记录', { requestId: '单号', username: '用户', usageSource: '用量来源', calls: '调用次数', answered: '成功次数' }],
  STUCK: ['提醒', { requestId: '单号', username: '用户', state: '状态', hold: '预留金额', createdAt: '创建时间' }],
  PAYMENT_LEDGER: ['支付与冲正', {orderId:'订单号',userId:'用户',state:'状态',amount:'金额'}],
  REFUND_PENDING: ['待处理退款', {orderId:'订单号',userId:'用户',state:'状态',amount:'金额',updatedAt:'更新时间'}],
  PLATFORM_PAID: ['上游尝试与平台成本', { provider: '上游', username: '用户', requestId: '关联单号', state: '状态', errorType: '原因', calls: '次数', cost: '平台成本' }],
  UNDER_HELD: ['提醒', { requestId: '单号', username: '用户', hold: '预留金额', actual: '实际花费' }],
};
const MONEY = new Set(['balance', 'ledgerTotal', 'reserved', 'openHolds', 'hold', 'amount', 'charged', 'expected', 'cost', 'actual']);
const checkCell = (name, v) => v == null ? `<span class="muted">${name === 'cost' ? '待核实' : (name==='requestId'||name==='username') ? '多笔汇总' : '没有'}</span>`
  : name === 'requestId' ? `<button class="link mono" data-rid="${esc(v)}">…${esc(v.slice(-8))}</button>`
  : ['createdAt', 'updatedAt'].includes(name) ? when(v) : name === 'state' ? stateTag(v) : MONEY.has(name) ? money(v) : esc(v);
const checkResult = (c) => c.level === 'MUST'
  ? `<span class="tag ${c.ok ? 'success' : 'error'}">${c.ok ? '通过' : '异常'}</span>`
  : `<span class="tag ${c.ok ? '' : 'warning'}">${c.ok ? '通过' : '提醒'}</span>`;

screens['/ops'] = async (el) => {
  const sections = {audit:'账务核对', profit:'毛利与成本', budget:'渠道预算', recovery:'订单恢复'};
  el.innerHTML = `<div class="reconcile">
    <div class="toolbar ops-header">
      <div class="ops-nav" role="group" aria-label="对账与恢复">
        ${Object.entries(sections).map(([key, label]) => `<button type="button" data-section="${key}" aria-pressed="${key==='audit'}" aria-controls="ops-${key}">${label}</button>`).join('')}
      </div>
      <div class="toolbar-right">
        <select class="select" id="who" aria-label="按用户筛选"><option value="">所有用户</option></select>
        <button class="btn btn-primary" id="run">重新核对</button>
      </div>
    </div>
    <section class="card" id="ops-audit">
      <div class="ops-scope"><div><h2>${profile.localSimulation?'本地演示库':'当前数据库'} · 全部时段</h2><p id="auditTime" class="muted"></p></div><a class="btn" id="ordersLink" hidden>查看订单明细</a></div>
      <div id="verdict" role="status" class="verdict">正在核对…</div>
      <div class="ops-counts" id="opsCounts"></div>
      <div class="ops-breakdown" id="orderBreakdown" hidden></div>
      <div class="ops-explain">上方统计包含所选用户的日常与归档记录。下表按规则核对账务，默认只列异常和提醒，不逐笔展示订单。${profile.localSimulation?'其他演示库和独立压测环境的订单不计入本库。':''}</div>
      <div class="toolbar"><h2 id="opsTitle">核对结果</h2>
        <label><input type="checkbox" id="showPassed"> 显示通过项</label>
      </div>
      <div class="table-wrap"><table><thead><tr><th>结果</th><th>检查项目</th><th>核对口径</th></tr></thead><tbody id="rows"></tbody></table></div>
    </section>
    <div id="ops-profit" class="ops-stack" hidden>
      <section class="card"><div class="card-title"><h2>调用毛利</h2><span class="muted">近 24 小时 · 已结束的日常调用 · 明细限最新 50 笔</span></div>
        <div id="margins" aria-live="polite"></div>
        <p class="help">每单合并所有重试成本。缺少任一笔成本时，整单暂不计入毛利。已知成本按供应商账单或用量与采购价计算，不含运维开销。</p>
      </section>
      <details class="card ops-import"><summary>导入上游成本明细</summary>
        <p>按上游尝试号匹配全平台订单，不受用户筛选影响。先预览再确认，只登记平台成本，不改用户钱包。</p>
        <p class="help">请选择不超过 1 MB、1000 条记录的 JSONL。每行包含 attemptId、promptTokens、completionTokens。可提供十进制字符串 amount，否则按当时采购价计算。</p>
        <div class="actions"><input type="file" id="truth" aria-label="选择成本明细"><button class="btn" id="confirmCost" disabled>确认登记成本</button></div>
        <p id="diff" role="status"></p>
      </details>
    </div>
    <section id="ops-budget" class="card" hidden>
      <div class="card-title"><h2>渠道预算与停流监控</h2><span class="muted">全局渠道预算 · 本节点自启动以来的停流统计</span></div>
      <div id="protection" aria-live="polite"></div>
      <p class="help">预算按 UTC 日累计每次尝试的预估成本，与用户余额和实际采购账单分开核对。轮询接管时，请结合通知错误、停流延迟与采购差额排查。</p>
    </section>
    <section id="ops-recovery" class="card" hidden>
      <div class="card-title"><h2>异常订单恢复</h2><button id="recover" class="btn" disabled>扫描过期订单</button></div>
      <p id="recoverStats" role="status"></p>
      <p class="help">扫描针对所有用户的过期订单。对于待核账的停止订单，请前往<a href="#/requests">请求记录</a>，筛选「待核账」，进入单笔详情提交逐笔凭证。</p>
    </section>
  </div>`;
  const page=el;
  el = $('.reconcile', el);
  const verdict = $('#verdict', el), rows = $('#rows', el), btn = $('#run', el);
  const who = $('#who', el), show = $('#showPassed', el), counts = $('#opsCounts', el);
  const title = $('#opsTitle', el);
  const orderLink=$('#ordersLink',el), split=$('#orderBreakdown',el), checked=$('#auditTime',el);
  let checks = [], version = 0, lastRun = 0;
  function orderHref(scope) {
    const query = new URLSearchParams({scope});
    if (who.value) query.set('username',who.selectedOptions[0].dataset.username);
    return '#/requests?' + query;
  }
  function draw() {
    const visible = checks.filter(c => !c.ok || show.checked);
    title.textContent = show.checked ? '全部检查项' : '异常与提醒';
    rows.innerHTML = visible.map(c => {
      const [compares, columns] = CHECKS[c.code] || ['', {}];
      const names = Object.keys(columns);
      const hint = c.code==='PLATFORM_PAID' && !c.ok
        ? '<small class="ops-hint">按上游、状态和原因汇总。成本待核实表示缺少完整凭证，不能据此认定亏损。点击单号查看详情。</small>' : '';
      const detail = c.ok || !c.rows?.length ? '' : `<tr class="detail"><td colspan="3"><div class="table-wrap"><table><thead><tr>${names.map(n => `<th${MONEY.has(n) ? ' class="num"' : ''}>${columns[n]}</th>`).join('')}</tr></thead>
        <tbody>${c.rows.map(row => `<tr>${names.map(n => `<td${MONEY.has(n) ? ' class="num"' : ''}>${checkCell(n, row[n])}</td>`).join('')}</tr>`).join('')}</tbody></table></div>${c.more ? '<div class="muted">仅展示前 100 条</div>' : ''}</td></tr>`;
      return `<tr><td>${checkResult(c)}</td><td>${esc(c.title)}${hint}</td><td class="muted">${compares}</td></tr>${detail}`;
    }).join('') || '<tr><td class="empty" colspan="3">暂无异常或提醒，可勾选「显示通过项」查看核对口径。</td></tr>';
  }
  show.onchange = draw;
  const run = async () => {
    if (!page.isConnected) return;
    lastRun=Date.now();
    const current = ++version;
    const active=()=>current===version && page.isConnected;
    orderLink.hidden=split.hidden=true;
    checked.textContent='';
    checks=[];
    const user = who.value;
    btn.disabled = who.disabled = show.disabled = true;
    rows.innerHTML = counts.innerHTML = '';
    verdict.className = 'verdict';
    verdict.textContent = '正在核对…';
    loadMargins(el, user, active);
    loadProtection(el, active);
    try {
      const {data:r} = await api('GET', '/api/admin/reconciliation' + (user ? '?userId=' + encodeURIComponent(user) : ''));
      if (current !== version) return;
      const rank = c => c.ok ? 2 : c.level === 'MUST' ? 0 : 1;
      checks = r.checks.slice().sort((a,b) => rank(a)-rank(b));
      const wrong = checks.filter(c => rank(c) === 0).length;
      const notices = checks.filter(c => rank(c) === 1).length;
      const t = r.totals;
      checked.textContent='最近核对 '+new Date(r.checkedAt).toLocaleString('zh-CN',{hour12:false})+' · 本地时间';
      orderLink.href=orderHref('all');
      orderLink.textContent='查看 '+t.requests+' 笔订单 →';
      orderLink.hidden=false;
      if (t.archivedRequests!=null) {
        split.innerHTML=`<span>订单构成</span>
          <a href="${esc(orderHref('normal'))}">日常调用 ${esc(t.requests-t.archivedRequests)} 笔</a>
          <a href="${esc(orderHref('archive'))}">归档记录 ${esc(t.archivedRequests)} 笔</a>`;
        split.hidden=false;
      }
      verdict.className = 'verdict ' + (r.ok ? 'ok' : 'err');
      verdict.innerHTML = `<b>${r.ok ? '账务核对通过' : '账务核对异常'}</b>
        <span>${checks.length-wrong-notices} 项通过 · ${wrong} 项异常 · ${notices} 项提醒${t.tooOldToCheckCalls ? ` · ${esc(t.tooOldToCheckCalls)} 笔历史订单仅核对金额` : ''}</span>`;
      counts.innerHTML = [['钱包',t.wallets],['订单',t.requests],['账务流水',t.ledgerEntries],['上游调用',t.upstreamCalls]]
        .map(([name, num]) => `<div>${name}<strong>${esc(num)}</strong></div>`).join('');
      draw();
      show.disabled = false;
    } catch (e) {
      if (current !== version) return;
      verdict.className = 'verdict err';
      verdict.textContent = '核对失败 · ' + e.message;
    } finally {
      if (current === version) btn.disabled = who.disabled = false;
    }
  };
  btn.onclick = who.onchange = run;
  el.onclick = e => {
    const b = e.target.closest('button[data-rid]');
    if (b) requestDialog(b.dataset.rid);
    const tab = e.target.closest('button[data-section]');
    if (!tab) return;
    const active = tab.dataset.section;
    el.querySelectorAll('[data-section]').forEach(item => {
      item.setAttribute('aria-pressed', String(item === tab));
      $('#ops-' + item.dataset.section, el).hidden = item !== tab;
    });
    who.hidden = active === 'budget' || active === 'recovery';
    btn.hidden = active === 'recovery';
    btn.textContent = active === 'audit' ? '重新核对' : '刷新';
  };
  // No background scans. Verify the session before refreshing a returning tab.
  page.refreshAudit=()=>{
    if(!btn.disabled && !$('#ops-audit',el).hidden && Date.now()-lastRun>5000)run();
  };
  bindOperations(el,run);
  run();
  try {
    const {data:users} = await api('GET', '/api/admin/users?includeFixtures=true');
    if (!page.isConnected) return;
    who.insertAdjacentHTML('beforeend', users.map(u => `<option value="${esc(u.id)}" data-username="${esc(u.username)}">${esc(u.username)}${profile.localSimulation&&u.username==='stream_tester'?' · 测试':''}</option>`).join(''));
  } catch (_) { toast('暂时无法读取用户列表，当前核对所有用户', true); }
};
