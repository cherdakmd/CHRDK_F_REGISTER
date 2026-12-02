'use strict';
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {readFileSync} = require('node:fs');
const {join} = require('node:path');
const {JSDOM} = require('jsdom');
const html=readFileSync(join(__dirname,'../staging/separate-login.html'),'utf8');
const script=readFileSync(join(__dirname,'../staging/separate-login.js'),'utf8');
function make(url='https://staging.invalid/') {
  const dom=new JSDOM(html,{url,runScripts:'outside-only'}); dom.window.eval(script); return dom;
}
function submit(dom,id) {dom.window.document.querySelector(id).dispatchEvent(new dom.window.Event('submit',{bubbles:true,cancelable:true}));}
function tick() {return new Promise(resolve=>setTimeout(resolve,0));}
const ok=()=>({ok:true,json:async()=>({ok:true})});

test('disabled by default and cannot activate on the public site',()=>{
  for (const url of ['https://chrdk.space/','http://staging.invalid/']) {
    const dom=make(url),d=dom.window.document; let calls=0;
    assert.equal(dom.window.startSeparateLoginTest(()=>{calls++;}),false);
    assert.equal(d.querySelector('#binding-fields').disabled,true); assert.equal(d.querySelector('#login-fields').disabled,true);
    submit(dom,'#binding-form'); submit(dom,'#login-form'); assert.equal(calls,0);
  }
  const dom=make();assert.equal(dom.window.document.querySelector('#binding-fields').disabled,true);
  assert.equal(dom.window.startSeparateLoginTest(null),false);
});
test('binding sends only nickname code and separate password through the injected transport',async()=>{
  const dom=make(),d=dom.window.document, requests=[]; assert.equal(dom.window.startSeparateLoginTest((...a)=>{requests.push(a);return Promise.resolve(ok());}),true);
  d.querySelector('#binding-name').value='Alice'; d.querySelector('#binding-code').value='A'.repeat(32);
  d.querySelector('#binding-password').value='synthetic-site-password'; d.querySelector('#binding-confirm').value='synthetic-site-password';
  submit(dom,'#binding-form');
  assert.equal(d.querySelector('#binding-code').value,''); assert.equal(d.querySelector('#binding-password').value,''); assert.equal(d.querySelector('#binding-confirm').value,'');
  await tick();assert.equal(requests.length,1);assert.equal(requests[0][0],'/api-private.php?route=bind');
  assert.deepEqual(JSON.parse(requests[0][1].body),{name:'Alice',code:'A'.repeat(32),password:'synthetic-site-password'});
  assert.equal(requests[0][1].method,'POST');assert.equal(requests[0][1].referrerPolicy,'no-referrer');
  assert.equal(d.querySelector('#login-name').value,'Alice'); assert.match(d.querySelector('#binding-status').textContent,/привязан/);
});
test('invalid and failed binding clears secrets and does not claim success',async()=>{
  const dom=make(),d=dom.window.document, requests=[];dom.window.startSeparateLoginTest((...a)=>{requests.push(a);return Promise.reject(new Error('network'));});
  d.querySelector('#binding-name').value='Alice'; d.querySelector('#binding-code').value='B'.repeat(32);
  d.querySelector('#binding-password').value='synthetic-site-password'; d.querySelector('#binding-confirm').value='not-matching-password';
  submit(dom,'#binding-form'); assert.equal(requests.length,0); assert.equal(d.querySelector('#binding-code').value,'');
  d.querySelector('#binding-code').value='C'.repeat(32);d.querySelector('#binding-password').value='synthetic-site-password';d.querySelector('#binding-confirm').value='synthetic-site-password';
  submit(dom,'#binding-form');await tick();assert.equal(requests.length,1); assert.match(d.querySelector('#binding-status').textContent,/Не удалось/);
  assert.equal(d.querySelector('#binding-password').value,''); assert.doesNotMatch(d.body.textContent,/synthetic-site-password|CCCCCCCCCCCC/);
});
test('login uses site password with no game TOTP input',async()=>{
  const dom=make(),d=dom.window.document, requests=[];dom.window.startSeparateLoginTest((...a)=>{requests.push(a);return Promise.resolve(ok());});
  assert.equal(d.querySelector('#login-totp'),null);d.querySelector('#login-name').value='Alice';d.querySelector('#login-password').value='synthetic-site-password';
  submit(dom,'#login-form');assert.equal(d.querySelector('#login-password').value,'');await tick();
  assert.equal(requests[0][0],'/api-private.php?route=login'); assert.deepEqual(JSON.parse(requests[0][1].body),{name:'Alice',password:'synthetic-site-password',totp:'',remember:false});
  assert.match(d.querySelector('#login-status').textContent,/Тестовый вход/);
});
