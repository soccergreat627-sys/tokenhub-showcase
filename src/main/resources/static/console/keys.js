'use strict';
// The member session identifies the owner. Only the administration workflow sends a user ID.
function newKeyDialog(userId,name,after){
  const next=new Date(Date.now()+60000);
  const minimum=new Date(next.getTime()-next.getTimezoneOffset()*60000).toISOString().slice(0,16);
  const endpoint=userId?'/api/admin/users/'+userId+'/keys':'/api/me/keys';
  openModal({
    title:userId?'为 '+name+' 签发密钥':'创建 API Key',
    body:`<label class="field">密钥名称<input class="input" name="name" placeholder="例如，个人项目" autocomplete="off" required maxlength="64"></label>
      <label class="field">有效期至（本地时间）<input class="input" name="expiresAt" type="datetime-local" min="${minimum}"><small class="muted">留空长期有效。最早可选本地时间 ${minimum.replace("T"," ")}。</small></label>
      <details><summary>外部程序调用防重（可选）</summary>
        <label class="policy"><input type="checkbox" name="requireIdempotency"> 拒绝未携带 Idempotency-Key 的调用</label>
        <small class="muted">只用网页无需勾选，调用台自动生成幂等键。外部程序接入时，每次新调用用新键，同一请求重试沿用原键。重复提交会返回 409。</small></details>
      <div id="keyError" role="alert" hidden></div>`,
    submitText:userId?'签发密钥':'创建密钥',
    onSubmit:async dlg=>{
      const form=$('#modalForm',dlg),params=new FormData(form);
      const label=params.get('name')?.trim(),expires=params.get('expiresAt');
      const err=$('#keyError',dlg);
      if(!err)return true;
      function fail(msg){err.textContent=msg;err.hidden=false;return true;}
      if(!label)return fail('请填写密钥名称。');
      if(expires&&!(new Date(expires)>new Date()))return fail('到期时间已过，请重新选择未来的时间，或留空。');
      const close=$('#modalFoot button',dlg);
      // An accidental Escape during creation must not lose the only copy.
      const lock=e=>e.preventDefault();
      dlg.addEventListener('cancel',lock);
      close.disabled=true;
      try{
        const {data}=await api('POST',endpoint,{name:label,expiresAt:expires?new Date(expires).toISOString():null,requireIdempotency:params.has('requireIdempotency')});
        if(!dlg.open||!err.isConnected)return true;
        $('#modalTitle').textContent='密钥已创建';
        $('#modalBody').innerHTML=`<p>请立即妥善保存。关闭后无法再次查看完整密钥。</p>
          <div class="secret" id="plain"></div><button type="button" class="btn" id="copyKey">${icon('copy')}复制密钥</button>`;
        $('#plain').textContent=data.key;
        $('#copyKey').onclick=async e=>{
          const btn=e.currentTarget;
          try{await navigator.clipboard.writeText($('#plain',dlg).textContent);btn.textContent='已复制';}
          catch(_){btn.textContent='请选中上方密钥手动复制';}
        };
        form.onsubmit=e=>e.preventDefault();
        $('button[type=submit]',dlg).remove();
        close.textContent='我已保存';
        close.focus();
        after?.();
      }catch(error){return fail(error.data?.code==='KEY_LIMIT_REACHED'?'已有 20 把有效密钥，请先停用不再使用的密钥。':error.message);}
      finally{close.disabled=false;dlg.removeEventListener('cancel',lock);}
      return true;
    }
  });
}
screens['/keys']=async el=>{
  el.innerHTML=`<div class="section-head"><div><h1>API Key 管理</h1><p>为不同应用分配独立密钥，所有密钥共用你的钱包额度。</p></div>
    <button class="btn btn-primary" id="createKey" disabled>${icon('plus')}创建 API Key</button></div>
    <section class="card"><div class="toolbar"><div class="toolbar-left"><h2>我的密钥</h2><span class="muted" id="keyCount"></span></div>
      <div class="toolbar-right"><select aria-label="密钥状态" id="keyScope" class="select"><option value="">全部状态</option><option value="ACTIVE">启用中</option><option value="EXPIRED">已过期</option><option value="DISABLED">已停用</option></select>
      <button class="btn" id="reload">刷新</button></div></div>
      <div class="table-wrap"><table class="key-table"><thead><tr><th>名称与标识</th><th>状态</th><th>创建时间</th><th>最近 API 访问</th><th>有效期至</th><th>操作</th></tr></thead><tbody id="myKeys"></tbody></table></div>
      <div class="strict-note">密钥仅在创建时完整显示。停用后，使用该密钥的应用将无法发起新调用。</div></section>
    <a class="doc-link" href="#/docs">${icon('/docs')}查看 API 接入指南 <span>→</span></a>`;
  const rows=$('#myKeys',el),create=$('#createKey',el),scope=$('#keyScope',el);
  const dt=s=>s?new Date(s).toLocaleString('zh-CN',{hour12:false,year:'numeric',month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit'}):'尚未使用';
  let keys=[],version=0;
  function draw(){
    rows.innerHTML=keys.filter(k=>!scope.value||k.status===scope.value).map(k=>`<tr>
      <td><strong>${esc(k.name)}</strong><small class="mono">${esc(k.keyHint)}</small>${k.requireIdempotency?'<small>外部程序须传幂等键</small>':''}</td>
      <td>${statusTag(k.status)}</td><td>${dt(k.createdAt)}</td><td>${dt(k.lastUsedAt)}</td>
      <td>${k.expiresAt?dt(k.expiresAt):'长期有效'}</td>
      <td>${k.status==='ACTIVE'?' <button class="link danger" data-revoke="'+k.id+'">停用</button>':'—'}</td></tr>`).join('')||
      '<tr><td class="empty" colspan="6">'+(keys.length?'没有符合条件的密钥':'尚未创建密钥，创建后即可开始调用。')+'</td></tr>';
  }
  async function reload(){
    if(!el.isConnected)return;
    const step=++version;
    try{
      const {data}=await api('GET','/api/me/keys');
      if(!el.isConnected||version!==step)return;
      keys=data;
      const n=keys.filter(k=>k.status==='ACTIVE').length;
      $('#keyCount',el).textContent=n+' / 20 把有效';
      create.disabled=n>=20;
      draw();
    }catch(e){if(step===version)rows.innerHTML='<tr><td colspan="6" class="empty">暂时无法获取密钥，请刷新。</td></tr>';}
  }
  scope.onchange=draw;
  $('#reload',el).onclick=reload;
  create.onclick=()=>newKeyDialog(null,null,()=>{scope.value='';reload();});
  rows.onclick=e=>{
    const btn=e.target.closest('[data-revoke]');
    const k=btn&&keys.find(k=>String(k.id)===btn.dataset.revoke);
    if(!k)return;
    openModal({title:'确认停用密钥？',body:`<p>${esc(k.name)} · ${esc(k.keyHint)}</p><p>这个操作无法撤销。请先将相关应用切换至其他密钥。</p>`,
      submitText:'确认停用',onSubmit:async()=>{await api('DELETE','/api/me/keys/'+k.id);toast('密钥已停用');await reload();}});
  };
  await reload();
};