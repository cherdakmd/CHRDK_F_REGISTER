'use strict';
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {spawn} = require('node:child_process');
const net = require('node:net');
const path = require('node:path');
const fs = require('node:fs');
const {JSDOM} = require('jsdom');
const site = path.join(__dirname,'../src/main/resources/site');
const root = path.join(__dirname,'../..');
const delay = ms => new Promise(resolve=>setTimeout(resolve,ms));

test('browser actions reach isolated preview and become readable forum topics', async () => {
 const reservation=net.createServer();
 await new Promise((resolve,reject)=>{reservation.once('error',reject);reservation.listen(0,'127.0.0.1',resolve);});
 const port=reservation.address().port;
 await new Promise(resolve=>reservation.close(resolve));
 const base=`http://127.0.0.1:${port}`;
 const proc=spawn('python3',['web/tools/preview.py','--host','127.0.0.1','--port',String(port),'--interactive-forum'],{cwd:root,stdio:['ignore','pipe','pipe']});
 let dom;
 try {
  let ready=false;
  for(let n=0;n<80;n++) {
   if(proc.exitCode!==null) throw Error(`preview exited: ${proc.exitCode}`);
   try { const response=await fetch(base+'/'); if(response.ok){ready=true;break;} } catch { /* starting */ }
   await delay(50);
  }
  assert.ok(ready,'preview did not start');
  dom=new JSDOM(fs.readFileSync(path.join(site,'index.html'),'utf8'),{url:base+'/',runScripts:'outside-only'});
  dom.window.fetch=(url,options={})=>fetch(base+url,{...options,headers:{...options.headers,...(options.method==='POST'?{Origin:base}:{})}});
  dom.window.eval(fs.readFileSync(path.join(site,'app.js'),'utf8'));
  const doc=dom.window.document;
  for(let n=0;n<80 && doc.querySelector('#forum-demo-editor').hidden;n++) await delay(50);
  assert.equal(doc.querySelector('#forum-demo-editor').hidden,false);
  doc.querySelector('#demo-actor').value='Alice';
  doc.querySelector('#demo-title').value='Настоящая проверка макета';
  doc.querySelector('#demo-body').value='<script>это текст</script>';
  doc.querySelector('#demo-topic-form').dispatchEvent(new dom.window.Event('submit',{bubbles:true,cancelable:true}));
  let topic;
  for(let n=0;n<80;n++) {
   const page=await (await fetch(base+'/api/forum?page=1&sort=recent&category=&q=')).json();
   topic=page.topics.find(t=>t.title==='Настоящая проверка макета');
   if(topic) break;
   await delay(50);
  }
  assert.ok(topic); assert.equal(topic.author,'Alice'); assert.equal(topic.body,'<script>это текст</script>');
  for(let n=0;n<80 && !doc.querySelector('#forum-feed').textContent.includes(topic.title);n++) await delay(50);
  assert.match(doc.querySelector('#forum-feed').textContent,/<script>это текст<\/script>/);
  assert.equal(doc.querySelector('#forum-feed script'),null);
  const card=[...doc.querySelectorAll('.topic-card')].find(node=>node.textContent.includes(topic.title));
  assert.ok(card);
  [...card.querySelectorAll('button')].find(b=>b.textContent==='Ответить').click();
  card.querySelector('textarea').value='Ответ из браузера';
  card.querySelector('form').dispatchEvent(new dom.window.Event('submit',{bubbles:true,cancelable:true}));
  let replies=[];
  for(let n=0;n<80;n++) {
   const page=await (await fetch(base+'/api/forum?page=1&sort=recent&category=&q=')).json();
   replies=page.topics.find(t=>t.id===topic.id)?.replies || [];
   if(replies.length) break;
   await delay(50);
  }
  assert.equal(replies[0]?.body,'Ответ из браузера');
 } finally {
  if(dom) dom.window.close();
  proc.kill('SIGTERM');
 }
});
