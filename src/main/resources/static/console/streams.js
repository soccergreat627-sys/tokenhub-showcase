'use strict';

// Consume only complete SSE events. EOF may split a UTF-8 character, the id line,
// the JSON payload or even the final blank line. A replay supplies that event again.
async function* streamEvents(response, activity) {
  const reader=response.body.getReader(), decoder=new TextDecoder('utf-8',{fatal:true});
  let rest='', id=null, data=[];
  try {
    for(;;){
      const chunk=await reader.read();
      if(chunk.done)return;
      activity();
      const lines=(rest+decoder.decode(chunk.value,{stream:true})).split('\n');
      rest=lines.pop();
      for(const raw of lines){
        const line=raw.endsWith('\r')?raw.slice(0,-1):raw;
        if(line===''){
          if(data.length){
            if(!Number.isSafeInteger(id)||id<1)throw Error('回复片段缺少序号');
            yield {id,data:data.join('\n')};
          }
          id=null;
          data=[];
        }else if(line.startsWith('id:'))id=Number(line.slice(3));
        else if(line.startsWith('data:'))data.push(line.slice(5).trimStart());
      }
    }
  }finally{
    reader.releaseLock();
  }
}

// Exactly one submission. A lost response (even before its headers) is followed
// exclusively with GET. The cursor belongs to this DOM, never to a future tab.
function streamDelivery({ticket,key,onConnect,onData,onRetry,onCursor}) {
  let cursor=0, detached=false, controller, wake, manual=false, simulated=false;
  function detach(){
    detached=true;
    controller?.abort();
    wake?.();
  }
  function simulateGap(){
    if(!controller||detached||simulated||!ticket.rid)return false;
    simulated=true;
    controller.abort();
    return true;
  }
  function reconnect(){
    if(wake)wake();
    else if(controller){manual=true;controller.abort();}
  }
  function wait(ms){
    return new Promise(resolve=>{
      const timer=setTimeout(()=>wake(),ms);
      wake=()=>{
        clearTimeout(timer);
        window.removeEventListener('online',wake);
        wake=null;
        resolve();
      };
      window.addEventListener('online',wake);
    });
  }
  async function receive(submission){
    let failures=0, absent=0;
    while(!detached && key===consoleSession.token()){
      const post=submission;
      submission=null;
      const target=ticket.rid || 'by-ref/'+ticket.ref;
      const path=post?'/api/me/chat/completions':'/api/me/streams/'+target+'?after='+cursor;
      controller=new AbortController();
      window.addEventListener('offline',()=>controller.abort(),{signal:controller.signal});
      let idle, retryAfter=0;
      const activity=()=>{
        clearTimeout(idle);
        idle=setTimeout(()=>controller.abort(),45000);
      };
      activity();
      try {
        const res=await api(post?'POST':'GET',path,post?.body,key,post?.headers,controller.signal);
        if(detached||key!==consoleSession.token())return;
        controller.signal.throwIfAborted();
        const rid=res.headers.get('X-Request-Id');
        if(!/^[A-Z0-9]{26}$/.test(rid)||(ticket.rid && ticket.rid!==rid))throw Error('回复单号不匹配');
        ticket.rid=rid;
        onConnect(res.headers,cursor);
        for await(const event of streamEvents(res,activity)){
          if(detached||key!==consoleSession.token())return;
          if(controller.signal.aborted)break;
          if(event.id<=cursor)continue;
          if(event.id!==cursor+1)throw Error('回复片段不连续');
          if(event.data==='[DONE]'){onCursor?.(event.id);return {done:true};}
          const piece=JSON.parse(event.data);
          if(piece.error){onCursor?.(event.id);return {error:piece.error};}
          onData(piece);
          cursor=event.id;
          onCursor?.(cursor);
          failures=0;
        }
      }catch(e){
        // A JSON rejection is definitive, including an idempotency conflict.
        // A new reference can briefly be invisible before its reservation commits.
        if(post && e.status && (e.status<500 || e.data?.error || e.data?.code))return {rejected:e};
        const pending=e.status===404 && !ticket.rid && ++absent<5;
        if(e.status && !pending && e.status<500 && e.status!==429 && e.status!==408)return {unavailable:e};
        retryAfter=Number(e.headers?.get('Retry-After'))||0;
      }finally{
        clearTimeout(idle);
        controller.abort();
        controller=null;
      }
      if(detached || key!==consoleSession.token())return;
      if(simulated){simulated=false;onRetry(1);await wait(1000);continue;}
      if(manual){manual=false;continue;}
      const delay=Math.min(60,Math.max(retryAfter,Math.min(15,2**failures++)));
      onRetry(delay);
      await wait(delay*1000);
    }
  }
  // A stop acknowledgement can shorten retry backoff, but must never abort
  // a connected reader. Its remaining frames are part of the saved reply.
  return {receive,detach,reconnect,simulateGap,resumeIfWaiting:()=>wake?.()};
}
