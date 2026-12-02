'use strict';
// Real Chromium against a disposable Purpur server and fictional account only.
const {chromium}=require('playwright-core');
const fs=require('node:fs');
const assert=require('node:assert/strict');
const origin=process.argv[2];
if (!/^https:\/\/site\.example\.test:[0-9]{4,5}$/.test(origin || '')) throw Error('Only the disposable test host is allowed');
const executable=process.env.CHROME_BIN || ['/usr/bin/google-chrome','/usr/bin/google-chrome-stable','/usr/bin/chromium','/usr/bin/chromium-browser'].find(fs.existsSync);
if (!executable) throw Error('Chromium not installed');
(async () => {
 const browser=await chromium.launch({executablePath:executable,headless:true,args:['--no-sandbox','--disable-dev-shm-usage','--no-proxy-server','--host-resolver-rules=MAP site.example.test 127.0.0.1']});
 try {
  const context=await browser.newContext({ignoreHTTPSErrors:true});
  const page=await context.newPage();
  const errors=[], responses=[]; page.on('pageerror',error => errors.push(error.message));
  page.on('response',response=>{ const u=new URL(response.url()); if (u.origin===origin) responses.push([u.pathname,response.status()]); });
  await page.goto(origin+'/local-test-forum',{waitUntil:'load',timeout:20000});
  assert.equal(await page.locator('.forum-side-menu').evaluate(el=>getComputedStyle(el).position),'sticky');
  assert.equal(await page.locator('.forum-side-chat').evaluate(el=>getComputedStyle(el).position),'sticky');
  const menu=await page.locator('.forum-side-menu').boundingBox(), main=await page.locator('main').boundingBox(), chat=await page.locator('.forum-side-chat').boundingBox();
  assert.ok(menu.x + menu.width <= main.x + 1 && chat.x >= main.x + main.width - 1);
  assert.equal(await page.evaluate(async()=>{ const r=await fetch('/hero.png'); return r.ok && r.headers.get('content-type').startsWith('image/png'); }),true);
  await page.setViewportSize({width:390,height:844});
  assert.equal(await page.locator('.forum-side-chat').evaluate(el=>getComputedStyle(el).position),'static');
  assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth <= window.innerWidth+1));
  await page.setViewportSize({width:1280,height:720});
  await page.locator('#login-fields:not([disabled])').waitFor();
  await page.locator('#login-name').fill('Alice');
  await page.locator('#login-password').fill('synthetic-secret');
  await page.locator('#login-form button[type=submit]').click();
  await page.locator('#signed-in:not([hidden])').waitFor();
  assert.equal(await page.locator('#player-name').textContent(),'Alice');
  assert.equal(await page.locator('#login-password').inputValue(),'');
  const cookies=await context.cookies(origin);
  const session=cookies.find(cookie=>cookie.name==='__Host-chrdk_session');
  assert.ok(session && session.httpOnly && session.secure && session.sameSite==='Strict');
  await page.locator('#title').fill('Browser synthetic topic');
  await page.locator('#body').fill('Browser synthetic text');
  await page.locator('#topic-form button[type=submit]').click();
  await page.getByText('Тема опубликована.',{exact:true}).waitFor();
  const topic=page.locator('.topic').filter({hasText:'Browser synthetic topic'});
  await topic.locator('.reply-form textarea').fill('Browser synthetic reply');
  await topic.locator('.reply-form button').click();
  await page.getByText('Ответ опубликован.',{exact:true}).waitFor();
  await page.locator('#feedback-body').fill('Browser synthetic private appeal');
  await page.locator('#feedback-form button[type=submit]').click();
  await page.getByText('Обращение отправлено.',{exact:true}).waitFor();
  await page.locator('#feedback-list').getByText('Browser synthetic private appeal',{exact:true}).waitFor();
  assert.equal(await page.locator('#topics').getByText('Browser synthetic private appeal',{exact:true}).count(),0);
  await page.reload({waitUntil:'load'});
  await page.locator('#restore:not([disabled])').click();
  await page.locator('#signed-in:not([hidden])').waitFor();
  await page.locator('#feedback-refresh').click();
  await page.locator('#feedback-list').getByText('Browser synthetic private appeal',{exact:true}).waitFor();
  await page.locator('#logout').click();
  try { await page.getByText('Вы вышли.',{exact:true}).waitFor(); }
  catch (error) { console.error('Synthetic account status:',await page.locator('#account-status').textContent(),'HTTP statuses:',responses.slice(-20)); throw error; }
  assert.equal((await context.cookies(origin)).some(cookie=>cookie.name==='__Host-chrdk_session'),false);
  assert.deepEqual(errors,[]);
  await context.close();
  console.log('Real browser: login, topic, reply, private appeal, refresh, logout passed.');
 } finally { await browser.close(); }
})().catch(error=>{ console.error(error); process.exitCode=1; });
