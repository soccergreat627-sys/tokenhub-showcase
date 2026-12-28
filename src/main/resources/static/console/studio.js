'use strict';
screens['/playground'] = async el => {
  const key=memberAuth(),owner=profile.username;
  const prompts=[['spark','解释概念','解释一下什么是 SSE'],['code','编写代码','用 Java 实现二分查找'],['write','灵感创作','写一首关于春天的短诗']];
  el.innerHTML=`<section class="studio">
    <div class="studio-tools">
      <label class="model-select"><span id="modelMark"></span><span id="modelFace">选择模型</span>${icon('down')}
        <select id="model" aria-label="模型"></select></label>
      <div class="tool-credit"><a href="#/me" title="查看我的钱包">${icon('/me')}<span>可用额度</span><b id="walletStats">—</b></a></div>
      <button class="btn" id="fresh" title="清空本页展示，已结算记录仍可在我的调用中查看">${icon('plus')}新调用</button>
    </div>
    <div class="gateway-grid"><div class="studio-body">
      <div id="intro">
        <svg class="orbit" viewBox="0 0 240 108" fill="none" aria-hidden="true">
          <defs>
            <linearGradient id="layer" x1="0" y1="0" x2="1" y2="1"><stop stop-color="#75e6ff"/><stop offset=".44" stop-color="#2d98ff"/><stop offset="1" stop-color="#3455eb"/></linearGradient>
            <linearGradient id="edge"><stop stop-color="#67beff"/><stop offset=".52" stop-color="#356df6"/><stop offset="1" stop-color="#2937c0"/></linearGradient>
            <path id="tile" d="M83 29q-8-5 0-10L112 4q8-4 16 0l29 15q8 5 0 10l-29 15q-8 4-16 0Z"/>
            <g id="tier"><path d="M79 24v7q0 3 4 5l29 15q8 4 16 0l29-15q4-2 4-5v-7l-41 18Z" fill="url(#edge)"/><use href="#tile" fill="url(#layer)" stroke="#ecf7ff"/></g>
          </defs>
          <ellipse cx="120" cy="68" rx="102" ry="29" stroke="#dce7ff" stroke-dasharray="3 5"/>
          <ellipse cx="120" cy="68" rx="72" ry="23" stroke="#d1dfff"/>
          <circle cx="53" cy="60" r="3" fill="#71a9ff"/><circle cx="199" cy="86" r="2" fill="#437fff"/>
          <path d="M177 20v13m-6.5-6.5h13M58 33v8m-4-4h8" stroke="#659dfb" stroke-width="2" stroke-linecap="round"/>
          <use href="#tier" y="42"/><use href="#tier" y="25"/><use href="#tier" y="8"/>
          <path d="m103 32 17-9 17 9-17 9Z" stroke="#fff" stroke-width="3" stroke-linejoin="round"/>
        </svg>
        <h1>验证一次 API 调用</h1>
        <p id="introText">选择模型并发送消息，查看请求如何转发和结算。</p>
      </div>
      <div id="result" hidden>
        <div id="question" hidden></div>
        <div class="reply-title"><span id="answerMark"></span><b id="answerLabel"></b>
          <span id="savedReply" hidden>历史回复 · <span id="replyModel"></span></span>
          <span id="rStatus" role="status"></span>
          <button id="copyAnswer" class="bare" aria-label="复制回复" title="复制回复">${icon('copy')}</button>
        </div>
        <div class="answer" id="rText"></div><div id="rEnd" hidden></div>
        <div id="receipt" role="status"></div>
        <div class="reply-links"><details id="metrics"><summary>调用详情</summary><dl class="kv">
          <dt>请求编号</dt><dd id="rRid"></dd><dt class="only-stream">首段耗时</dt><dd class="only-stream" id="rFirst"></dd>
          <dt class="only-stream">接收耗时</dt><dd class="only-stream" id="rTotal"></dd>
          <dt>用量</dt><dd id="rUsage"></dd></dl></details>
          <button class="link" id="reconnect" hidden>重新连接</button>
          <a href="#/history">我的调用</a></div>
      </div>
      <div id="composerArea">
        <div id="callNotice" class="note" role="status" hidden></div>
        <div class="composer">
          <textarea id="msg" rows="2" spellcheck="false" aria-label="消息" placeholder="输入问题，Enter 发送，Shift + Enter 换行"></textarea>
          <div class="compose-tools">
            <label class="stream-toggle"><input id="stream" type="checkbox" role="switch" checked class="switch">流式输出</label>
            <button id="settings" class="bare" aria-haspopup="dialog" title="选择调用密钥">${icon('settings')}调用密钥</button>
            <label class="max-field" title="max_tokens">输出上限 <input type="number" min="1" step="1" id="maxTokens" value="256" required aria-label="最大输出 Token 数"><span id="maxHint" hidden></span></label>
            <span id="timing"></span>
            <button id="send" class="btn btn-primary" disabled>发送</button>
          </div>
        </div>
        <div id="examples">${prompts.map(([sym,label,text],i)=>`<button class="suggest" data-prompt="${i}" title="${text}">${icon(sym)}${label}</button>`).join('')}</div>
        <div class="studio-foot"><span>${profile.localSimulation?'本机模拟回复，不会调用真实厂商':'每次发送均为独立请求'}</span><span>·</span><button class="link" id="rules">计费与断线说明</button></div>
      </div>
    </div>
    <aside id="trace" aria-label="请求追踪"></aside></div>
    <dialog class="modal" id="parameters"><form method="dialog" id="paramForm">
      <h3>选择调用密钥</h3><div class="modal-body">
        <label class="field">调用密钥<select id="callKey" class="select"></select></label>
        <a href="#/keys">管理 API Key →</a>
      </div>
      <div class="modal-foot"><button class="btn" type="button" id="reloadModels">刷新配置</button><button class="btn btn-primary">完成</button></div>
    </form></dialog>
  </section>`;
  const btn=$('#send',el),timing=$('#timing',el),result=$('#result',el),wallet=$('#walletStats',el),streamRows=el.querySelectorAll('.only-stream');
  const reconnect=$('#reconnect',el),savedReply=$('#savedReply',el),replyModel=$('#replyModel',el);
  const [rStatus,rRid,rFirst,rTotal,rUsage,rText,rEnd]=['#rStatus','#rRid','#rFirst','#rTotal','#rUsage','#rText','#rEnd'].map(s=>$(s,el));
  const studio=$('.studio',el),msg=$('#msg',el),model=$('#model',el),stream=$('#stream',el),callKey=$('#callKey',el);
  const limit=$('#maxTokens',el),notice=$('#callNotice',el),settings=$('#parameters',el);
  let preferredStream=true,running=null,catalogueReady=false,sending=false,changedAt=-1000;
  const trace=createTrace(el,()=>running);
  function updateActions(){
    const busy=!!running||sending;
    btn.disabled=running?running.stopping:!catalogueReady||sending||!msg.value.trim();
    const text=running?(running.finishing?'接收中':running.stopping?'停止中':'停止'):sending?'等待中':'发送';
    btn.innerHTML=icon(running?'stop':'up')+text;
    btn.classList.toggle('btn-primary',!running);
    btn.classList.toggle('btn-danger',!!running);
    for(const field of [model,limit,$('#settings',el),$('#fresh',el)])field.disabled=busy;
    stream.disabled=busy||!model.value||model.selectedOptions[0]?.dataset.streaming==='false';
  }
  function formatReply(){
    // Format only complete fenced code blocks. Never render model output as HTML.
    if(rText.querySelector('.muted'))return;
    const source=rText.textContent;
    const blocks=Array.from(source.matchAll(/^\x60\x60\x60[\w+.-]*[ \t]*\r?\n([\s\S]*?)^\x60\x60\x60[ \t]*$/gm));
    if(!blocks.length)return;
    const parts=document.createDocumentFragment();
    let from=0;
    for(const match of blocks){
      parts.append(source.slice(from,match.index));
      const pre=document.createElement('pre');
      pre.textContent=match[1].trimEnd();
      parts.appendChild(pre);
      from=match.index+match[0].length;
    }
    parts.append(source.slice(from));
    rText.replaceChildren(parts);
  }
  function displayAnswer(prompt,id){
    studio.classList.add('has-answer');
    result.hidden=false;
    $('#question',el).hidden=!prompt;
    $('#question',el).textContent=prompt||'';
    $('#answerLabel',el).textContent=id||'TokenHub';
    $('#answerMark',el).innerHTML=emblem(findVendor(id));
    $('#metrics',el).open=false;
    rText.textContent='';
    timing.textContent='';
    savedReply.hidden=!!prompt;
    result.scrollTop=0;
  }
  function updateSelection(){
    const selected=model.selectedOptions[0],v=findVendor(model.value);
    $('#modelFace',el).textContent=v?v.name+' · '+v.label:model.value||'暂无可用模型';
    $('#modelMark',el).innerHTML=emblem(v);
    const max=Number(selected?.dataset.limit)||1;
    limit.max=max;limit.title='max_tokens · 最高 '+max+' Token';
    if(Number(limit.value)>max)limit.value=max;
    $('#maxHint',el).textContent='当前模型上限 '+max+'。调用前将按设置的上限预留额度。';
    stream.checked=preferredStream&&selected?.dataset.streaming==='true';
    catalogueReady=!!model.value&&!!callKey.value;
    notice.hidden=false;
    if(!callKey.value)notice.innerHTML='还没有有效密钥。<a href="#/keys">创建 API Key</a> 后即可调用。';
    else if(!model.value)notice.textContent='暂无可用模型，请联系管理员。';
    else if(selected.dataset.streaming!=='true')notice.textContent='此模型只支持一次性返回。';
    else notice.hidden=true;
    updateActions();
  }
  async function loadModels(){
    catalogueReady=false;
    updateActions();
    try{
      const [k,m]=await Promise.all([api('GET','/api/me/keys'),api('GET','/api/me/models')]);
      if(!el.isConnected)return;
      const prev=callKey.value,old=model.value;
      const keys=k.data.filter(x=>x.status==='ACTIVE');
      callKey.replaceChildren(...keys.map(x=>new Option(x.name+' · '+x.keyHint,x.id)));
      if(keys.some(x=>String(x.id)===prev))callKey.value=prev;
      if(!keys.length)callKey.add(new Option('暂无可用密钥',''));
      const list=m.data.data;
      model.replaceChildren(...list.map(x=>{
        const v=findVendor(x.id),o=new Option((v?v.name+' · ':'')+x.id,x.id);
        o.dataset.limit=String(x.maxOutputTokens);
        o.dataset.streaming=String(x.supportsStreaming);
        return o;
      }));
      if(list.some(x=>x.id===old))model.value=old;
      if(!list.length)model.add(new Option('暂无可用模型',''));
      updateSelection();
    }catch(_){
      notice.hidden=false;
      notice.textContent='配置加载失败，请在参数设置中刷新。';
    }
  }
  model.onchange=callKey.onchange=updateSelection;
  stream.onchange=()=>{preferredStream=stream.checked;};
  $('#settings',el).onclick=()=>settings.showModal();
  $('#reloadModels',el).onclick=loadModels;
  $('#fresh',el).onclick=()=>{
    consoleSession.forgetStream();
    clearTimeout(timer);attempt++;
    trace.reset();
    studio.classList.remove('has-answer');
    result.hidden=true;
    msg.value='';msg.oninput();msg.focus();timing.textContent='';
  };
  $('#rules',el).onclick=()=>openModal({title:'计费与断线说明',body:`<p>每次发送都是独立请求，只提交输入框中的内容。请求开始时预留额度，结束后按用量结算并释放剩余预留。</p><p>断网或关闭页面不会主动停止生成。流式回复会自动续传，也可在 24 小时内从「我的调用」找回，补读不重复计费。</p><p>点击停止后可能收到尾段。${stopRule}上游异常断流或超时免收。</p>`});
  $('#copyAnswer',el).onclick=async()=>{
    if(!rText.textContent)return;
    try{await navigator.clipboard.writeText(rText.textContent);toast('回复已复制');}
    catch(_){toast('请选中回复手动复制',true);}
  };
  $('#examples',el).onclick=e=>{
    const b=e.target.closest('[data-prompt]');
    if(!b)return;
    msg.value=prompts[Number(b.dataset.prompt)][2];msg.oninput();msg.focus();
  };
  msg.oninput=()=>{msg.style.height='auto';msg.style.height=Math.min(160,msg.scrollHeight)+'px';updateActions();};
  msg.onkeydown=e=>{
    if(e.key!=='Enter'||e.shiftKey||e.isComposing||e.keyCode===229)return;
    e.preventDefault();
    if(!running&&!sending)btn.click();
  };
  const receipt = $('#receipt',el);
  let walletVersion=0, attempt=0, timer;
  const drawWallet = (data,version) => {
    if(!wallet.isConnected || version!==walletVersion)return;
    wallet.textContent=money(data.available);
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
          drawWallet(d,version);trace.bill(d);
          if(!savedReply.hidden){replyModel.textContent=d.model||'';$('#answerMark',el).innerHTML=emblem(findVendor(d.model));}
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
        if(!pending){
          // Stay at the receipt only when the reader was already at the end.
          if(result.scrollHeight-result.scrollTop-result.clientHeight<96)result.scrollTop=result.scrollHeight;
          return;
        }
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
  const usageText=u=>u?'输入 '+u.prompt_tokens+' · 输出 '+u.completion_tokens+' · 共 '+u.total_tokens+' Token':'—';
  /** An answer that arrived in one go: the switch is off, or it is an error from before the first word (plain JSON either way). */
  const showWhole = (t0, status, rid, data) => {
    savedReply.hidden=true;
    result.hidden = false; rEnd.hidden = true; streamRows.forEach(x => { x.hidden = true; });
    rStatus.textContent = status===200?'已完成':'请求失败 · '+status; rRid.textContent = rid || '-'; rUsage.textContent = usageText(data && data.usage);
    rText.textContent = data && data.choices ? (data.choices[0]?.message?.content ?? '-') : data && data.error ? `${data.error.type}: ${data.error.message}` : '-';
    formatReply();
    timing.textContent = `${Math.round(performance.now() - t0)} ms`;
  };

  detachPlayground=()=>{
    if(!running && location.hash!=='#/playground')consoleSession.forgetStream();
    clearTimeout(timer);
    running?.delivery.detach();trace.reset();
    settings.close();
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
      onCursor:trace.cursor,
      onConnect(headers,after){
        trace.connected(ticket.rid,headers,true,after);
        consoleSession.rememberStream(owner,ticket);
        rRid.textContent=ticket.rid;
        rStatus.textContent=current.finishing?'正在读取最终结果':current.stopping?'停止中 · 继续接收尾段':connected?'已重连 · 继续接收':submission?'正在接收':'正在读取已保存的回复';
        reconnect.hidden=true;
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
        if(result.scrollHeight-result.scrollTop-result.clientHeight<96)result.scrollTop=result.scrollHeight;
      },
      onRetry(seconds){
        trace.paused();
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
    if(!submission)displayAnswer(null,null);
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
    if(rejected||unavailable){consoleSession.forgetStream();trace.error();}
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
    rStatus.textContent=outcome.done?(submission?'已完成':'回复已找回'):stopped?'已主动停止':unavailable?'无法找回回复':'回答中断';

    rEnd.textContent=unavailable?missing[unavailable.status]||'回复读取失败，请稍后在「我的调用」重试。':
      error&&!stopped?'响应中断 · '+(CUT_OFF[error.code]??error.message):'';
    rEnd.hidden=!rEnd.textContent;
    rEnd.className='note err';
    formatReply();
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
        if(data.accepted)trace.phase('STOPPING');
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
  btn.onclick = async event => {
    if (running) { if(event.detail<2)stopCurrent(); return; }
    if (sending||!catalogueReady)return;
    if (performance.now() - changedAt < 500) return;
    if(!$('#msg',el).value.trim()){toast('请先填写消息',true);$('#msg',el).focus();return;}
    if(!limit.reportValidity())return;
    const body = { model: $('#model', el).value, messages: [{ role: 'user', content: $('#msg', el).value }], max_tokens: Number($('#maxTokens', el).value) };
    if(!Number.isSafeInteger(body.max_tokens)||body.max_tokens<1||body.max_tokens>2147483647){toast('最大输出必须为正整数',true);return;}
    // One submission per user action. Reconnection reads the saved events without another POST.
    const headers={'X-Console-Key-Id':callKey.value,'Idempotency-Key':crypto.randomUUID()};
    changedAt=performance.now();
    displayAnswer(body.messages[0].content,body.model);
    msg.value='';msg.oninput();
    clearTimeout(timer);
    const id=++attempt;
    receipt.textContent='';
    if ($('#stream', el).checked) {
      const ref=crypto.randomUUID();
      const submission={body:{...body,stream:true,stream_options:{include_usage:true}},headers:{...headers,'X-Stream-Ref':ref}};
      trace.reset(submission);trace.starting();
      showStream({ref},id,submission);
      return;
    }
    consoleSession.forgetStream();
    trace.reset({body,headers});trace.starting();
    sending=true;
    rStatus.textContent='等待模型回复';rEnd.hidden=true;streamRows.forEach(x=>x.hidden=true);rUsage.textContent='—';rRid.textContent='—';
    updateActions();
    const t0 = performance.now();
    try {
      const r = await api('POST', '/api/me/chat/completions', body, key, headers);
      trace.connected(r.headers.get('X-Request-Id'),r.headers,false);
      showWhole(t0, r.status, r.headers.get('X-Request-Id'), r.data);
      trackSettlement(id,rRid.textContent,false);
    } catch (e) { trace.error();if (e.status) showWhole(t0, e.status, e.headers?.get('X-Request-Id'), e.data); else rStatus.textContent='连接中断，请在我的调用中核实结果'; loadWallet(); }
    finally { sending=false;changedAt=performance.now();if(btn.isConnected)updateActions(); }
  };
  const saved=consoleSession.currentStream(owner);
  if(saved)showStream(saved,++attempt);
  await loadModels(); loadWallet();
};
