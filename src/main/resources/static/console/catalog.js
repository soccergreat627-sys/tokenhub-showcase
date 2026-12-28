'use strict';

screens['/models']=async el=>{
  const local=profile.localSimulation;
  const label=p=>p?.localSimulation?p.name.replace(/ · 本机模拟$/,''):p?.name;
  let providers=[],models=[],revision=0;
  el.innerHTML=`<div class="section-head"><div><h1>模型与渠道</h1>
    <p>${local?'当前环境使用本地响应，所列价格仅用于核对本机额度。':'管理供应商连接、模型路由与对外价格。'}</p></div>
    <div class="actions"><button class="btn" id="reloadModels">刷新</button><button class="btn btn-primary" id="newProvider">${local?'接入说明':icon('plus')+'接入渠道'}</button></div></div>
    <section><div class="provider-grid" id="providerRows"></div></section>
    <section class="card"><div class="toolbar"><div class="toolbar-left"><h2>模型目录</h2><span class="muted" id="modelCount"></span></div>
      <div class="toolbar-right"><input class="input" id="find" type="search" placeholder="搜索模型" aria-label="搜索模型">
      <button class="btn" id="newModel">${icon('plus')}新建模型</button></div></div>
      <div id="modelRows"></div></section>`;
  const action=(act,x,txt,extra='')=>`<button type="button" class="link" data-act="${act}" data-id="${x.id}" data-status="${esc(x.status)}" ${extra}>${txt}</button>`;
  function draw(){
    const q=$('#find',el).value.trim().toLowerCase();
    $('#modelCount',el).textContent=models.filter(x=>x.available).length+' / '+models.length+' 个可用';
    $('#modelRows',el).innerHTML=models.filter(x=>x.name.toLowerCase().includes(q)).map(x=>{
      const p=x.pricing;
      return `<article class="model-item">
        <div class="model-line"><div><strong class="mono">${esc(x.name)}</strong>
          <span class="tag ${x.available?'success':'warning'}">${x.status!=='ACTIVE'?'已下架':!p?'待定价':!x.available?'无可用路由':x.supportsStreaming?'支持流式':'仅非流式'}</span></div>
          <div class="actions">${action('price',x,'定价')}${action('route',x,'添加路由')}${action('model-state',x,x.status==='ACTIVE'?'下架':'上架')}</div>
        </div>
        <div class="model-facts"><span>最大输出 <b>${x.maxOutputTokens}</b> Token</span>
        <span>输入 / 输出售价 <b>${p?money(p.inputPerMillion)+' / '+money(p.outputPerMillion):'—'}</b> 每百万 Token</span></div>
        <details><summary>路由配置 · ${x.availableRouteCount} / ${x.routes.length} 可用</summary>
          ${x.routes.map(r=>`<div class="route-detail"><span>${esc(label(providers.find(p=>p.id===r.providerId))||r.providerName)} → ${esc(r.upstreamModel)}</span>
          <span>优先级 ${r.priority}</span>${procurementLabel(p,r)}
          <span>${r.providerStatus!=='ACTIVE'?'渠道已停用':r.status!=='ACTIVE'?'路由已停用':r.supportsStreaming?'支持流式':'仅非流式'}</span>
          ${action('route-state',x,r.status==='ACTIVE'?'停用路由':'启用路由','data-route-id="'+r.id+'"')}</div>`).join('')||'<p>添加路由后，用户可使用已定价的模型。</p>'}
        </details></article>`;
    }).join('')||'<p class="empty">没有匹配的模型</p>';
  }
  async function load(){
    const seq=++revision;
    const [p,m]=await Promise.all([api('GET','/api/admin/providers'),api('GET','/api/admin/models')]);
    if(!el.isConnected||revision!==seq)return;
    providers=p.data;models=m.data;
    $('#providerRows',el).innerHTML=providers.map(x=>{
      const routed=models.filter(m=>m.routes.some(r=>r.providerId===x.id));
      const v=findVendor(x.baseUrl)||(x.localSimulation?vendors.find(v=>v.name===label(x)):null);
      return `<article class="card channel"><div class="channel-name">${emblem(v)}<b>${esc(label(x))}</b>${statusTag(x.status)}</div>
        <span class="channel-url">${x.localSimulation?esc(v?.id||'本机环境'):esc(x.baseUrl)}</span>
        <div class="channel-status">${routed.length} 个关联模型 · ${x.coolingSeconds>0?'冷却 '+x.coolingSeconds+' 秒':cancelName(x.cancellationMode)}</div>
        <div class="actions">${action('policy',x,'流式策略')}${x.localSimulation?'':action('rotate',x,'更新凭据')}${action('provider',x,x.status==='ACTIVE'?'停用':'启用')}</div></article>`;
    }).join('')||'<section class="card">尚未接入渠道</section>';
    draw();
  }
  $('#find',el).oninput=draw;
  $('#reloadModels',el).onclick=()=>load().catch(()=>{});
  $('#newProvider',el).onclick=()=>{
    if(local)return openModal({title:'接入真实供应商',body:`<p>此环境连接本机服务，不接收厂商密钥。请在独立的 production 环境中完成接入。</p>
      <p>配置允许访问的供应商域名，创建渠道并录入凭据，再设置模型、路由和价格。接入步骤见项目文档 docs/PROVIDERS.md。</p>
      ${vendors.map(v=>`<div class="vendor-ref"><b>${v.name} · ${v.id}</b><small>${v.url}</small></div>`).join('')}`});
    const dlg=openModal({title:'接入渠道',
      body:field('供应商',`<select class="select" name="vendor">${vendors.map((v,i)=>`<option value="${i}">${v.name}</option>`).join('')}<option value="other">其他兼容厂商</option></select>`)+
        field('渠道名称','<input required class="input" name="name" maxlength="64">')+
        field('API 基础地址','<input type="url" name="baseUrl" class="input" required maxlength="255" pattern="https://.+" placeholder="https://…">','请核对地址与当前账号所属地域，并在网关中允许该域名。')+
        field('厂商凭据','<input type="password" name="apiKey" class="input" required autocomplete="off" maxlength="255">','加密保存，列表不会显示明文。'),
      submitText:'保存渠道',onSubmit:async dlg=>{
        const f=new FormData($('form',dlg));
        await api('POST','/api/admin/providers',{name:f.get('name').trim(),baseUrl:f.get('baseUrl').trim(),apiKey:f.get('apiKey').trim()});
        toast('渠道已保存');await load();
      }});
    const vendor=$('[name=vendor]',dlg);
    vendor.onchange=()=>{
      const v=vendors[vendor.value];
      $('[name=name]',dlg).value=v?.name||'';
      $('[name=baseUrl]',dlg).value=v?.url||'';
      $('[name=apiKey]',dlg).value='';
    };
    vendor.onchange();
  };
  $('#newModel',el).onclick=()=>openModal({title:'新建模型',
    body:field('调用名称','<input class="input" name="name" required maxlength="64" placeholder="例如 qwen-flash">','用户请求中的模型 ID。')+
      field('最大输出 Token 数','<input type="number" name="maxOutputTokens" class="input" min="1" value="1024" required>'),
    onSubmit:async dlg=>{
      const f=new FormData($('form',dlg));
      await api('POST','/api/admin/models',{name:f.get('name').trim(),maxOutputTokens:Number(f.get('maxOutputTokens'))});
      toast('模型已创建，请添加路由并定价');$('#find',el).value='';await load();
    }});
  el.onclick=async e=>{
    const btn=e.target.closest('[data-act]');if(!btn)return;
    const {id,act,status,routeId}=btn.dataset;
    const m=models.find(m=>String(m.id)===id),p=providers.find(p=>String(p.id)===id);
    if(['provider','model-state','route-state'].includes(act)){
      const on=(routeId?m.routes.find(r=>String(r.id)===routeId)?.status:status)==='ACTIVE';
      const noun=act==='provider'?'渠道':routeId?'路由':'模型';
      const endpoint=act==='provider'?'providers/'+id:'models/'+id+(routeId?'/routes/'+routeId:'');
      if(!confirm('确认'+(on?'停用':'启用')+'此'+noun+'？将影响后续请求。'))return;
      btn.disabled=true;
      try{await api('PATCH','/api/admin/'+endpoint+'/status',{status:on?'DISABLED':'ACTIVE'});await load();toast(noun+'状态已更新');}
      catch(_){btn.disabled=false;}
      return;
    }
    if(act==='policy')return openModal({title:'流式策略 · '+label(p),
      body:field('停止生成时的处理方式',`<select class="select" name="mode">${[['DISCONNECT','关闭上游连接'],['UNSUPPORTED','关闭流式调用'],['UNVERIFIED','尝试关闭，等待渠道确认']].map(([k,t])=>`<option value="${k}" ${p.cancellationMode===k?'selected':''}>${t}</option>`).join('')}</select>`,
        '停止后仍可能产生尾段费用。系统优先使用已确认用量，超时后按结算规则估算。'),
      onSubmit:async dlg=>{
        await api('PATCH','/api/admin/providers/'+id+'/stream-policy',{cancellationMode:$('[name=mode]',dlg).value,inputMeter:p.inputMeter});
        toast('流式策略已更新');await load();
      }});
    if(act==='rotate')return openModal({title:'更新凭据 · '+p.name,body:field('新凭据','<input type="password" class="input" maxlength="255" required autocomplete="off">','保存后，新请求将使用更新后的凭据。'),
      onSubmit:async dlg=>{await api('PUT','/api/admin/providers/'+id+'/secret',{apiKey:$('input',dlg).value.trim()});toast('凭据已更新');await load();}});
    if(act==='route'){
      const options=providers.filter(p=>!m.routes.some(r=>r.providerId===p.id));
      if(!options.length){toast('所有现有渠道均已关联，请先接入其他渠道。');return;}
      openModal({title:'添加路由 · '+m.name,
        body:field('供应商渠道',`<select class="select" name="providerId">${options.map(p=>`<option value="${p.id}">${esc(label(p))}</option>`).join('')}</select>`)+
          field('厂商模型 ID',`<input class="input mono" name="target" maxlength="64" value="${esc(m.name)}" required>`)+
          field('优先级','<input type="number" name="priority" class="input" value="10" required>','数值越小，优先级越高。')+
          field('输入 / 输出采购价（每百万 Token）','<div class="form-grid"><input class="input" name="ic" aria-label="输入采购价" placeholder="输入采购价" required><input class="input" name="oc" aria-label="输出采购价" placeholder="输出采购价" required></div>','请按合同价填写，两项最多保留 6 位小数。'),
        onSubmit:async dlg=>{
          const f=new FormData($('form',dlg));
          await api('POST','/api/admin/models/'+id+'/routes',{providerId:Number(f.get('providerId')),upstreamModel:f.get('target').trim(),priority:Number(f.get('priority')),costInputPerMillion:f.get('ic').trim(),costOutputPerMillion:f.get('oc').trim()});
          toast('路由已添加');await load();
        }});
    }
    if(act==='price')openModal({title:'定价 · '+m.name,
      body:['input','output'].map((k,i)=>field((i?'输出':'输入')+'售价（每百万 Token）',`<input class="input" name="${k}" value="${esc(m.pricing?.[k+'PerMillion']||'')}" required>`)).join('')+
        '<p class="muted">最多保留 6 位小数。新价格只影响后续调用。</p>',
      submitText:'确认定价',onSubmit:async dlg=>{
        const f=new FormData($('form',dlg));
        await api('POST','/api/admin/models/'+id+'/pricing',{inputPerMillion:f.get('input').trim(),outputPerMillion:f.get('output').trim()});
        toast('新价格已生效');await load();
      }});
  };
  await load();
};