'use strict';

// The ledger and the activity list share the exact same owner-scoped receipt.
const usageTime=s=>s?new Date(s.replace(' ','T')+'Z').toLocaleString('zh-CN',{hour12:false}):'—';
const usageCharge=r=>r.charged!=null?money(r.charged):r.state==='FAILED'?'0':'—';
const usageUnit=r=>awaitingUsage(r)?'等待上游用量':stopNotes(r)?meterName(r.estimateRule):
  r.source!=='ESTIMATED'?usageName(r.source):r.billedOutput==null?'历史估算':meterName(r.estimateRule);
const usageTokens=r=>r.estimateRule==='STOP_TOTAL'?'总量 '+r.totalOnlyTokens:(r.inputTokens??'—')+' / '+(r.outputTokens??'—');

function viewReply(rid,stopping=false,closed=false){
  consoleSession.rememberStream(profile.username,{rid,stopping,closed});
  location.hash='#/playground';
}

async function memberReceipt(rid){
  const page=location.hash;
  let r;
  try{r=(await api('GET','/api/me/requests/'+encodeURIComponent(rid))).data;}catch(_){return;}
  if(location.hash!==page)return;
  const totalOnly=r.estimateRule==='STOP_TOTAL';
  const legacy=r.source==='ESTIMATED'&&r.billedOutput==null&&!totalOnly;
  const paid=r.charged!=null&&r.state==='SUCCEEDED';
  const discounted=paid&&r.cachedTokens>0&&r.cachedPrice!=null&&Number(r.cachedPrice)<Number(r.inputPrice);
  const formula=discounted
    ?`(${r.inputTokens-r.cachedTokens} × ${money(r.inputPrice)} + ${r.cachedTokens} × ${money(r.cachedPrice)} + ${r.outputTokens} × ${money(r.outputPrice)}) ÷ 1,000,000`
    :paid&&totalOnly&&r.totalOnlyTokens!=null&&r.inputPrice!=null&&r.outputPrice!=null
    ?r.totalOnlyTokens+' × '+money(Math.min(Number(r.inputPrice),Number(r.outputPrice)).toFixed(6))+' ÷ 1,000,000'
    :paid&&[r.inputTokens,r.outputTokens,r.inputPrice,r.outputPrice].every(x=>x!=null)
    ?`(${r.inputTokens} × ${money(r.inputPrice)} + ${r.outputTokens} × ${money(r.outputPrice)}) ÷ 1,000,000`:'';
  const fields=[['单号',r.rid],['模型',r.model],['调用密钥',r.keyName],['调用方式',r.stream?'流式':'非流式'],
    ['创建时间',usageTime(r.created)],['总耗时',r.ms==null?'—':duration(r.ms)],
    ['调用状态',isStopping(r)?'停止中':REASONS[r.reason??r.stateReason]??r.reason??r.stateReason??resultName(r)],['本单预留',money(r.holdAmount)],
    ...(awaitingUsage(r)&&settleTime(r)?[['核账截止（本地时间）',settleTime(r)]]:[]),
    ['计费依据',usageUnit(r)],[totalOnly?'计费总量':'计费输入 / 输出',usageTokens(r)],
    ...(r.cachedTokens!=null?[['上游输入缓存命中',r.cachedTokens+' token'+(discounted?' · 每百万 '+money(r.cachedPrice):' · 按普通输入单价')]]:[]),
    ...(r.delivered!=null?[['交付估算',r.delivered+' token']]:[]),
    ...(r.inputPrice!=null?[['每百万输入 / 输出',money(r.inputPrice)+' / '+money(r.outputPrice)]]:[]),
    ...(formula?[['按下单时售价计算',formula]]:[])];
  const notes=[];
  if(isStopping(r))notes.push('停止中。'+tailNotice);
  if(isStopping(r))notes.push(stopRule);
  if(paid&&!legacy&&stopNotes(r))notes.push(stopNotes(r));
  if(r.testRun)notes.push('归档记录记录，已保留原始账单。');
  if(legacy)notes.push('该单按当时的估算规则结算。当前版本对上游异常中断和超时免收，旧单未被重新计费。');
  else if(r.state==='FAILED'&&r.charged==null)notes.push('已释放本单预留，没有扣款流水。');
  else if(paid)notes.push('实收以本单扣款流水为准，最多扣除本单预留金额。');
  else if(awaitingUsage(r))notes.push('暂时保留本单额度，尚未扣款。到期未核实则按文本估算。回复已保存，重放不重复计费。');
  else if(r.state==='IN_FLIGHT'||r.state==='RESERVED')notes.push('还在处理中，预留只会暂时减少可用额度。');
  else notes.push('订单状态与流水不一致，请凭单号联系管理员核对。');
  openModal({title:'调用详情',body:`<div class="usage-receipt">${resultTag(r)} <span>${esc(billingName(r))}</span><strong>实收 ${usageCharge(r)}</strong></div>
    <dl class="kv">${fields.map(([k,v])=>'<dt>'+k+'</dt><dd>'+esc(v??'—')+'</dd>').join('')}</dl>
    <div class="note">${esc(notes.join(' '))}</div>`,extraButtons:[{text:'复制单号',onClick:async()=>{
      try{await navigator.clipboard.writeText(r.rid);toast('单号已复制');}catch(_){toast('请手动复制单号',true);}
    }},...(r.stream?[{text:'查看回复',onClick:dlg=>{dlg.close();viewReply(r.rid,isStopping(r),!canContinue(r));}}]:[])]});
}

function downloadUsage(rows,admin){
  const header=['请求号',...(admin?['用户']:[]),'创建时间 UTC','模型','密钥名称','调用方式','来源','调用结果','计费状态','结束原因','用量来源','计费输入','计费输出','仅总量（未拆分）','核账截止 UTC','预留','实际扣款','总耗时 ms'];
  const body=rows.map(r=>[r.rid,...(admin?[r.username]:[]),r.created,r.model,r.keyName,r.stream?'流式':'非流式',r.testRun?'归档记录':'日常调用',
    resultName(r),billingName(r),REASONS[r.reason??r.stateReason]??r.reason??r.stateReason,usageUnit(r),r.inputTokens,r.outputTokens,r.totalOnlyTokens,r.settleBy,money(r.holdAmount),usageCharge(r),r.ms]);
  // Keep untrusted names as text even when a spreadsheet interprets a quoted cell as a formula.
  const cell=value=>{
    const s=String(value??'').replace(/[\r\n\t]/g,' ');
    return '"'+(/^\s*[=+@\-]/.test(s)?"'":'')+s.replaceAll('"','""')+'"';
  };
  const csv=[header,...body].map(row=>row.map(cell).join(',')).join('\r\n');
  const url=URL.createObjectURL(new Blob(['\uFEFF',csv],{type:'text/csv;charset=utf-8'}));
  const a=document.createElement('a');
  a.href=url;a.download='TokenHub-'+(admin?'requests':'usage')+'-'+Date.now()+'.csv';
  a.click();setTimeout(()=>URL.revokeObjectURL(url),10000);
}

async function usageScreen(el,admin){
  const endpoint=admin?'/api/admin/usage':'/api/me/usage';
  const labels=['时间', '模型 / 单号','调用结果','计费状态','用量来源','计费输入 / 输出','实收',...(admin?['用户','上游次数']:[]),'详情'];
  el.innerHTML=`<div id="usageView">
    <div class="usage-heading"><div><h2>${admin?'请求记录':'我的调用'}</h2><span class="muted">按本地时间显示，统计覆盖所有匹配记录</span>
      ${admin?'':'<p class="muted">控制台流式回复保存 24 小时。可在其他设备登录本账号，继续接收或查看已保存的回复。</p>'}</div>
      <div class="actions"><button class="btn" id="reload">刷新</button><button class="btn" disabled id="exportCsv">导出 CSV</button>${admin?'':'<a class="btn btn-primary" href="#/playground">发起调用</a>'}</div>
    </div>
    <div class="stats" id="usageStats" aria-live="polite"></div>
    <section class="card usage-card">
      <form id="usageFilters" class="usage-filters">
        <input id="filter" name="q" class="input" type="search" maxlength="128" aria-label="搜索调用" placeholder="单号、模型、密钥名称或状态">
        <select class="select" name="scope" aria-label="记录来源"><option value="all" ${admin?'selected':''}>全部记录</option><option value="normal" ${admin?'':'selected'}>日常调用</option><option value="archive">归档记录</option></select>
        <select class="select" name="billing" aria-label="计费状态"><option value="">全部计费状态</option><option>已结算</option><option>未扣款</option><option>待结算</option><option>待核账</option><option>需核对</option></select>
        <select class="select" name="source" aria-label="用量来源"><option value="">全部用量来源</option><option value="REPORTED">上游报告</option><option value="ESTIMATED">估算（含仅总量）</option></select>
        <button type="button" class="btn" id="advanced" aria-expanded="false" aria-controls="usageMore">更多筛选</button>
        <button type="reset" class="link">重置</button>
        <div id="usageMore" hidden>
          <label>模型名<input class="input" name="model" maxlength="128" placeholder="精确匹配"></label>
          <label>密钥名称<input class="input" name="key" maxlength="64" placeholder="精确匹配"></label>
          ${admin?'<label>用户账号<input class="input" name="username" maxlength="128" placeholder="精确匹配"></label><label>订单状态<select class="select" name="state" id="state"><option value="">全部状态</option><option>RESERVED</option><option>IN_FLIGHT</option><option>SUCCEEDED</option><option>FAILED</option></select></label>':''}
          <label>调用方式<select class="select" name="mode"><option value="">全部方式</option><option value="stream">流式</option><option value="once">非流式</option></select></label>
          <label>起始日<input class="input" type="date" name="from"></label>
          <label>结束日（含）<input class="input" type="date" name="until"></label>
        </div>
      </form>
      ${admin?'<form id="lookup" class="actions"><input class="input mono" name="rid" placeholder="完整单号" aria-label="按单号查找" pattern="[a-zA-Z0-9]{26}" required><button class="btn">查单</button></form>':''}
      <div class="note" id="historyNotice" hidden></div>
      <div class="table-wrap"><table class="usage-table"><thead><tr>${labels.map(l=>'<th>'+l+'</th>').join('')}</tr></thead><tbody id="${admin?'rows':'activity'}"></tbody></table></div>
      <div class="toolbar"><span class="muted" aria-live="polite" id="historyCount"></span><button class="btn btn-sm" id="moreBtn" hidden>加载更多</button></div>
    </section></div>`;
  const panel=$('#usageView',el), filters=$('#usageFilters',panel), tbody=$('tbody',panel);
  const notice=$('#historyNotice',panel), more=$('#moreBtn',panel), download=$('#exportCsv',panel);
  const count=$('#historyCount',panel), stats=$('#usageStats',panel);
  let revision=0, timer, next=null, matched=0;
  if(admin && location.hash.startsWith('#/requests?')){
    const params=new URLSearchParams(location.hash.slice(location.hash.indexOf('?')+1));
    const scope=params.get('scope'), user=params.get('username');
    if(['normal','all','archive'].includes(scope))filters.elements.scope.value=scope;
    if(user && user.length<=128){
      filters.elements.username.value=user;
      $('#usageMore',panel).hidden=false;
      $('#advanced',panel).setAttribute('aria-expanded','true');
      $('#advanced',panel).textContent='收起筛选';
    }
  }
  function query(){
    const q=new URLSearchParams();
    for(const [k,v] of new FormData(filters)){
      if(!v.trim())continue;
      if(k==='from'||k==='until'){
        const date=new Date(v+'T00:00:00');
        if(k==='until')date.setDate(date.getDate()+1);
        q.set(k,date.toISOString());
      }else q.set(k,v.trim());
    }
    return q;
  }
  function row(r){
    const badge=r.testRun?'<span class="tag">归档记录</span>':'';
    const cells=[esc(usageTime(r.created))+'<small>'+esc(r.stream?'流式':'非流式')+(r.ms==null?'':' · '+duration(r.ms))+'</small>',
      '<b>'+esc(r.model)+'</b> '+badge+'<small class="mono" title="'+esc(r.rid)+'">'+esc(r.rid)+'</small>',
      resultTag(r),billingName(r)+(awaitingUsage(r)&&settleTime(r)?'<small>截止 '+esc(settleTime(r))+'</small>':''),
      r.estimateRule==='STOP_TOTAL'?'上游总量<small>按较低单价计费</small>':usageName(r.source)+(r.source==='ESTIMATED'||stopNotes(r)?'<small>'+esc(usageUnit(r))+'</small>':''),
      esc(usageTokens(r)),'<b class="mono">'+usageCharge(r)+'</b>',
      ...(admin?[esc(r.username),r.attempts]:[]),
      '<button class="link" data-rid="'+esc(r.rid)+'" aria-label="查看 '+esc(r.rid)+'">查看</button>'+
      (!admin&&r.stream?'<button class="link" data-reply="'+esc(r.rid)+'" data-stopping="'+isStopping(r)+'" data-closed="'+!canContinue(r)+'">'+(canContinue(r)?'继续接收':'查看回复')+'</button>':'')];
    return '<tr>'+cells.map((c,i)=>'<td data-label="'+labels[i]+'">'+c+'</td>').join('')+'</tr>';
  }
  function display(s){
    stats.innerHTML=[['调用次数',s.total,s.archived?'含归档记录 '+s.archived+' 次':'当前筛选范围'],['累计实收',money(s.charged),'已结算 '+s.settled+' 笔'],
        ['计费 Token',Number(s.inputTokens)+Number(s.outputTokens)+Number(s.totalOnlyTokens||0),'输入 '+s.inputTokens+' · 输出 '+s.outputTokens+(Number(s.totalOnlyTokens)?' · 未拆分 '+s.totalOnlyTokens:'')],
        ['未扣款',s.free,'待结算 '+s.pending+(Number(s.awaitingUsage)?'（含待核账 '+s.awaitingUsage+'）':'')+' · 估算 '+s.estimated]]
      .map(([label,note,sub])=>`<div class="stat"><span class="stat-title">${label}</span><strong class="stat-value">${note}</strong><small class="stat-foot">${sub}</small></div>`).join('');
    notice.hidden=!s.archived;
    notice.textContent='含 '+s.archived+' 笔归档记录。'+(profile.localSimulation?'测试账号与旧演示模型的调用也会归档。':'')+'选择「日常调用」可隐藏归档记录。';
  }
  const blank=msg=>'<tr><td class="empty" colspan="'+labels.length+'">'+msg+'</td></tr>';
  async function load(append=false){
    clearTimeout(timer);
    const rev=++revision, q=query();
    if(append&&next)q.set('cursor',next);
    if(!append){next=null;matched=0;more.hidden=true;}
    download.disabled=true;more.disabled=true;
    count.textContent='正在查询…';
    try{
      const {data}=await api('GET',endpoint+'?'+q);
      if(rev!==revision||!panel.isConnected)return;
      display(data.summary);
      if(!append)tbody.replaceChildren();
      tbody.insertAdjacentHTML('beforeend',data.items.map(row).join(''));
      matched+=data.items.length;
      if(!matched){
        const filtered=q.size>1||q.get('scope')!=='all';
        tbody.innerHTML=blank(filtered?'没有符合条件的记录，试试重置筛选。':admin?'尚无调用记录。':'还没有发起过调用。<a href="#/playground">去调用台</a>');
      }
      count.textContent='已显示 '+matched+' / '+data.summary.total+' 条';
      next=data.nextCursor;more.hidden=!next;more.disabled=false;
      download.disabled=!matched||data.summary.total>1000;
      if(data.summary.total>1000)count.textContent+=' · 导出上限 1000 条，请缩小范围';
    }catch(e){
      if(rev!==revision||!panel.isConnected)return;
      if(!append){stats.replaceChildren();notice.hidden=true;tbody.innerHTML=blank(esc(e.message||'查询失败'));}
      more.disabled=false;
      count.textContent='查询失败，请检查筛选条件后重试';
    }
  }
  filters.onsubmit=e=>{e.preventDefault();load();};
  filters.oninput=e=>{
    clearTimeout(timer);revision++;download.disabled=true;more.disabled=true;
    timer=setTimeout(()=>{if(panel.isConnected)load();},e.target.type==='search'||e.target.type==='text'?210:0);
  };
  filters.onreset=()=>{
    if(admin && location.hash.startsWith('#/requests?'))history.replaceState(null,'','#/requests');
    queueMicrotask(()=>load());
  };
  $('#advanced',panel).onclick=e=>{
    const area=$('#usageMore',panel);
    area.hidden=!area.hidden;e.currentTarget.setAttribute('aria-expanded',String(!area.hidden));
    e.currentTarget.textContent=area.hidden?'更多筛选':'收起筛选';
  };
  if(admin)$('#lookup',panel).onsubmit=e=>{e.preventDefault();requestDialog(e.target.elements.rid.value.toUpperCase());};
  $('#reload',panel).onclick=()=>load();
  more.onclick=()=>load(true);
  tbody.onclick=e=>{
    const replay=e.target.closest('[data-reply]');
    if(replay&&!admin){viewReply(replay.dataset.reply,replay.dataset.stopping==='true',replay.dataset.closed==='true');return;}
    const button=e.target.closest('[data-rid]');
    if(button)(admin?requestDialog:memberReceipt)(button.dataset.rid);
  };
  download.onclick=async()=>{
    const rev=revision,q=query();q.set('export','true');download.disabled=true;
    try{
      const {data}=await api('GET',endpoint+'?'+q);
      if(rev===revision&&panel.isConnected)downloadUsage(data.items,admin);
    }catch(_){ /* api displays the error */ }
    finally{if(rev===revision)download.disabled=false;}
  };
  await load();
}
screens['/history']=el=>usageScreen(el,false);
screens['/requests']=el=>usageScreen(el,true);
