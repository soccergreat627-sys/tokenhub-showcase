'use strict';
const form=document.querySelector('#loginForm');
const message=document.querySelector('#loginError');
const submit=form.querySelector('[type=submit]');
const password=form.elements.password;
const show=document.querySelector('#showPassword');
show.onclick=()=>{
  const visible=password.type==='password';
  password.type=visible?'text':'password';
  show.setAttribute('aria-pressed',String(visible));
  show.setAttribute('aria-label',visible?'隐藏密码':'显示密码');
};
form.onsubmit=async e=>{
  e.preventDefault();
  if(submit.disabled)return;
  message.textContent='';
  submit.disabled=true;
  submit.querySelector('span').textContent='正在登录…';
  try {
    await consoleSession.login({username:form.elements.username.value.trim(),password:password.value});
  } catch(error){
    message.textContent=error.status===401?'用户名或密码错误，请重新输入。':error.status===429?'登录尝试过于频繁，请稍后重试。':'登录服务暂时不可用，请稍后重试。';
    password.value='';
    password.focus();
    submit.disabled=false;
    submit.querySelector('span').textContent='登录';
  }
};
async function startLogin(){
  if(consoleSession.token()){
    try{
      await consoleSession.profile();
      location.replace('index.html');
      return;
    }catch(e){
      if(e.status===401){consoleSession.signOut();return;}
      message.textContent='暂时无法验证会话，请稍后重试。';
    }
  }else if(location.search==='?expired=1'){
    message.textContent='登录已失效，请重新登录。';
  }
  document.querySelector('.signin').hidden=false;
}
window.addEventListener('pageshow',e=>{if(e.persisted)location.reload();});
startLogin();