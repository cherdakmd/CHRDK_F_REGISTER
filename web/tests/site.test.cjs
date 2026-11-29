'use strict';
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {JSDOM} = require('jsdom');
const fs = require('node:fs');
const path = require('node:path');
const dir = path.join(__dirname, '../src/main/resources/site');
const html = fs.readFileSync(path.join(dir, 'index.html'), 'utf8');
const js = fs.readFileSync(path.join(dir, 'app.js'), 'utf8');
async function setup(fetch) {
 const dom = new JSDOM(html, {url:'https://preview.example/', runScripts:'outside-only'});
 dom.window.fetch = fetch;
 dom.window.eval(js);
 await new Promise(r => setTimeout(r, 30));
 return dom;
}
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

test('forum is read only and renders user content as text, not markup', async () => {
 const dom=await setup(async url => ({ok:true,json:async()=>url==='/api/forum' ? {topics:[{title:'<img src=x>',body:'<script>alert(1)</script>',author:'Alice',createdAt:'2026-01-01T00:00:00Z',replies:[{author:'Bob',body:'<b>hello</b>'}]}]} : {releases:[]}}));
 const forum=dom.window.document.querySelector('#forum-feed');
 assert.equal(forum.querySelectorAll('.topic-card').length,1);
 assert.equal(forum.querySelector('h3').textContent,'<img src=x>');
 assert.equal(forum.querySelector('h3 img'),null);
 assert.equal(forum.querySelector('.topic-body').textContent,'<script>alert(1)</script>');
 assert.equal(forum.querySelector('.topic-body script'),null);
 assert.equal(forum.querySelector('.topic-reply p').textContent,'<b>hello</b>');
 assert.equal(forum.querySelector('.topic-reply p b'),null);
 assert.equal(dom.window.document.querySelectorAll('input[type=password]').length,0);
 dom.window.close();
});


test('forum search filters loaded text and displays category flags safely', async () => {
 const dom=await setup(async url => ({ok:true,json:async()=>url==='/api/forum' ? {topics:[
  {title:'Домик',body:'forest',author:'Alice',category:'BUILDS',pinned:true,closed:true,replies:[]},
  {title:'Идея',body:'another',author:'Bob',category:'IDEAS',replies:[]}
 ]} : {releases:[]}}));
 const cards=dom.window.document.querySelectorAll('.topic-card');
 assert.match(cards[0].textContent,/Постройки/); assert.match(cards[0].textContent,/Закреплено/); assert.match(cards[0].textContent,/Закрыто/);
 const search=dom.window.document.querySelector('#forum-search'); search.value='alice'; search.dispatchEvent(new dom.window.Event('input'));
 assert.equal(cards[0].hidden,false); assert.equal(cards[1].hidden,true);
 search.value=''; search.dispatchEvent(new dom.window.Event('input')); assert.equal(cards[1].hidden,false);
 dom.window.close();
});


test('forum categories combine with search and announce an empty result', async () => {
 const dom=await setup(async url => ({ok:true,json:async()=>url==='/api/forum' ? {topics:[
  {title:'Постройка Алисы',body:'Дерево',author:'Alice',category:'BUILDS',replies:[]},
  {title:'Вопрос',body:'Дерево',author:'Bob',category:'QUESTIONS',replies:[]},
  {title:'Жалоба',body:'Честная игра',author:'Carol',category:'COMPLAINTS',replies:[]}
 ]} : {releases:[]}}));
 const document=dom.window.document, cards=document.querySelectorAll('.topic-card');
 const select=document.querySelector('#forum-category'), search=document.querySelector('#forum-search'), status=document.querySelector('#forum-filter-status');
 select.value='QUESTIONS'; select.dispatchEvent(new dom.window.Event('change'));
 assert.equal(cards[0].hidden,true); assert.equal(cards[1].hidden,false); assert.equal(cards[2].hidden,true);
 assert.match(status.textContent,/1 из 3/);
 search.value='несуществующее'; search.dispatchEvent(new dom.window.Event('input'));
 assert.equal(cards[1].hidden,true); assert.match(status.textContent,/ничего не найдено/);
 search.value='ДЕРЕВО'; search.dispatchEvent(new dom.window.Event('input'));
 assert.equal(cards[1].hidden,false); assert.equal(cards[0].hidden,true);
 select.value=''; select.dispatchEvent(new dom.window.Event('change')); assert.equal(cards[0].hidden,false);
 dom.window.close();
});

test('forum sorts and paginates loaded topics and explains truncation', async () => {
 const topics=Array.from({length:23},(_,i)=>({title:`Тема ${i}`,body:'Текст',author:'Alice',category:i%2?'IDEAS':'BUILDS',
  pinned:i===0,createdAt:new Date(Date.UTC(2026,0,1,0,0,i)).toISOString(),replies:i===1?[{author:'Bob',body:'особый ответ'}]:[]}));
 const dom=await setup(async url=>({ok:true,json:async()=>url==='/api/forum'?{topics,totalTopics:80}:{releases:[]}}));
 const doc=dom.window.document, cards=()=>[...doc.querySelectorAll('#forum-feed .topic-card')], visible=()=>cards().filter(card=>!card.hidden);
 assert.equal(visible().length,10); assert.match(visible()[0].textContent,/Тема 0/); assert.match(visible()[1].textContent,/Тема 22/);
 assert.match(doc.querySelector('#forum-filter-status').textContent,/Загружено 23 из 80/);
 assert.equal(doc.querySelector('#forum-pages').hidden,false); assert.equal(doc.querySelector('#forum-prev').disabled,true);
 doc.querySelector('#forum-next').click(); assert.match(doc.querySelector('#forum-page-label').textContent,/Страница 2 из 3/);
 assert.equal(visible().length,10); doc.querySelector('#forum-next').click(); assert.equal(visible().length,3);
 assert.equal(doc.querySelector('#forum-next').disabled,true);
 const sort=doc.querySelector('#forum-sort'); sort.value='oldest'; sort.dispatchEvent(new dom.window.Event('change'));
 assert.match(doc.querySelector('#forum-page-label').textContent,/Страница 1 из 3/);
 assert.match(visible()[0].textContent,/Тема 0/); assert.match(visible()[1].textContent,/Тема 1/);
 sort.value='replies'; sort.dispatchEvent(new dom.window.Event('change'));
 assert.match(visible()[0].textContent,/Тема 0/); assert.match(visible()[1].textContent,/Тема 1/);
 const search=doc.querySelector('#forum-search'); search.value='особый ответ'; search.dispatchEvent(new dom.window.Event('input'));
 assert.equal(visible().length,1); assert.match(visible()[0].textContent,/Тема 1/);
 assert.equal(doc.querySelector('#forum-pages').hidden,true);
 doc.querySelector('#forum-category').value='BUILDS'; doc.querySelector('#forum-category').dispatchEvent(new dom.window.Event('change'));
 assert.equal(visible().length,0); assert.match(doc.querySelector('#forum-filter-status').textContent,/ничего не найдено/);
 dom.window.close();
});

test('fictional preview forum is clearly labelled and normal forum is not', async () => {
 const topic={title:'Демонстрационная тема',body:'Пример',author:'Demo',replies:[]};
 for (const demo of [true,false]) {
  const dom=await setup(async url=>({ok:true,json:async()=>url==='/api/forum'?{topics:[topic],demo}:{releases:[]}}));
  const banner=dom.window.document.querySelector('#forum-demo');
  assert.equal(banner.hidden,!demo);
  if (demo) assert.match(banner.textContent,/не настоящие публикации/);
  dom.window.close();
 }
});
