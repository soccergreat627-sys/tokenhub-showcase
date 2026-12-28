'use strict';
const marks={
  '/overview':'M3 3h7v7H3z M14 3h7v7h-7z M3 14h7v7H3z M14 14h7v7h-7z',
  '/members':'M14 9a4 4 0 1 1-8 0 4 4 0 1 1 8 0M3 21v-1a7 5 0 0 1 14 0v1M19 8v6m-3-3h6',
  '/models':'M12 2 2 7l10 5 10-5z M2 12l10 5 10-5 M2 17l10 5 10-5',
  '/requests':'M5 3h14v18H5zM9 8h6M9 12h6M9 16h3',
  '/ops':'M2 12h5l3-9 4 18 3-9h5',
  '/campaigns':'M4 5h16v16H4z M4 10h16 M9 3v4m6-4v4',
  '/playground':'M5 4h14a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H9l-5 4v-4a2 2 0 0 1-1-2V6a2 2 0 0 1 2-2Zm3 6h8m-8 4h5',
  '/history':'M3 12a9 9 0 1 0 3-6L3 9m0-5v5h5m4-2v6l4 2',
  '/me':'M20 6H5a2 2 0 0 0-2 2v11a2 2 0 0 0 2 2h15V6zM21 11h-6v5h6zM4 6l13-4v4',
  '/packs':'M3 8h18v4H3zM5 12v9h14v-9M12 21V8C1 8 8-4 12 8c4-12 11 0 0 0',
  '/keys':'M14 14a6 6 0 1 0-4-4l-7 7v4h4v-3h3z M16 8h.1',
  '/docs':'M12 6c-2-2-5-2-10-2v15c4 0 7 0 10 2 3-2 6-2 10-2V4c-5 0-8 0-10 2Zm0 0v15',
  logout:'M10 3H4v18h6M9 12h12m-5-5 5 5-5 5',
  settings:'M3 7h3m5 0h10M6 7a2.5 2.5 0 1 0 5 0 2.5 2.5 0 1 0-5 0M3 17h10m5 0h3m-8 0a2.5 2.5 0 1 0 5 0 2.5 2.5 0 1 0-5 0',
  plus:'M5 12h14M12 5v14',up:'M12 20V4M5 11l7-7 7 7',down:'M6 9l6 6 6-6',
  copy:'M9 9h12v12H9zM5 15H3V3h12v2',code:'M7 6l-6 6 6 6m10-12 6 6-6 6M14 3l-4 18',
  write:'M4 20l4-1L21 6l-3-3L5 16l-1 4Zm11-14 3 3M13 20h8',tick:'M4 12l5 5L20 6',
  spark:'M10 4c1 7 2 8 8 9-6 1-7 2-8 9-1-7-2-8-8-9 6-1 7-2 8-9ZM19 2v6m-3-3h6',
  menu:'M3 6h18M3 12h18M3 18h18',close:'M5 5l14 14M5 19 19 5',stop:'M6 6h12v12H6z'
};
function icon(name){
  return `<svg class="ico" aria-hidden="true" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linejoin="round" stroke-linecap="round"><path d="${marks[name]}"/></svg>`;
}
const vendors=[
  {name:'智谱 AI',id:'glm-4-flashx-250414',label:'GLM-4-FlashX',symbol:'GL',url:'https://open.bigmodel.cn/api/paas/v4'},
  {name:'阿里云百炼',id:'qwen-flash',label:'Qwen-Flash',symbol:'Q',url:'https://dashscope.aliyuncs.com/compatible-mode/v1'},
  {name:'讯飞星火',id:'spark-x2.6',label:'Spark-X2.6',symbol:'S',url:'https://maas-api.cn-huabei-1.xf-yun.com/v2'}
];
const findVendor=id=>vendors.find(v=>id===v.id || id===v.url);
function emblem(v){
  return `<span class="emblem mark-${v?.symbol||'generic'}" aria-hidden="true">${v?.symbol||icon('/models')}</span>`;
}
const navigation={
  ADMIN:[['运营管理',['/overview','/members','/models','/campaigns']],['账务与监控',['/requests','/ops']]],
  MEMBER:[['工作空间',['/playground','/keys','/history']],['账户',['/me','/packs']]]
};
const titles={'/history':'我的调用','/keys':'API Key 管理','/docs':'API 文档','/campaigns':'活动管理','/packs':'限时额度包','/overview':'运营概览','/members':'用户与额度','/models':'模型与渠道','/requests':'请求记录','/ops':'对账与恢复','/playground':'调用台','/me':'我的钱包'};
const navItem=p=>`<a class="menu-item" href="#${p}" data-route="${p}">${icon(p)}${titles[p]}</a>`;
function showNav(open){
  $('.layout').classList.toggle('nav-open',open);
  $('#openNav').setAttribute('aria-expanded',String(open));
  if(open)$('#closeNav').focus();
}
$('#openNav').innerHTML=icon('menu');
$('#closeNav').innerHTML=icon('close');
$('#logout').innerHTML=icon('logout');
$('#openNav').onclick=()=>showNav(true);
$('#closeNav').onclick=$('#backdrop').onclick=()=>showNav(false);
$('.sider').addEventListener('click',e=>{if(e.target.closest('a'))showNav(false);});
document.addEventListener('keydown',e=>{if(e.key==='Escape')showNav(false);});
async function route(){
  if(!profile||!consoleSession.token())return;
  detachPlayground?.();
  detachPlayground=null;
  clearTimeout(packTimer);
  $('#modal').close();
  showNav(false);
  const admin=profile.role==='ADMIN',groups=navigation[profile.role];
  const allowed=groups.flatMap(([,links])=>links).concat('/docs');
  // Only the admin order view accepts drill-down filters. Keep role checks on the route.
  const hash=location.hash.slice(1);
  const requested=admin&&hash.startsWith('/requests?')?'/requests':hash;
  const path=allowed.includes(requested)?requested:allowed[0];
  if(path!==requested)history.replaceState(null,'','#'+path);
  $('#nav').innerHTML=groups.map(([group,links])=>`<div class="menu-group">${group}</div>${links.map(navItem).join('')}`).join('');
  $('#navDocs').innerHTML=navItem('/docs');
  $('.logo').href='#'+allowed[0];
  document.querySelector('[data-route="'+path+'"]').setAttribute('aria-current','page');
  $('#identity').textContent=profile.username;
  $('#badge').textContent=profile.username[0].toUpperCase();
  $('#access').textContent=admin?'管理员':'用户';
  $('#env').hidden=!profile.localSimulation;
  $('#section').textContent=admin?'管理后台':'开发者中心';
  $('#crumb').textContent=titles[path];
  document.title=titles[path]+' · TokenHub';
  const old=$('#page'),page=document.createElement('main');
  page.className='content';
  page.id='page';
  page.dataset.screen=path.slice(1);
  page.innerHTML='<section class="card muted" role="status">加载中…</section>';
  old.replaceWith(page);
  window.scrollTo(0,0);
  try{await screens[path](page);}
  catch(e){page.innerHTML=`<section class="card"><div class="empty">加载失败 · ${esc(e.message)}</div></section>`;}
}
window.addEventListener('hashchange',route);