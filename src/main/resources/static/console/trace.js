'use strict';

// A trace is scoped to one visible request. Only hold the duplicate-submission
// payload in this tab, and only for the isolated local environment.
function createTrace(el, getRunning) {
  const panel=$('#trace',el);
  const local=profile.localSimulation;
  panel.innerHTML=`<div class="trace-title"><div>${icon('/ops')}<h2>请求追踪</h2></div><span id="traceStatus" class="trace-badge"></span></div>
    <section><h3>路由与交付</h3>
      <dl class="trace-kv">
        <dt>请求编号</dt><dd id="traceRid" title="X-Request-Id"></dd>
        <dt>上游尝试</dt><dd id="traceAid" title="attempt_id"></dd>
        <dt>交付节点</dt><dd id="traceNode"></dd>
        <dt>SSE 游标</dt><dd id="traceCursor"></dd>
      </dl>
    </section>
    <section><h3>请求状态</h3><ol id="tracePath"></ol></section>
    <section><h3>本次计费 <small>钱包额度</small></h3>
      <dl class="trace-kv bill">
        <dt>预留</dt><dd id="traceHold"></dd><dt>实扣</dt><dd id="tracePaid"></dd>
        <dt title="从冻结状态恢复为可用的差额，并非第二笔退款">释放预留</dt><dd id="traceRelease"></dd>
        <dt>用量来源</dt><dd id="traceSource"></dd>
      </dl>
    </section>
    ${local?`<section class="probes"><h3>验证网关</h3>
      <div><button class="btn" id="simulate" disabled>断网重连</button><button class="btn" id="repeat" disabled>同键重试</button></div>
      <p id="testResult" role="status"></p></section>`:''}`;
  const put=(id,text)=>{$('#trace'+id,panel).textContent=text??'—';};
  const badge=$('#traceStatus',panel),path=$('#tracePath',panel);
  const drop=$('#simulate',panel),repeat=$('#repeat',panel),feedback=$('#testResult',panel);
  const labels={RESERVED:'额度已预留',IN_FLIGHT:'请求上游',STOPPING:'正在停止',
    AWAITING_USAGE:'等待用量',SUCCEEDED:'已完成',FAILED:'未完成'};
  let current;
  const active=t=>panel.isConnected&&current===t;
  function state(text,level=''){
    badge.className='trace-badge '+level;
    badge.textContent=text;
  }
  function reset(submission=null){
    current={submission:local?submission:null,rid:null,final:false,cursor:0,phases:new Map(),paused:false};
    for(const dd of panel.querySelectorAll('dd'))dd.textContent='—';
    $('#traceAid',panel).title='attempt_id';
    path.innerHTML='<li class="trace-empty">发送消息后，这里将显示本次请求的状态变化。</li>';
    state('等待请求');
    if(local){
      drop.disabled=repeat.disabled=true;
      feedback.textContent='流式接收时可断开并续读，成功结算后可验证防重。';
    }
  }
  function phase(code,at){
    if(!labels[code])return;
    if(!current.phases.has(code)||at)current.phases.set(code,at);
    const items=[];
    for(const [k,label] of Object.entries(labels)){
      if(!current.phases.has(k))continue;
      const time=current.phases.get(k);
      const stamp=time?new Date(time).toLocaleTimeString('zh-CN',{hour12:false}):'';
      items.push(`<li><b>${label}</b><code>${k}</code><time>${esc(stamp)}</time></li>`);
    }
    path.innerHTML=items.join('');
  }
  function bill(d){
    if(!active(current)||!current.rid||current.rid!==d.rid)return;
    const end=d.state==='SUCCEEDED'||d.state==='FAILED';
    if(current.final&&!end)return;
    if(d.reservedAt)phase('RESERVED',d.reservedAt);
    if(d.attemptStarted||d.state==='IN_FLIGHT')phase('IN_FLIGHT',d.attemptStarted);
    if(d.stoppedAt||isStopping(d))phase('STOPPING',d.stoppedAt);
    if(awaitingUsage(d)||d.settleBy)phase('AWAITING_USAGE');
    if(end)phase(d.state,d.closedAt);
    put('Aid',d.attemptId);
    if(d.attemptNo)$('#traceAid',panel).title='第 '+d.attemptNo+' 次上游尝试 · attempt_id';
    put('Hold',money(d.holdAmount));
    put('Paid',d.charged!=null?money(d.charged):d.state==='FAILED'?'0':end?'待核查':'待结算');
    put('Release',d.releasedAmount==null?null:money(d.releasedAmount));
    put('Source',d.source?usageName(d.source)+' · '+d.source:null);
    if(end){
      current.final=true;
      state(d.state==='FAILED'?'请求失败':d.charged!=null?'已结算':'待核查',d.state==='FAILED'?'fail':'ok');
      if(local){
        drop.disabled=true;
        repeat.disabled=!(current.submission&&d.state==='SUCCEEDED'&&d.charged!=null)||!!current.checking;
        if(!current.paused&&!current.notice)feedback.textContent=repeat.disabled?'仅当前页成功结算的请求可验证防重。':'同键重试将原样提交本次调用，核对网关返回的 409 和原单号。';
      }
    }else if(!current.paused)state(awaitingUsage(d)?'待核账':isStopping(d)?'停止中':'处理中','busy');
  }
  function connected(rid,headers,streaming,after=0){
    const token=current;
    if(!active(token))return;
    if(!rid){state('请求未受理','fail');return;}
    token.rid=rid;
    put('Rid',rid);
    put('Node',headers?.get('X-Gateway-Node'));
    if(!token.final)state(streaming?'接收中':'待结算','busy');
    if(!streaming)return;
    token.paused=false;
    if(local){
      drop.disabled=!!getRunning()?.stopping||token.final;
      if(token.interrupted){
        token.notice=true;
        feedback.textContent='已续读原请求，从游标 '+after+' 之后接收。未重新提交生成。';
      }
    }
    // One early snapshot per generation. The existing settlement watcher supplies
    // subsequent and terminal data, never fetch a receipt for every SSE frame.
    if(!token.sampled){
      token.sampled=true;
      consoleSession.read('/api/me/requests/'+encodeURIComponent(rid),{Authorization:'Bearer '+consoleSession.token()})
        .then(r=>r.ok?r.json():null).then(d=>{if(d&&active(token)&&!token.final)bill(d);}).catch(()=>{});
    }
  }
  function cursor(id){
    current.cursor=id;
    put('Cursor','#'+id);
  }
  function paused(){
    current.paused=current.interrupted=true;
    state('断线重连','busy');
    if(local){drop.disabled=true;feedback.textContent='已断开交付连接，保留游标 '+current.cursor+'，后台继续生成。';}
  }
  function error(){
    if(!current.final)state('交付中断','fail');
    if(local)drop.disabled=true;
  }
  if(local){
    drop.onclick=()=>{
      const running=getRunning();
      if(!running||running.stopping||current.final||current.paused)return;
      if(running.delivery.simulateGap())paused();
    };
    repeat.onclick=async()=>{
      const t=current;
      if(!t.final||!t.submission||repeat.disabled||t.checking)return;
      t.checking=true;
      t.notice=true;
      repeat.disabled=true;
      feedback.textContent='正在用原幂等键验证…';
      try{
        const response=await fetch('/api/me/chat/completions',{method:'POST',cache:'no-store',redirect:'error',
          headers:{...t.submission.headers,'Content-Type':'application/json',Authorization:'Bearer '+consoleSession.token()},
          body:JSON.stringify(t.submission.body),signal:AbortSignal.timeout(10000)});
        if(!active(t))return;
        if(response.status===401){consoleSession.signOut();return;}
        const same=response.headers.get('X-Request-Id')===t.rid;
        const conflict=response.status===409&&(await response.json()).error?.code==='duplicate_idempotency_key';
        feedback.textContent=conflict&&same?'409 · 已拦截重复请求，原单号一致，未再次生成。':'HTTP '+response.status+' · 未确认防重结果，请核对调用记录。';
      }catch(_){if(active(t))feedback.textContent='验证未完成，请检查连接。';}
      finally{if(active(t)){repeat.disabled=false;t.checking=false;}}
    };
  }
  reset();
  return {reset,connected,bill,cursor,paused,error,phase,starting:()=>state('已发送','busy')};
}