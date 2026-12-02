'use strict';
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {JSDOM} = require('jsdom');
const fs = require('node:fs');
const path = require('node:path');
const dir = path.join(__dirname, '../src/main/resources/site');
const html = fs.readFileSync(path.join(dir, 'index.html'), 'utf8');
const js = fs.readFileSync(path.join(dir, 'app.js'), 'utf8');
function forumPage(data,url) {
 if (!data || data.available === false || !Array.isArray(data.topics)) return data;
 const params=new URL(url,'https://preview.example').searchParams, q=(params.get('q')||'').trim().toLowerCase(), category=params.get('category')||'', sort=params.get('sort')||'recent';
 const topics=data.topics.slice().reverse().filter(t=>t && (!category || t.category===category) && (!q || [t.title,t.body,t.author,...(t.replies||[]).flatMap(r=>r ? [r.author,r.body] : [])].some(v=>typeof v==='string' && v.toLowerCase().includes(q))));
 topics.sort((a,b)=> {
  const pin=Number(!!b.pinned)-Number(!!a.pinned); if(pin) return pin;
  const ad=Date.parse(a.createdAt)||0, bd=Date.parse(b.createdAt)||0;
  if(sort==='replies') return (b.replies||[]).length-(a.replies||[]).length || bd-ad;
  return sort==='oldest'?ad-bd:bd-ad;
 });
 const pages=Math.max(1,Math.ceil(topics.length/10)), page=Math.min(Number(params.get('page')||1),pages);
 return {topics:topics.slice((page-1)*10,page*10),demo:data.demo,totalTopics:data.topics.length,totalMatches:topics.length,pages,page,pageSize:10};
}
async function setup(fetch, rawForum=false, beforeEval=()=>{}) {
 const dom = new JSDOM(html, {url:'https://preview.example/', runScripts:'outside-only'});
 beforeEval(dom.window);
 dom.window.fetch = async (url, options) => {
  if (!rawForum && url.startsWith('/api/forum?')) {
   const result=await fetch('/api/forum',options);
   if(!result.ok) return result;
   const data=await result.json();
   return {ok:true,json:async()=>forumPage(data,url)};
  }
  return fetch(url,options);
 };
 dom.window.eval(js);
 await new Promise(r => setTimeout(r, 30));
 return dom;
}
test('site does not advertise a future VK integration', () => {
 const dom = new JSDOM(html, {url:'https://preview.example/'});
 assert.doesNotMatch(dom.window.document.body.textContent, /\bVK\b|ВКонтакте|\/vk\b/i);
 dom.window.close();
});
test('stable news uses text nodes and ignores prereleases and unsafe links', async () => {
 const dom = await setup(async () => ({ok:true,json:async()=>({releases:[
  {title:'Test',url:'https://github.com/cherdakmd/CHRDK_F_REGISTER/releases/tag/rc.63',prerelease:true,publishedAt:'2026-01-01T00:00:00Z'},
  {title:'<img src=x onerror=alert(1)>',url:'https://github.com/cherdakmd/CHRDK_F_REGISTER/releases/tag/v1',prerelease:false,publishedAt:'2026-01-01T00:00:00Z'},
  {title:'Bad',url:'https://evil.invalid/a',prerelease:false,publishedAt:''}
 ]})}));
 const feed=dom.window.document.querySelector('#news-feed');
 assert.equal(feed.querySelectorAll('.news-card').length,1);
 assert.equal(feed.querySelector('h3').textContent, '<img src=x onerror=alert(1)>');
 assert.equal(feed.querySelector('h3 img'), null);
 assert.equal(feed.querySelector('.badge').textContent, 'РЕЛИЗ');
 assert.match(feed.querySelector('a').href, /^https:\/\/github\.com\//);
 dom.window.close();
});
test('news reports stale snapshots without hiding valid releases', async () => {
 const dom=await setup(async url=>({ok:true,json:async()=>url==='/api/news' ? {status:'stale', releases:[
  {title:'Стабильный',url:'https://github.com/cherdakmd/CHRDK_F_REGISTER/releases/tag/v1',prerelease:false}
 ]} : {available:false}}));
 assert.match(dom.window.document.querySelector('#news-status').textContent,/могут устареть/);
 assert.equal(dom.window.document.querySelectorAll('#news-feed .news-card').length,1);
 dom.window.close();
});
test('news distinguishes disabled, loading, empty, unavailable and stale-empty states', async () => {
 for (const [status,text] of [['disabled',/отключены/],['loading',/загружаются/],['ready',/Нет подходящих релизов/],['unavailable',/временно недоступны/],['stale',/Нет сохранённых релизов/]]) {
  const dom=await setup(async url=>({ok:true,json:async()=>url==='/api/news'? {status,releases:[]} : {available:false}}));
  assert.match(dom.window.document.querySelector('#news-feed').textContent,text,status);
  if(status==='stale') assert.match(dom.window.document.querySelector('#news-status').textContent,/могут устареть/);
  dom.window.close();
 }
});
test('news rejects deceptive URLs before applying the card limit', async () => {
 const dom=await setup(async url=>({ok:true,json:async()=>url==='/api/news'? {status:'ready',releases:[
  {title:'port',url:'https://github.com:444/cherdakmd/CHRDK_F_REGISTER/releases/tag/v1',prerelease:false},
  {title:'userinfo',url:'https://name@github.com/cherdakmd/CHRDK_F_REGISTER/releases/tag/v1',prerelease:false},
  {title:'query',url:'https://github.com/cherdakmd/CHRDK_F_REGISTER/releases/tag/v1?x=1',prerelease:false},
  {title:'good',url:'https://github.com/cherdakmd/CHRDK_F_REGISTER/releases/tag/v1',prerelease:false}
 ]} : {available:false}}));
 const cards=dom.window.document.querySelectorAll('#news-feed .news-card');
 assert.equal(cards.length,1); assert.equal(cards[0].querySelector('h3').textContent,'good');
 dom.window.close();
});
test('without news backend, it does not invent content; unavailable features explain state', async () => {
 const dom=await setup(async()=>{ throw new Error('offline'); });
 assert.match(dom.window.document.querySelector('#news-feed').textContent, /временно недоступны/);
 dom.window.document.querySelector('.disabled-action').click();
 assert.equal(dom.window.document.querySelector('#notice').hidden,false);
 assert.match(dom.window.document.querySelector('#notice').textContent,/после безопасного подключения входа/);
 assert.equal(dom.window.document.querySelectorAll('input[type=password]').length, 0);
 dom.window.close();
});

test('new Java server address is shown and copied, including clipboard fallback', async () => {
 const dom=await setup(async url=>({ok:true,json:async()=>url==='/api/forum'?{topics:[]}:{releases:[]}}));
 const doc=dom.window.document, status=doc.querySelector('#copy-status');
 assert.equal(status.textContent,'mc.chrdk.space');
 let copied='';
 Object.defineProperty(dom.window.navigator,'clipboard',{value:{writeText:async value=>{copied=value;}},configurable:true});
 doc.querySelector('#copy-ip').click(); await new Promise(resolve=>setTimeout(resolve,0));
 assert.equal(copied,'mc.chrdk.space'); assert.match(status.textContent,/mc\.chrdk\.space/);
 Object.defineProperty(dom.window.navigator,'clipboard',{value:{writeText:async()=>{throw new Error('denied');}},configurable:true});
 doc.querySelector('#copy-ip').click(); await new Promise(resolve=>setTimeout(resolve,0));
 assert.equal(status.textContent,'Адрес сервера: mc.chrdk.space'); dom.window.close();
});

const waitForForum = () => new Promise(resolve => setTimeout(resolve, 310));
test('forum is read only and renders user content as text, not markup', async () => {
 const dom=await setup(async url => ({ok:true,json:async()=>url==='/api/forum' ? {topics:[{title:'<img src=x>',body:'<script>alert(1)</script>',author:'Alice',createdAt:'2026-01-01T00:00:00Z',replies:[{author:'Bob',body:'<b>hello</b>'}]}]} : {releases:[]}}));
 const forum=dom.window.document.querySelector('#forum-feed');
 assert.equal(forum.querySelectorAll('.topic-card').length,1);
 assert.equal(forum.querySelector('h3').textContent,'<img src=x>'); assert.equal(forum.querySelector('h3 img'),null);
 assert.equal(forum.querySelector('.topic-body').textContent,'<script>alert(1)</script>'); assert.equal(forum.querySelector('.topic-body script'),null);
 assert.equal(forum.querySelector('.topic-reply p').textContent,'<b>hello</b>'); assert.equal(forum.querySelector('.topic-reply p b'),null);
 assert.equal(dom.window.document.querySelectorAll('input[type=password]').length,0); dom.window.close();
});

test('forum sends filters to server and renders results returned', async () => {
 const topics=[{title:'Домик',body:'forest',author:'Alice',category:'BUILDS',pinned:true,closed:true,replies:[]},
 {title:'Идея',body:'another',author:'Bob',category:'IDEAS',replies:[]}];
 const dom=await setup(async url=>({ok:true,json:async()=>url==='/api/forum'?{topics}:{releases:[]}}));
 const doc=dom.window.document;
 assert.match(doc.querySelector('.topic-card').textContent,/Закреплено/); assert.match(doc.querySelector('.topic-card').textContent,/Закрыто/);
 const search=doc.querySelector('#forum-search'); search.value='alice'; search.dispatchEvent(new dom.window.Event('input')); await waitForForum();
 assert.equal(doc.querySelectorAll('.topic-card').length,1); assert.match(doc.querySelector('.topic-card').textContent,/Домик/);
 const category=doc.querySelector('#forum-category'); category.value='IDEAS'; category.dispatchEvent(new dom.window.Event('change')); await waitForForum();
 assert.equal(doc.querySelectorAll('.topic-card').length,0); assert.match(doc.querySelector('#forum-feed').textContent,/Ничего не найдено/);
 search.value=''; search.dispatchEvent(new dom.window.Event('input')); await waitForForum();
 assert.equal(doc.querySelectorAll('.topic-card').length,1); assert.match(doc.querySelector('.topic-card').textContent,/Идея/);
 assert.match(doc.querySelector('#forum-filter-status').textContent,/1 из 2/); dom.window.close();
});

test('forum pages and searches beyond the former 50-topic limit', async () => {
 const topics=Array.from({length:63},(_,i)=>({title:`Тема ${i}`,body:'Текст',author:'Alice',category:i%2?'IDEAS':'BUILDS',
  pinned:i===0,createdAt:new Date(Date.UTC(2026,0,1,0,0,i)).toISOString(),replies:i===1?[{author:'Bob',body:'особый ответ'}]:[]}));
 const dom=await setup(async url=>({ok:true,json:async()=>url==='/api/forum'?{topics}:{releases:[]}}));
 const doc=dom.window.document, cards=()=>[...doc.querySelectorAll('#forum-feed .topic-card')];
 assert.equal(cards().length,10); assert.match(cards()[0].textContent,/Тема 0/); assert.match(cards()[1].textContent,/Тема 62/);
 assert.match(doc.querySelector('#forum-filter-status').textContent,/63 из 63/);
 assert.equal(doc.querySelector('#forum-pages').hidden,false); assert.equal(doc.querySelector('#forum-prev').disabled,true);
 doc.querySelector('#forum-next').click(); await waitForForum(); assert.match(doc.querySelector('#forum-page-label').textContent,/Страница 2 из 7/);
 const sort=doc.querySelector('#forum-sort'); sort.value='oldest'; sort.dispatchEvent(new dom.window.Event('change')); await waitForForum();
 assert.match(doc.querySelector('#forum-page-label').textContent,/Страница 1 из 7/);
 assert.match(cards()[0].textContent,/Тема 0/); assert.match(cards()[1].textContent,/Тема 1/);
 sort.value='replies'; sort.dispatchEvent(new dom.window.Event('change')); await waitForForum();
 assert.match(cards()[0].textContent,/Тема 0/); assert.match(cards()[1].textContent,/Тема 1/);
 const search=doc.querySelector('#forum-search'); search.value='особый ответ'; search.dispatchEvent(new dom.window.Event('input')); await waitForForum();
 assert.equal(cards().length,1); assert.match(cards()[0].textContent,/Тема 1/); assert.equal(doc.querySelector('#forum-pages').hidden,true);
 doc.querySelector('#forum-category').value='BUILDS'; doc.querySelector('#forum-category').dispatchEvent(new dom.window.Event('change')); await waitForForum();
 assert.equal(cards().length,0); assert.match(doc.querySelector('#forum-feed').textContent,/Ничего не найдено/); dom.window.close();
});

test('fictional preview forum is clearly labelled and normal forum is not', async () => {
 const topic={title:'Демонстрационная тема',body:'Пример',author:'Demo',replies:[]};
 for (const demo of [true,false]) {
  const dom=await setup(async url=>({ok:true,json:async()=>url==='/api/forum'?{topics:[topic],demo}:{releases:[]}}));
  const banner=dom.window.document.querySelector('#forum-demo'); assert.equal(banner.hidden,!demo);
  if (demo) assert.match(banner.textContent,/не настоящие публикации/); dom.window.close();
 }
});

test('late search response cannot overwrite a newer filter', async () => {
 let resolveOld;
 const page=(title)=>({topics:[{title,body:'текст',author:'Alice',replies:[]}],totalTopics:1,totalMatches:1,pages:1,page:1});
 const fetch=async url=>{
  if (!url.startsWith('/api/forum?')) return {ok:true,json:async()=>({releases:[]})};
  const query=new URL(url,'https://preview.example').searchParams.get('q');
  if(query==='старый') return new Promise(resolve=>{resolveOld=()=>resolve({ok:true,json:async()=>page('Старый')});});
  return {ok:true,json:async()=>page(query==='новый'?'Новый':'Начало')};
 };
 const dom=await setup(fetch,true); const search=dom.window.document.querySelector('#forum-search');
 search.value='старый'; search.dispatchEvent(new dom.window.Event('input')); await waitForForum();
 assert.equal(typeof resolveOld,'function');
 search.value='новый'; search.dispatchEvent(new dom.window.Event('input')); await waitForForum();
 assert.match(dom.window.document.querySelector('#forum-feed').textContent,/Новый/);
 resolveOld(); await waitForForum();
 assert.match(dom.window.document.querySelector('#forum-feed').textContent,/Новый/); dom.window.close();
});

test('chat without visibility support is manual, explicit about unavailability and does not send messages', async () => {
 let chatCalls=0;
 const dom=await setup(async url=>{
  if(url==='/api/chat') {chatCalls++; return {ok:false};}
  return {ok:true,json:async()=>url==='/api/forum'?{topics:[]}:{releases:[]}};
 });
 const doc=dom.window.document;
 assert.equal(doc.querySelector('#forum-demo-editor').hidden,true);
 assert.match(doc.querySelector('#chat-status').textContent,/не подключён/);
 assert.equal(chatCalls,0);
 assert.equal(doc.querySelectorAll('#chat input, #chat textarea').length,0);
 doc.querySelector('#chat-refresh').click(); await new Promise(resolve=>setTimeout(resolve,20));
 assert.equal(chatCalls,1);
 assert.match(doc.querySelector('#chat-status').textContent,/недоступен/);
 assert.equal(doc.querySelector('#chat-refresh').disabled,false);
 dom.window.close();
});

test('chat renders valid messages as plain text and rejects malformed snapshots', async () => {
 let payload={available:true,messages:[{playerName:'Alice',text:'<img src=x onerror=alert(1)> Привет'}]}, options;
 const dom=await setup(async (url, opts)=>{
  if(url==='/api/chat') {options=opts; return {ok:true,json:async()=>payload};}
  return {ok:true,json:async()=>url==='/api/forum'?{topics:[]}:{releases:[]}};
 });
 const doc=dom.window.document, button=doc.querySelector('#chat-refresh'), feed=doc.querySelector('#chat-feed');
 button.click(); await new Promise(resolve=>setTimeout(resolve,20));
 assert.equal(options.credentials,'omit'); assert.equal(options.cache,'no-store');
 assert.match(feed.textContent,/Alice/); assert.match(feed.textContent,/<img src=x onerror=alert\(1\)>/);
 assert.equal(feed.querySelector('img'),null);
 payload={available:true,messages:[{playerName:'<b>Alice</b>',text:'bad'}]};
 button.click(); await new Promise(resolve=>setTimeout(resolve,20));
 assert.equal(feed.childElementCount,0); assert.match(doc.querySelector('#chat-status').textContent,/недоступен/);
 payload={available:true,messages:[]};
 button.click(); await new Promise(resolve=>setTimeout(resolve,20));
 assert.match(doc.querySelector('#chat-status').textContent,/Пока нет сообщений/);
 dom.window.close();
});

test('forum displays only valid public reaction counts, never a fake like action', async () => {
 const topics=[{title:'Тема',body:'текст',author:'Alice',likes:3,replies:[
  {author:'Bob',body:'ответ',likes:2},{author:'Carol',body:'ещё ответ',likes:'<img src=x>'}]},
  {title:'Старый ответ API',body:'текст',author:'Bob',replies:[]}];
 const dom=await setup(async url=>({ok:true,json:async()=>url==='/api/forum'?{topics}:{releases:[]}}));
 const doc=dom.window.document;
 const card=[...doc.querySelectorAll('.topic-card')].find(node=>node.querySelector('h3').textContent==='Тема');
 assert.equal(card.querySelector('.topic-meta .like-count').textContent,'♥ Нравится: 3');
 assert.equal(card.querySelectorAll('.topic-reply .like-count').length,1);
 assert.equal(card.querySelector('.topic-reply .like-count').textContent,'♥ Нравится: 2');
 assert.equal(card.querySelector('img'),null); assert.equal(card.querySelector('button'),null);
 const legacy=[...doc.querySelectorAll('.topic-card')].find(node=>node.querySelector('h3').textContent==='Старый ответ API');
 assert.equal(legacy.querySelector('.like-count'),null); dom.window.close();
});

test('interactive forum appears only in fictional preview and sends no credentials', async () => {
 const id='11111111-1111-4111-8111-111111111111';
 let topics=[{id,title:'Пример',body:'Текст',author:'Demo',category:'DISCUSSION',createdAt:'2026-01-01',replies:[],likes:0}];
 const calls=[];
 const dom=await setup(async (url,options)=>{
  if(url==='/api/forum-demo') {
   calls.push({options,data:JSON.parse(options.body)}); const v=calls.at(-1).data;
   if(v.action==='create') topics.push({id:'22222222-2222-4222-8222-222222222222',author:v.actor,title:v.title,body:v.body,category:v.category,createdAt:'2026-02-01',replies:[],likes:0});
   if(v.action==='reply') topics[0].replies.push({author:v.actor,body:v.body});
   if(v.action==='edit') {topics[0].title=v.title; topics[0].body=v.body;}
   if(v.action==='like') topics[0].likes=1;
   if(v.action==='delete') topics=topics.filter(item=>item.id!==v.id);
   return {ok:true};
  }
  if(url.startsWith('/api/forum?')) return {ok:true,json:async()=>({topics,totalTopics:topics.length,totalMatches:topics.length,pages:1,page:1,demo:true,interactiveDemo:true})};
  return {ok:true,json:async()=>({releases:[]})};
 },true);
 const doc=dom.window.document, tick=()=>new Promise(resolve=>setTimeout(resolve,30));
 assert.equal(doc.querySelector('#forum-demo-editor').hidden,false);
 assert.match(doc.querySelector('#forum-demo-editor').textContent,/не действующий форум/);
 doc.querySelector('#demo-title').value='Новая тема'; doc.querySelector('#demo-body').value='Привет';
 doc.querySelector('#demo-topic-form').dispatchEvent(new dom.window.Event('submit',{bubbles:true,cancelable:true})); await tick();
 assert.equal(calls.at(-1).data.action,'create'); assert.match(doc.querySelector('#forum-feed').textContent,/Новая тема/);
 assert.equal(calls[0].options.credentials,'omit'); assert.equal(calls[0].options.headers['Content-Type'],'application/json');
 let card=doc.querySelector('.topic-card');
 [...card.querySelectorAll('button')].find(b=>b.textContent==='Ответить').click();
 card.querySelector('textarea').value='Ответ'; card.querySelector('form').dispatchEvent(new dom.window.Event('submit',{bubbles:true,cancelable:true})); await tick();
 assert.equal(calls.at(-1).data.action,'reply'); assert.match(doc.querySelector('#forum-feed').textContent,/Ответ/);
 card=doc.querySelector('.topic-card'); [...card.querySelectorAll('button')].find(b=>b.textContent==='Изменить').click();
 card.querySelector('input').value='Изменённая тема'; card.querySelector('form').dispatchEvent(new dom.window.Event('submit',{bubbles:true,cancelable:true})); await tick();
 assert.equal(calls.at(-1).data.action,'edit'); assert.match(doc.querySelector('#forum-feed').textContent,/Изменённая тема/);
 card=doc.querySelector('.topic-card'); [...card.querySelectorAll('button')].find(b=>b.textContent.includes('Нравится')).click(); await tick();
 assert.equal(calls.at(-1).data.action,'like');
 dom.window.confirm=()=>true; card=doc.querySelector('.topic-card'); [...card.querySelectorAll('button')].find(b=>b.textContent==='Удалить').click(); await tick();
 assert.equal(calls.at(-1).data.action,'delete'); assert.doesNotMatch(doc.querySelector('#forum-feed').textContent,/Изменённая тема/);
 doc.querySelector('#demo-actor').value='Bob'; doc.querySelector('#demo-actor').dispatchEvent(new dom.window.Event('change')); await tick();
 assert.equal([...doc.querySelectorAll('.topic-card button')].some(b=>b.textContent==='Изменить'),false);
 dom.window.close();
});

test('redesign keeps motion optional and clearly labels unavailable community features', () => {
 const css=fs.readFileSync(path.join(dir,'style.css'),'utf8');
 const dom=new JSDOM(html, {url:'https://preview.example/'});
 assert.match(css,/@media\s*\(prefers-reduced-motion:\s*reduce\)/);
 assert.ok(dom.window.document.querySelector('.fireflies[aria-hidden="true"]'));
 assert.ok(dom.window.document.querySelector('.hero-image').getAttribute('alt') === '');
 assert.match(dom.window.document.querySelector('.preview-note').textContent,/ТОЛЬКО ПРОСМОТР/);
 assert.match(dom.window.document.querySelector('#chat-status').textContent,/не подключён/);
 assert.ok(dom.window.document.querySelector('#forum-feed'));
 dom.window.close();
});

test('game chat and navigation are separate side panels without duplicate controls', () => {
 const dom=new JSDOM(html, {url:'https://preview.example/'}), doc=dom.window.document;
 const shell=doc.querySelector('.site-shell');
 assert.ok(shell); assert.equal(shell.querySelectorAll('#chat').length,1);
 assert.equal(shell.querySelector('#chat').tagName,'ASIDE');
 assert.equal(shell.querySelectorAll('#chat-refresh').length,1);
 assert.ok(shell.querySelector('header nav[aria-label] a[href="#chat"]'));
 assert.ok(shell.querySelector('main #forum'));
 assert.equal(shell.querySelector('main #chat'),null);
 dom.window.close();
});


test('live chat refreshes only when visible and stops after a failure', async () => {
 let callback, calls=0, pendingTimer=null, hidden=false, ready=true;
 const dom=await setup(async url=>{
   if(url==='/api/chat') {calls++; return ready ? {ok:true,json:async()=>({available:true,messages:[]})} : {ok:false};}
   return {ok:true,json:async()=>url==='/api/forum' ? {topics:[]} : {releases:[]}};
 },false, win=>{
   Object.defineProperty(win.document,'hidden',{get:()=>hidden,configurable:true});
   win.IntersectionObserver=class { constructor(fn) {callback=fn;} observe() {} };
   const oldSet=win.setTimeout.bind(win), oldClear=win.clearTimeout.bind(win);
   win.setTimeout=(fn,ms)=>ms===30000 ? (pendingTimer=fn, 98765) : oldSet(fn,ms);
   win.clearTimeout=id=>{if(id===98765) pendingTimer=null; else oldClear(id);};
 });
 const doc=dom.window.document, chat=doc.getElementById('chat');
 const tick=()=>new Promise(resolve=>setTimeout(resolve,20));
 assert.equal(calls,0);
 callback([{target:chat,isIntersecting:true}]); await tick();
 assert.equal(calls,1); assert.equal(typeof pendingTimer,'function');
 let next=pendingTimer; pendingTimer=null; next(); await tick();
 assert.equal(calls,2); assert.equal(typeof pendingTimer,'function');
 hidden=true; doc.dispatchEvent(new dom.window.Event('visibilitychange'));
 assert.equal(pendingTimer,null);
 hidden=false; doc.dispatchEvent(new dom.window.Event('visibilitychange')); await tick();
 assert.equal(calls,3); assert.equal(typeof pendingTimer,'function');
 callback([{target:chat,isIntersecting:false}]); assert.equal(pendingTimer,null);
 ready=false; callback([{target:chat,isIntersecting:true}]); await tick();
 assert.equal(calls,4); assert.equal(pendingTimer,null);
 assert.match(doc.querySelector('#chat-status').textContent,/недоступен/);
 doc.querySelector('#chat-refresh').click(); await tick(); assert.equal(calls,5);
 dom.window.close();
});

test('chat has a finite request deadline and recovers manual refresh after an abort', async () => {
 let timeout, aborted=false;
 const dom=await setup(async (url,options)=>{
   if(url==='/api/chat') return new Promise((resolve,reject)=>options.signal.addEventListener('abort',()=>{aborted=true; reject(new Error('abort'));}));
   return {ok:true,json:async()=>url==='/api/forum' ? {topics:[]} : {releases:[]}};
 },false,win=>{
   const old=win.setTimeout.bind(win), clear=win.clearTimeout.bind(win);
   win.setTimeout=(fn,ms)=>ms===8000 ? (timeout=fn,98764) : old(fn,ms);
   win.clearTimeout=id=>{if(id===98764) timeout=null; else clear(id);};
 });
 const button=dom.window.document.getElementById('chat-refresh');
 button.click(); assert.equal(button.disabled,true); assert.equal(typeof timeout,'function');
 timeout(); await new Promise(resolve=>setTimeout(resolve,20));
 assert.equal(aborted,true); assert.equal(button.disabled,false);
 assert.match(dom.window.document.getElementById('chat-status').textContent,/недоступен/);
 dom.window.close();
});
