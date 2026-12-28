'use strict';
let packTimer;
function passwordDialog(id, name) {
  openModal({title:'设置登录密码 · '+name,
    body:field('新密码','<input name="password" class="input" type="password" minlength="12" maxlength="120" autocomplete="new-password" required>','至少 12 位。保存后该账号原有登录会话失效。'),
    onSubmit:async dlg=>{
      await api('PUT','/api/admin/users/'+id+'/password',{password:$('input',dlg).value});
      toast('密码已更新');
    }});
}

screens['/campaigns'] = async el => {
  el.innerHTML=`<section class="card"><div class="card-title"><h2>发布限时额度包</h2><button class="btn" id="reload">刷新</button></div>
    <form id="launch"><div class="form-grid">
    ${field('活动名称','<input class="input" name="title" maxlength="60" required placeholder="例：周末模型体验">')}
    ${[['每份钱包额度','credit',5,'0.000001',999999],['发放份数','stock',50,1,100000],['多久后开抢（秒）','delaySeconds',0,0,604800],['持续时间（秒）','durationSeconds',3600,1,604800]].map(([label,name,value,min,max])=>field(label,`<input class="input" type="number" name="${name}" value="${value}" min="${min}" max="${max}" step="${name==='credit'?min:1}" required>`)).join('')}
    </div><button class="btn btn-primary">发布活动</button> <span class="muted">每人限领一次，按钱包额度发放。</span></form></section>
    <section class="card"><div class="card-title"><h2>库存与到账核对</h2><span class="muted">最近 100 场</span></div><div id="audit"></div></section>`;
  const load=async()=>{
    const {data}=await api('GET','/api/admin/packs');
    $('#audit',el).innerHTML=data.length?`<div class="table-wrap"><table><thead><tr><th>活动</th><th>总量</th><th>剩余</th><th>已抢</th><th>待发</th><th>已重试 / 最长等待</th><th>到账</th><th>核对</th></tr></thead><tbody>${data.map(s=>{
      const ok=!Number(s.badLedger)&&!Number(s.inventoryMismatch)&&s.stock===s.remaining+s.claimed&&s.pending+s.credited===s.claimed;
      return `<tr><td>${esc(s.title)}</td><td>${s.stock}</td><td>${s.remaining}</td><td>${s.claimed}</td><td>${s.pending}</td><td>${s.retrying??0} / ${s.oldestPendingSeconds??0} 秒</td><td>${s.credited}</td><td><span class="tag ${ok?'success':'error'}">${ok?'一致':'需检查'}</span></td></tr>`;
    }).join('')}</tbody></table></div>`:'<p class="empty">暂无活动</p>';
  };
  $('#reload').onclick=()=>load().catch(()=>{});
  $('#launch').onsubmit=async e=>{
    e.preventDefault();
    const btn=$('button',e.target); btn.disabled=true;
    const sale=Object.fromEntries(new FormData(e.target));
    for(const k in sale) if(k!=='title') sale[k]=Number(sale[k]);
    try { await api('POST','/api/admin/packs',sale); toast('活动已发布');e.target.reset();await load(); }
    catch(_){} finally {btn.disabled=false;}
  };
  await load();
};

screens['/packs'] = async el => {
  const key=memberAuth();
  el.innerHTML=`<div class="welcome"><div><small>MEMBER &nbsp; / &nbsp; REWARDS</small><h1>限时额度包</h1><p>每场限领一份，到账后可用于任意已开通模型。</p></div><a href="#/me">查看钱包 ↗</a></div>
    <section class="card"><div class="card-title"><h2>活动与我的订单</h2><button class="btn" id="reload">刷新</button></div><div class="packgrid" id="sales"></div></section>`;
  const list=$('#sales',el);
  const load=async()=>{
    clearTimeout(packTimer);
    const {data}=await api('GET','/api/me/packs',undefined,key);
    if(!list.isConnected)return;
    let refresh=false;
    list.innerHTML=data.map(s=>{
      let state=s.orderId?(s.credited?'已到账':'等待发放'):s.endsIn<=0?'已结束':s.startsIn>0?'尚未开始':!s.remaining?'已抢完':'立即领取';
      if(state==='等待发放'||state==='尚未开始'||state==='立即领取')refresh=true;
      const left=Math.ceil((s.startsIn>0?s.startsIn:s.endsIn)/1000);
      return `<article class="reward"><h2>${esc(s.title)}</h2><strong>${money(s.credit)}</strong> 额度
        <progress max="${s.stock}" value="${s.remaining}"></progress>
        <div class="split"><span>剩余 ${s.remaining} / ${s.stock}</span><span>${left>0?left+' 秒后'+(s.startsIn>0?'开抢':'结束'):'已结束'}</span></div>
        <button class="btn btn-primary" data-sale="${s.id}" ${state==='立即领取'?'':'disabled'}>${state}</button>
        ${s.orderId?'<div class="muted mono">订单 '+esc(s.orderId)+'</div>':''}</article>`;
    }).join('')||'<div class="empty">还没有活动</div>';
    if(refresh)packTimer=setTimeout(()=>load().catch(()=>{}),3000);
  };
  $('#reload').onclick=()=>load().catch(()=>{});
  list.onclick=async e=>{
    const b=e.target.closest('[data-sale]');if(!b)return;
    b.disabled=true;
    try{await api('POST','/api/me/packs/'+b.dataset.sale+'/claim',{},key);toast('已抢到，正在发放');}
    catch(_){} finally {await load().catch(()=>{});}
  };
  await load();
};

async function loadMargins(el,who) {
  const view=$('#margins',el);
  view.textContent='正在核对收入与各次上游成本…';
  try {
    const {data:d}=await api('GET','/api/admin/margins'+(who?'?userId='+encodeURIComponent(who):''));
    if(!view.isConnected||$('#who',el).value!==who)return;
    const stats=[['用户实收',money(d.revenue),d.orders+' 笔已结束'],['已知采购成本',money(d.knownCost),d.missingAttempts+' 次尝试待核价'],
      ['可核算毛利',money(d.comparableMargin),d.losses+' 笔毛亏损'],['待核对订单',d.pending,'未计入毛利']];
    view.innerHTML=`<div class="stats">${stats.map(([k,v,f])=>`<div class="stat"><div class="stat-title">${k}</div><div class="stat-value">${esc(v)}</div><div class="stat-foot">${esc(f)}</div></div>`).join('')}</div>
      <div class="toolbar"><label><input type="checkbox" id="exceptions"> 只看待核对和亏损订单</label></div>
      <div class="table-wrap" style="max-height:360px"><table><thead><tr><th>模型 / 详情</th><th>上游尝试</th><th>核算依据</th><th class="num">实收</th><th class="num">已知成本</th><th class="num">毛利</th></tr></thead><tbody id="profitRows"></tbody></table></div>`;
    const draw=()=>{
      const rows=d.items.filter(i=>!$('#exceptions',el).checked||i.margin==null||i.margin.startsWith('-'));
      $('#profitRows',el).innerHTML=rows.map(i=>{
        const basis=[i.missing?'待核价 '+i.missing:'',i.invoices?'供应商金额 '+i.invoices:'',i.quotes?'账单用量 '+i.quotes:'',i.reports?'上游用量 '+i.reports:''].filter(Boolean).join(' · ');
        return `<tr><td>${esc(i.model)}<br><button class="link mono" data-rid="${esc(i.rid)}">…${esc(i.rid.slice(-10))}</button></td>
        <td>${i.calls}</td><td>${esc(basis||'无计费尝试')}</td><td class="num">${money(i.revenue)}</td><td class="num">${i.missing===i.calls&&i.calls?'—':money(i.knownCost)}</td>
        <td class="num">${i.margin==null?'<span class="tag warning">待核对</span>':'<span class="tag '+(i.margin.startsWith('-')?'error':'success')+'">'+money(i.margin)+'</span>'}</td></tr>`;
      }).join('')||'<tr><td colspan="6" class="empty">没有符合条件的订单</td></tr>';
    };
    $('#exceptions',el).onchange=draw;
    draw();
  } catch(error){view.textContent='毛利暂不可用 · '+error.message;}
}

// Only the supplier's final per-request receipt can populate this form.
// Bind the attempt and upstream model to the selected order, never to typed IDs.
function stopUsageDialog(order,attempt) {
  const usageField=(name,label)=>'<label class="field">'+label+'<input class="input mono" required autocomplete="off" inputmode="numeric" pattern="[0-9]{1,10}" name="'+name+'"></label>';
  openModal({
    title:'核实停止订单的逐笔用量',
    body:'<p class="note">仅填写对应供应商请求的最终明细。请勿使用分钟汇总、流式中间值或推算数据。核实后，系统会据此结算用户钱包。</p>'+
      '<dl class="kv"><dt>成员</dt><dd>'+esc(order.username)+'</dd><dt>平台单号</dt><dd>'+esc(order.requestId)+'</dd>'+
      '<dt>上游尝试号</dt><dd>'+esc(attempt.attemptId)+'</dd><dt>供应商模型</dt><dd>'+esc(attempt.upstreamModel)+'</dd>'+
      '<dt>本单预留上限</dt><dd>'+esc(money(order.hold))+'</dd></dl>'+
      '<label class="field">供应商响应 ID<input class="input mono" name="providerResponseId" required maxlength="128" autocomplete="off" placeholder="从供应商明细复制完整响应 ID"></label>'+
      '<div class="form-grid">'+usageField('promptTokens','输入 Token')+usageField('completionTokens','输出 Token')+'</div>'+
      '<label class="field">实际采购金额（元）<input class="input mono" required inputmode="decimal" name="amount" autocomplete="off" pattern="[0-9]{1,12}([.][0-9]{1,12})?" placeholder="最多 12 位小数"></label>'+
      '<div class="help">采购金额用于记录成本。用户按下单时售价结算，最多收取预留额度。</div>'+
      '<div role="alert" id="evidenceError" class="note err" hidden></div>',
    submitText:'核对并提交',
    onSubmit:async dlg=>{
      const data=new FormData($('#modalForm',dlg)), error=$('#evidenceError',dlg);
      const payload={attemptId:attempt.attemptId,model:attempt.upstreamModel,
        providerResponseId:data.get('providerResponseId').trim(),amount:data.get('amount'),
        promptTokens:Number(data.get('promptTokens')),completionTokens:Number(data.get('completionTokens'))};
      error.hidden=true;
      if(!payload.providerResponseId||payload.completionTokens<1||payload.completionTokens>order.maxOutputTokens||payload.promptTokens>order.inputBytes||[payload.promptTokens,payload.completionTokens].some(n=>!Number.isInteger(n)||n<0||n>2147483647)){
        error.hidden=false;
        error.textContent='请填写完整响应 ID 和有效用量。输出必须为正整数，输入和输出均不可超出本单上限。';
        return true;
      }
      if(!confirm('确认已核对供应商的逐笔明细？\n成员 '+order.username+'，单号 '+order.requestId+
        '\n输入 '+payload.promptTokens+'，输出 '+payload.completionTokens+'，采购金额 '+payload.amount+' 元。'+
        '\n提交后系统会按上述用量结算该成员的钱包。'))return true;
      try{
        const {data:result}=await api('POST','/api/admin/reconciliation/stop-usage',payload);
        if(!result?.accepted&&!result?.replayed)throw Error('未确认受理，请查看最新订单状态');
        toast(result.replayed?'此凭证已提交，无需重复登记。':'逐笔凭证已受理，后台将核账。稍后刷新请求记录查看结果。');
        return false;
      }catch(e){
        error.hidden=false;
        error.textContent='提交未确认，请刷新订单后核对。'+e.message;
        return true;
      }
    }
  });
}

function bindOperations(el) {
  const status=$('#recoverStats',el);
  const check=async run=>{
    const {data:d}=await api(run?'POST':'GET','/api/admin/recovery'+(run?'/run':''));
    status.textContent=(d.enabled?'自动扫描已启用':'自动扫描已关闭')+' · 累计恢复 '+d.recovered+' 笔，释放 '+d.released+' 笔，结算 '+d.charged+' 笔（含估算 '+d.estimated+' 笔）';
    $('#recover',el).disabled=!d.enabled;
  };
  $('#recover',el).onclick=()=>check(true).then(()=>$('#run',el).click()).catch(()=>{});
  check(false).catch(()=>{});
  let preview=null;
  const confirmCost=$('#confirmCost',el);
  confirmCost.onclick=async()=>{
    if(!preview)return;
    confirmCost.disabled=true;
    $('#truth',el).disabled=true;
    try{
      const {data:d}=await api('POST','/api/admin/reconciliation/provider-costs/confirm',preview);
      $('#diff',el).textContent='已登记 '+d.recorded+' 条，重复跳过 '+d.replayed+' 条。用户钱包未改变。';
      preview=null;
      $('#run',el).click();
    }catch(error){$('#diff',el).textContent='登记失败 · '+error.message;}
    finally{$('#truth',el).disabled=false;confirmCost.disabled=!preview;}
  };
  $('#truth',el).onchange=async e=>{
    preview=null;
    confirmCost.disabled=true;
    const target=$('#diff',el);
    try{
      const file=e.target.files[0]; if(!file)return;
      if(file.size>1000000)throw Error('请选择不超过 1 MB 的 JSONL');
      const entries=(await file.text()).trim().split(/\r?\n/).map(line=>{
        const {attemptId,promptTokens,completionTokens,amount}=JSON.parse(line);
        if(![promptTokens,completionTokens].every(n=>Number.isInteger(n)&&n>=0&&n<=2147483647))throw Error('输入与输出用量必须是非负整数，最大值为 2147483647');
        if(amount!=null&&(typeof amount!=='string'||!/^\d{1,12}(?:\.\d{1,12})?$/.test(amount)))throw Error('amount 请使用非负十进制字符串，整数和小数各不超过 12 位');
        return {attemptId,promptTokens,completionTokens,amount};
      });
      const {data:d}=await api('POST','/api/admin/reconciliation/provider-costs',{entries});
      if(e.target.files[0]!==file)return;
      target.textContent='匹配 '+d.matched+' 次，未匹配 '+d.unmatched.length+' 次，用量不同或未知 '+d.usageDifferences.length+' 次。成本 '+money(d.pricedCost)+'，无法核价 '+d.unpriced+' 次，历史无快照 '+d.legacy+' 次。'+[...d.unmatched,...d.usageDifferences].slice(0,8).join(' · ');
      if(!d.unmatched.length&&!d.unpriced&&d.matched){
        preview={entries};
        confirmCost.disabled=false;
      }
    }catch(error){target.textContent=error.message;}
  };
}

const menuIcons=[
  "M3 3h7v7H3z M14 3h7v7h-7z M3 14h7v7H3z M14 14h7v7h-7z",
  "M14 9a4 4 0 1 1-8 0 4 4 0 1 1 8 0M3 21v-1a7 5 0 0 1 14 0v1M19 8v6m-3-3h6",
  "M12 2 2 7l10 5 10-5z M2 12l10 5 10-5 M2 17l10 5 10-5",
  "M5 3h14v18H5zM9 8h6M9 12h6M9 16h3",
  "M2 12h5l3-9 4 18 3-9h5",
  "M4 5h16v16H4z M4 10h16 M9 3v4m6-4v4",
  "M3 3l18 9-18 9 4-9z M7 12h14",
  "M3 12a9 9 0 1 0 3-6L3 9m0-5v5h5m4-2v6l4 2",
  "M20 6H4v15h16zM20 11h-6v5h6M4 6l14-4v4",
  "M3 8h18v4H3zM5 12v9h14v-9M12 21V8C1 8 8-4 12 8c4-12 11 0 0 0",
  "M14 14a6 6 0 1 0-4-4l-7 7v4h4v-3h3z M16 8h.1",
  "M13 3h7v18h-7M3 12h12m-5-5 5 5-5 5"
];
document.querySelectorAll('.menu-item').forEach((link,i)=>{
  link.insertAdjacentHTML('afterbegin','<svg aria-hidden="true" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linejoin="round" stroke-linecap="round"><path d="'+menuIcons[i]+'"/></svg>');
});
const shell=$('.layout'),checking=$('#checking');
let validating=false;
async function verifyAccount() {
  if(!consoleSession.token()){consoleSession.signOut(false);return;}
  if(validating)return;
  validating=true;
  try {
    const data=await consoleSession.profile();
    if(!data?.username || !['ADMIN','MEMBER'].includes(data.role))throw new Error('无效会话');
    const boot=!profile||profile.username!==data.username||profile.role!==data.role;
    profile=data;
    checking.hidden=true;
    shell.hidden=false;
    if(boot)await route();
  }catch(e){
    if(e.status===401){consoleSession.signOut();return;}
    detachPlayground?.();
    profile=null;
    shell.hidden=true;
    clearTimeout(packTimer);
    $('#modal').close();
    checking.hidden=false;
    checking.innerHTML='暂时无法验证登录状态。 <button class="btn">重试</button>';
    $('button',checking).onclick=verifyAccount;
  }finally{validating=false;}
}
$('#logout').onclick=async()=>{
  try{await consoleSession.logout();}
  catch(_){toast('暂时无法注销会话，请重试',true);}
};
window.addEventListener('pageshow',e=>{if(e.persisted){profile=null;verifyAccount();}});
window.addEventListener('online',()=>{if(!profile)verifyAccount();});
document.addEventListener('visibilitychange',()=>{if(!document.hidden)verifyAccount();});
setInterval(()=>{if(!document.hidden)verifyAccount();},30000);
verifyAccount();

async function loadProtection(el) {
  const v=$('#protection',el);
  v.textContent='读取网关与预算…';
  try {
    const {data:d}=await api('GET','/api/admin/procurement');
    if(!v.isConnected)return;
    const stats=[['同机停止',d.localStops,'本机收到停止请求'],['通知停止',d.notifiedStops,'跨节点 Redis 通知'],
      ['轮询停止',d.polledStops,'数据库查询中断'],['过载拒绝',d.overloaded,'进入计费前拦截']];
    const errors=d.notificationErrors+d.sweepErrors;
    const risk=d.glmRisk;
    const riskView=d.enabled&&risk?'<details class="note"><summary>智谱流式风险额度 · UTC 当日</summary>'+
      '<p>渠道上限 '+esc(money(risk.providerCap))+' · 每位成员 '+esc(money(risk.userCap))+'，同账号的所有密钥共用。主动停止后若账单待核，后续流式输出上限为 '+esc(risk.stopMaxOutput)+' Token。</p>'+
      '<p>在途和待核订单按预估采购上限占用，不从用户钱包额外扣款。正常结算的占用在下次准入时回收，采购总预算不返还。</p>'+
      risk.providers.map(p=>'<p>渠道 '+esc(p.providerId)+' · 占用快照 '+esc(money(p.occupied))+' / '+esc(money(p.cap))+'</p>').join('')+'</details>':'';
    const summary=d.enabled?'单次预算上限 '+money(d.perAttempt)+' · 每渠道每日上限 '+money(d.dailyPerProvider):'本机未启用采购限额';
    v.innerHTML='<div class="stats">'+stats.map(([k,n,f])=>'<div class="stat"><div class="stat-title">'+k+'</div><div class="stat-value">'+esc(n)+'</div><div class="stat-foot">'+f+'</div></div>').join('')+'</div>'+
      '<p><span class="tag '+(errors?'warning':'success')+'">通知错误 '+esc(d.notificationErrors)+' · 查库错误 '+esc(d.sweepErrors)+'</span> '+esc(summary)+'</p>'+
      riskView+(d.days.length?'<div class="table-wrap"><table><thead><tr><th>渠道 ID</th><th>预算日</th><th>已承诺</th><th>剩余额度</th></tr></thead><tbody>'+
      d.days.map(x=>'<tr><td>'+esc(x.providerId)+'</td><td>'+esc(x.budgetDay)+'</td><td>'+esc(money(x.committed))+'</td><td>'+esc(money(x.available))+'</td></tr>').join('')+
      '</tbody></table></div>':'');
  }catch(e){v.textContent='保护状态暂不可用，请检查管理权限与网关版本。'}
}
