'use strict';
// Keep sessions separate per tab so an administrator and a learner can use the same browser.
const consoleSession = (() => {
  const slot='th.console.token';
  const streamSlot='th.console.stream';
  for (const legacy of ['th.session','tokenhub.adminKey','tokenhub.memberKey']) sessionStorage.removeItem(legacy);
  const token=()=>sessionStorage.getItem(slot);
  let leaving=false;
  const signOut=(expired=true)=>{
    if(leaving)return;
    leaving=true;
    sessionStorage.removeItem(slot);
    sessionStorage.removeItem(streamSlot);
    document.body.hidden=true;
    location.replace('login.html'+(expired?'?expired=1':''));
  };
  async function request(method,body) {
    const headers=body?{'Content-Type':'application/json'}:{Authorization:'Bearer '+token()};
    const r=await fetch('/api/session',{method,headers,cache:'no-store',
        body:body?JSON.stringify(body):undefined,signal:AbortSignal.timeout(12000)});
    const data=r.status===204?null:await r.json().catch(()=>null);
    if(!r.ok)throw Object.assign(new Error(data?.message||'登录服务暂时不可用，请稍后重试'),{status:r.status});
    return data;
  }
  return {token,signOut,profile:()=>request('GET'),
    // A reload rebuilds the answer from event zero. Never persist prompts, chunks or credentials here.
    rememberStream(owner,{rid,ref,stopping,closed}){
      sessionStorage.setItem(streamSlot,JSON.stringify({owner,rid,ref,stopping,closed}));
    },
    forgetStream(){sessionStorage.removeItem(streamSlot);},
    currentStream(owner){
      try {
        const saved=JSON.parse(sessionStorage.getItem(streamSlot));
        if(saved?.owner===owner) {
          const rid=/^[A-Z0-9]{26}$/.test(saved.rid)?saved.rid:null;
          const ref=/^[a-f0-9-]{36}$/.test(saved.ref)?saved.ref:null;
          if(rid||ref)return {rid,ref,stopping:saved.stopping===true,closed:saved.closed===true};
        }
      }catch(_){ /* Ignore malformed or obsolete records. */ }
      sessionStorage.removeItem(streamSlot);
    },
    async login(credentials){
      const data=await request('POST',credentials);
      if(!data?.token) throw new Error('登录失败，请重试');
      sessionStorage.setItem(slot,data.token);
      location.replace('index.html');
    },
    async logout(){
      try{await request('DELETE');}
      catch(e){if(e.status!==401)throw e;}
      signOut(false);
    }
  };
})();
