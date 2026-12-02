'use strict';
const {test}=require('node:test');
const assert=require('node:assert/strict');
const {JSDOM}=require('jsdom');
const fs=require('node:fs');
const path=require('node:path');
const folder=path.join(__dirname,'../staging');
const html=fs.readFileSync(path.join(folder,'forum.html'),'utf8');
const script=fs.readFileSync(path.join(folder,'forum.js'),'utf8');
const ID='01234567-89ab-4cde-8123-0123456789ab', CSRF='A'.repeat(43);
function response(data,ok=true) { return {ok,json:async()=>data}; }
function create(url='https://staging.invalid/') {
 const dom=new JSDOM(html,{url,runScripts:'outside-only'});
 dom.window.eval(script); return dom;
}
async function waitFor(fn) {
 for(let n=0;n<100;n++) { if(fn()) return; await new Promise(resolve=>setTimeout(resolve,5)); }
 throw new Error('Timed out waiting for UI');
}
function submit(dom,element) { element.dispatchEvent(new dom.window.Event('submit',{bubbles:true,cancelable:true})); }
function topic() { return {id:ID,author:'Alice',title:'<img src=x onerror=alert(1)>',body:'<script>alert(1)</script>',category:'IDEAS',closed:false,replies:[{author:'Bob',body:'<b>text</b>'}]}; }
function backend() {
 const calls=[]; let authenticated=false; const data=[topic()];
 const send=async (url,options) => {
  calls.push({url,options});
  if(url.startsWith('/api-https.php?')) return response({topics:data,totalTopics:data.length,totalMatches:data.length,page:1,pages:1});
  const payload=JSON.parse(options.body);
  if(url==='/api-private.php?route=login') {
   assert.equal(payload.name,'Alice'); assert.equal(payload.password,'fake-password'); assert.equal(payload.totp,'');
   authenticated=true; return response({ok:true,csrf:CSRF});
  }
  if(url==='/api-private.php?route=session') return authenticated ? response({ok:true,name:'Alice',csrf:CSRF}) : response({ok:false},false);
  if(url==='/api-private.php?route=logout') { authenticated=false; return response({ok:true}); }
  if(url==='/api-private.php?route=forum') return response({ok:true});
  throw Error('unexpected route');
 };
 return {send,calls};
}
test('staging page cannot start itself or be activated on the public domain',async()=>{
 const dom=create(); let calls=0;
 dom.window.fetch=()=>{ calls++; throw Error('network forbidden'); };
 const document=dom.window.document;
 assert.equal(document.querySelector('#login-fields').disabled,true);
 assert.equal(document.querySelector('#search-fields').disabled,true);
 assert.equal(dom.window.CHRDKPrivateForumStage.start(),false);
 assert.equal(calls,0);
 dom.window.close();
 const live=create('https://chrdk.space/');
 assert.equal(live.window.CHRDKPrivateForumStage.start(()=>{ calls++; }),false);
 assert.equal(live.window.document.querySelector('#login-fields').disabled,true);
 assert.equal(calls,0); live.window.close();
});
test('mocked login, creation, reply and logout follow fixed same-origin API contracts',async()=>{
 const dom=create(), api=backend(), d=dom.window.document;
 assert.equal(dom.window.CHRDKPrivateForumStage.start(api.send),true);
 await waitFor(()=>d.querySelector('.topic'));
 assert.equal(d.querySelector('.topic h3').textContent,'<img src=x onerror=alert(1)>');
 assert.equal(d.querySelector('.topic img'),null); assert.equal(d.querySelector('.topic script'),null);
 assert.equal(d.querySelector('.reply p').textContent,'<b>text</b>');
 d.querySelector('#login-name').value='Alice'; d.querySelector('#login-password').value='fake-password';
 submit(dom,d.querySelector('#login-form'));
 assert.equal(d.querySelector('#login-password').value,''); assert.equal(d.querySelector('#login-totp'),null);
 await waitFor(()=>!d.querySelector('#signed-in').hidden && !d.querySelector('#topic-fields').disabled);
 assert.equal(d.querySelector('#player-name').textContent,'Alice');
 assert.equal(d.querySelector('#composer').hidden,false);
 d.querySelector('#title').value='Идея'; d.querySelector('#body').value='Новая тема'; d.querySelector('#category').value='IDEAS';
 submit(dom,d.querySelector('#topic-form'));
 await waitFor(()=>d.querySelector('#forum-status').textContent==='Тема опубликована.');
 let writes=api.calls.filter(c=>c.url==='/api-private.php?route=forum');
 assert.deepEqual(JSON.parse(writes[0].options.body),{action:'create',category:'IDEAS',title:'Идея',body:'Новая тема'});
 assert.equal(writes[0].options.headers['X-CSRF-Token'],CSRF);
 const reply=d.querySelector('.reply-form'); assert.ok(reply); assert.equal(reply.querySelector('button').disabled,false);
 reply.querySelector('textarea').value='Ответ'; submit(dom,reply);
 await waitFor(()=>d.querySelector('#forum-status').textContent==='Ответ опубликован.');
 writes=api.calls.filter(c=>c.url==='/api-private.php?route=forum');
 assert.deepEqual(JSON.parse(writes[1].options.body),{action:'reply',topicId:ID,body:'Ответ'});
 for(const call of api.calls.filter(c=>c.url.startsWith('/api-private.php?'))) {
  assert.equal(call.options.method,'POST'); assert.equal(call.options.credentials,'same-origin');
  assert.equal(call.options.cache,'no-store'); assert.equal(call.options.redirect,'error');
  assert.equal(call.options.referrerPolicy,'no-referrer'); assert.equal(call.options.headers['Content-Type'],'application/json');
  assert.equal('Authorization' in call.options.headers,false);
 }
 assert.equal(api.calls.find(c=>c.url.includes('route=login')).options.headers['X-CSRF-Token'],undefined);
 assert.equal(api.calls.find(c=>c.url.includes('route=session')).options.headers['X-CSRF-Token'],undefined);
 d.querySelector('#logout').click();
 await waitFor(()=>d.querySelector('#signed-in').hidden && !d.querySelector('#login-fields').disabled);
 assert.equal(d.querySelector('#composer').hidden,true);
 assert.equal(api.calls.find(c=>c.url.includes('route=logout')).options.headers['X-CSRF-Token'],CSRF);
 assert.equal(dom.window.localStorage.length,0); assert.equal(dom.window.sessionStorage.length,0);
 dom.window.close();
});
test('login errors are generic, secrets cleared, no forum write is enabled',async()=>{
 const dom=create(), d=dom.window.document; const calls=[];
 const send=async (url,options)=>{ calls.push(url); return url.startsWith('/api-https.php?') ? response({topics:[],page:1,pages:1}) : response({ok:false},false); };
 dom.window.CHRDKPrivateForumStage.start(send);
 d.querySelector('#login-name').value='Alice'; d.querySelector('#login-password').value='not-a-real-password';
 submit(dom,d.querySelector('#login-form'));
 await waitFor(()=>d.querySelector('#account-status').textContent.startsWith('Не удалось'));
 assert.equal(d.querySelector('#login-password').value,''); assert.equal(d.querySelector('#composer').hidden,true);
 assert.equal(calls.filter(x=>x.includes('route=forum') && x.startsWith('/api-private')).length,0);
 dom.window.close();
});
test('in-flight submission cannot be sent twice and ambiguous failure keeps the draft',async()=>{
 const dom=create(), d=dom.window.document, api=backend(); let release, writes=0;
 const send=(url,options)=>{
  if(url==='/api-private.php?route=forum') { writes++; return new Promise(resolve=>{release=()=>resolve(response({ok:false},false));}); }
  return api.send(url,options);
 };
 dom.window.CHRDKPrivateForumStage.start(send); await waitFor(()=>d.querySelector('.topic'));
 d.querySelector('#login-name').value='Alice'; d.querySelector('#login-password').value='fake-password';
 submit(dom,d.querySelector('#login-form')); await waitFor(()=>!d.querySelector('#topic-fields').disabled);
 d.querySelector('#title').value='Черновик'; d.querySelector('#body').value='Содержание';
 submit(dom,d.querySelector('#topic-form')); submit(dom,d.querySelector('#topic-form'));
 assert.equal(writes,1); release();
 await waitFor(()=>d.querySelector('#forum-status').textContent.startsWith('Не удалось подтвердить'));
 assert.equal(d.querySelector('#title').value,'Черновик'); assert.equal(d.querySelector('#body').value,'Содержание');
 assert.equal(d.querySelector('#topic-fields').disabled,false); dom.window.close();
});
test('rate limited publication keeps the draft and gives a clear retry message',async()=>{
 const dom=create(), d=dom.window.document, api=backend();
 const send=(url,options)=>url==='/api-private.php?route=forum'
   ? Promise.resolve({ok:false,status:429,json:async()=>({ok:false})}) : api.send(url,options);
 dom.window.CHRDKPrivateForumStage.start(send); await waitFor(()=>d.querySelector('.topic'));
 d.querySelector('#login-name').value='Alice'; d.querySelector('#login-password').value='fake-password';
 submit(dom,d.querySelector('#login-form')); await waitFor(()=>!d.querySelector('#topic-fields').disabled);
 d.querySelector('#title').value='Черновик'; d.querySelector('#body').value='Содержание';
 submit(dom,d.querySelector('#topic-form'));
 await waitFor(()=>d.querySelector('#forum-status').textContent.startsWith('Слишком много действий'));
 assert.equal(d.querySelector('#title').value,'Черновик'); assert.equal(d.querySelector('#body').value,'Содержание');
 dom.window.close();
});
test('failed session bootstrap after login attempts logout with login CSRF',async()=>{
 const dom=create(), d=dom.window.document, calls=[];
 const send=async (url,options)=>{
  calls.push({url,options});
  if(url.startsWith('/api-https.php?')) return response({topics:[],page:1,pages:1});
  if(url.endsWith('route=login')) return response({ok:true,csrf:CSRF});
  if(url.endsWith('route=session')) return response({ok:false},false);
  if(url.endsWith('route=logout')) return response({ok:true});
  throw Error('unexpected');
 };
 dom.window.CHRDKPrivateForumStage.start(send);
 d.querySelector('#login-name').value='Alice'; d.querySelector('#login-password').value='synthetic-site-password'; submit(dom,d.querySelector('#login-form'));
 await waitFor(()=>d.querySelector('#account-status').textContent.includes('Вход отменён'));
 const logout=calls.find(c=>c.url.endsWith('route=logout'));
 assert.equal(logout.options.headers['X-CSRF-Token'],CSRF); assert.equal(logout.options.body,'{}');
 assert.equal(d.querySelector('#composer').hidden,true); dom.window.close();
});
test('unconfirmed cancellation is not reported as successful logout',async()=>{
 const dom=create(), d=dom.window.document;
 const send=async url=>url.startsWith('/api-https.php?') ? response({topics:[],page:1,pages:1}) : url.endsWith('route=login') ? response({ok:true,csrf:CSRF}) : response({ok:false},false);
 dom.window.CHRDKPrivateForumStage.start(send);
 d.querySelector('#login-name').value='Alice'; d.querySelector('#login-password').value='synthetic-site-password'; submit(dom,d.querySelector('#login-form'));
 await waitFor(()=>d.querySelector('#account-status').textContent.includes('Не удалось проверить или отменить'));
 assert.equal(d.querySelector('#composer').hidden,true); dom.window.close();
});
test('private appeal interface renders text, sends fixed actions and clears on logout',async()=>{
 const dom=create(), d=dom.window.document, calls=[]; let authenticated=false, moderator=false;
 const tickets=[{id:ID,author:'Alice',body:'<img src=x onerror=alert(1)>',status:'NEW',messages:[{author:'Mod',body:'<script>bad</script>'}]}];
 const send=async (url,options)=>{
  calls.push({url,options});
  if(url.startsWith('/api-https.php?')) return response({topics:[],page:1,pages:1});
  const payload=JSON.parse(options.body);
  if(url.endsWith('route=login')) { authenticated=true; return response({ok:true,csrf:CSRF}); }
  if(url.endsWith('route=session')) return response({ok:true,name:'Alice',csrf:CSRF});
  if(url.endsWith('route=logout')) { authenticated=false; return response({ok:true}); }
  if(url.endsWith('route=feedback') && authenticated) {
   if(payload.action==='list') return response({ok:true,moderator,tickets});
   return response({ok:true,id:ID});
  }
  throw Error('unexpected');
 };
 assert.equal(dom.window.CHRDKPrivateForumStage.start(send),true);
 assert.equal(d.querySelector('#feedback').hidden,true);
 d.querySelector('#login-name').value='Alice'; d.querySelector('#login-password').value='fake-password';
 submit(dom,d.querySelector('#login-form'));
 await waitFor(()=>!d.querySelector('#feedback').hidden && !d.querySelector('#feedback-fields').disabled);
 d.querySelector('#feedback-refresh').click();
 await waitFor(()=>d.querySelector('#feedback-list .topic'));
 assert.equal(d.querySelector('#feedback-list .topic p').textContent,'<img src=x onerror=alert(1)>');
 assert.equal(d.querySelector('#feedback-list img'),null); assert.equal(d.querySelector('#feedback-list script'),null);
 assert.equal(d.querySelector('#feedback-list select'),null);
 d.querySelector('#feedback-body').value='Please review'; submit(dom,d.querySelector('#feedback-form'));
 await waitFor(()=>d.querySelector('#feedback-status').textContent==='Обращение отправлено.');
 const writes=calls.filter(c=>c.url.endsWith('route=feedback')).map(c=>({payload:JSON.parse(c.options.body),options:c.options}));
 assert.deepEqual(writes.find(c=>c.payload.action==='create').payload,{action:'create',body:'Please review'});
 assert.equal(writes.find(c=>c.payload.action==='create').options.headers['X-CSRF-Token'],CSRF);
 const reply=d.querySelector('.feedback-reply'); reply.querySelector('textarea').value='More details'; submit(dom,reply);
 await waitFor(()=>d.querySelector('#feedback-status').textContent==='Ответ отправлен.');
 assert.deepEqual(JSON.parse(calls.filter(c=>c.url.endsWith('route=feedback')).find(c=>JSON.parse(c.options.body).action==='reply').options.body),{action:'reply',ticketId:ID,body:'More details'});
 moderator=true; d.querySelector('#feedback-refresh').click();
 await waitFor(()=>d.querySelector('#feedback-list select'));
 d.querySelector('#feedback-list select').value='CLOSED'; d.querySelector('#feedback-list > .topic > button').click();
 await waitFor(()=>d.querySelector('#feedback-status').textContent==='Статус изменён.');
 assert.deepEqual(JSON.parse(calls.filter(c=>c.url.endsWith('route=feedback')).find(c=>JSON.parse(c.options.body).action==='status').options.body),{action:'status',ticketId:ID,status:'CLOSED'});
 d.querySelector('#logout').click(); await waitFor(()=>d.querySelector('#feedback').hidden);
 assert.equal(d.querySelector('#feedback-list').textContent,''); assert.equal(d.querySelector('#feedback-body').value,'');
 assert.equal(dom.window.localStorage.length,0); assert.equal(dom.window.sessionStorage.length,0); dom.window.close();
});

test('isolated forum adopts approved sidebar layout without opening login', () => {
 const dom=create(); const d=dom.window.document;
 assert.ok(d.querySelector('.forum-site-shell > .forum-side-menu nav a[href="#forum"]'));
 assert.ok(d.querySelector('.forum-site-shell > .forum-side-chat#local-chat'));
 assert.ok(d.querySelector('main #forum')); assert.ok(d.querySelector('main #account'));
 assert.equal(d.querySelector('#login-fields').disabled,true);
 assert.match(d.querySelector('#local-chat').textContent,/ещё не готово/);
 dom.window.close();
});

test('one page connects one-time binding to site login and authenticated forum using a fake transport',async()=>{
 const dom=create(),d=dom.window.document,api=backend(),calls=[];
 const send=async (url,options)=>{
  calls.push({url,options});
  if(url.endsWith('route=bind')) return response({ok:true});
  return api.send(url,options);
 };
 assert.equal(dom.window.CHRDKPrivateForumStage.start(send),true);
 assert.equal(d.querySelector('#login-totp'),null);
 assert.equal(d.querySelector('#binding-fields').disabled,false);
 d.querySelector('#binding-name').value='Alice'; d.querySelector('#binding-code').value='B'.repeat(32);
 d.querySelector('#binding-password').value='fake-password'; d.querySelector('#binding-confirm').value='fake-password';
 submit(dom,d.querySelector('#binding-form'));
 assert.equal(d.querySelector('#binding-code').value,''); assert.equal(d.querySelector('#binding-password').value,'');
 assert.equal(d.querySelector('#binding-confirm').value,'');
 await waitFor(()=>d.querySelector('#binding-status').textContent.includes('Аккаунт привязан'));
 assert.equal(d.querySelector('#login-name').value,'Alice');
 const binding=calls.find(c=>c.url.endsWith('route=bind'));
 assert.deepEqual(JSON.parse(binding.options.body),{name:'Alice',code:'B'.repeat(32),password:'fake-password'});
 assert.equal(binding.options.headers['X-CSRF-Token'],undefined);
 assert.equal(d.querySelector('#composer').hidden,true); // Binding is not a login.
 d.querySelector('#login-password').value='fake-password'; submit(dom,d.querySelector('#login-form'));
 await waitFor(()=>!d.querySelector('#topic-fields').disabled);
 assert.equal(d.querySelector('#binding-fields').disabled,true);
 d.querySelector('#title').value='Новая идея'; d.querySelector('#body').value='Тестовая публикация';
 submit(dom,d.querySelector('#topic-form'));
 await waitFor(()=>d.querySelector('#forum-status').textContent==='Тема опубликована.');
 const write=calls.find(c=>c.url.endsWith('route=forum'));
 assert.equal(write.options.headers['X-CSRF-Token'],CSRF);
 assert.deepEqual(JSON.parse(write.options.body),{action:'create',category:'DISCUSSION',title:'Новая идея',body:'Тестовая публикация'});
 assert.equal(dom.window.localStorage.length,0); assert.equal(dom.window.sessionStorage.length,0);
 dom.window.close();
});

test('invalid and ambiguous binding clears secrets, never duplicates or reports success',async()=>{
 const dom=create(),d=dom.window.document; let release,bindCalls=0;
 const send=(url)=>{
  if(url.startsWith('/api-https.php?')) return Promise.resolve(response({topics:[],page:1,pages:1}));
  if(url.endsWith('route=bind')) { bindCalls++; return new Promise(resolve=>{release=resolve;}); }
  throw Error('unexpected route');
 };
 dom.window.CHRDKPrivateForumStage.start(send);
 d.querySelector('#binding-name').value='Alice'; d.querySelector('#binding-code').value='C'.repeat(32);
 d.querySelector('#binding-password').value='fake-password'; d.querySelector('#binding-confirm').value='not-the-same';
 submit(dom,d.querySelector('#binding-form')); assert.equal(bindCalls,0); assert.equal(d.querySelector('#binding-password').value,'');
 d.querySelector('#binding-code').value='C'.repeat(32); d.querySelector('#binding-password').value='fake-password'; d.querySelector('#binding-confirm').value='fake-password';
 submit(dom,d.querySelector('#binding-form')); submit(dom,d.querySelector('#binding-form'));
 assert.equal(bindCalls,1); assert.equal(d.querySelector('#binding-fields').disabled,true);
 release(response({ok:false},false));
 await waitFor(()=>d.querySelector('#binding-status').textContent.includes('Не удалось подтвердить'));
 assert.match(d.querySelector('#binding-status').textContent,/Попробуйте войти/);
 assert.equal(d.querySelector('#binding-fields').disabled,false); assert.equal(d.querySelector('#composer').hidden,true);
 assert.doesNotMatch(d.body.textContent,/fake-password|CCCCCCCCCCCC/); dom.window.close();
});

test('binding and login forms do not navigate even when staging is not activated',()=>{
 for(const url of ['https://staging.invalid/','https://chrdk.space/']) {
  const dom=create(url),d=dom.window.document;
  for(const id of ['#binding-form','#login-form']) {
   const event=new dom.window.Event('submit',{bubbles:true,cancelable:true});
   assert.equal(d.querySelector(id).dispatchEvent(event),false);
  }
  assert.equal(d.querySelector('#binding-fields').disabled,true); assert.equal(d.querySelector('#login-fields').disabled,true);
  dom.window.close();
 }
});
