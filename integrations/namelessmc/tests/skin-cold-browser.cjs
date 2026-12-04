// Real browser + real PHP image handler/cache; identity and texture origin are mocked.
const { chromium } = require('../../../web/node_modules/playwright-core');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const net = require('node:net');
const {spawn} = require('node:child_process');
const assert = require('node:assert/strict');
const [namelessRoot, pngPath] = process.argv.slice(2);
const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'chrdk-skin-browser-'));
const reserve = () => new Promise((resolve, reject) => {
  const socket = net.createServer(); socket.on('error', reject);
  socket.listen(0, '127.0.0.1', () => { const port=socket.address().port; socket.close(() => resolve(port)); });
});
const ready = async (port, child) => {
  for (let i=0;i<100;i++) {
    if (child.exitCode !== null) throw new Error('PHP fixture server exited');
    const ok=await new Promise(resolve => {
      const s=net.connect(port, '127.0.0.1');
      s.on('connect', () => {s.destroy(); resolve(true);});
      s.on('error', () => resolve(false));
    });
    if (ok) return;
    await new Promise(resolve => setTimeout(resolve, 50));
  }
  throw new Error('PHP fixture server did not start');
};
(async () => {
  const port=await reserve();
  const fixture=path.resolve('integrations/namelessmc/tests/skin-load-fixture.php');
  const child=spawn('php', ['-S', `127.0.0.1:${port}`, fixture], {
    env: {...process.env, NAMELESS_TEST_ROOT:namelessRoot, CHRDK_FIXTURE_DIR:tmp, CHRDK_FIXTURE_PNG:pngPath, PHP_CLI_SERVER_WORKERS:'4'},
    stdio: 'ignore', detached:true,
  });
  let browser;
  try {
    await ready(port,child);
    browser=await chromium.launch({executablePath:process.env.CHROME_BIN, args:['--no-sandbox'], headless:true});
    const page=await browser.newPage(); const errors=[];
    page.on('pageerror', e => errors.push(e.message));
    // No real external provider calls from this fixture.
    await page.route('https://old.example/**', route => route.fulfill({status:200, contentType:'image/png', body:fs.readFileSync(pngPath)}));
    await page.goto(`http://127.0.0.1:${port}/fixture-page`);
    assert.equal(await page.locator('img').count(),20);
    await page.waitForFunction(() => [...document.images].length === 20 && [...document.images].every(img => new URL(img.src).searchParams.get('fresh') === '1' && img.naturalWidth > 0), null, {timeout:45000});
    assert.deepEqual(errors, []);
    const events=fs.readFileSync(path.join(tmp,'loader-events.log'),'utf8').trim().split('\n');
    let active=0, max=0, starts=0;
    for (const event of events) {active += event==='start' ? 1 : -1; max=Math.max(max,active); if (event==='start') starts++; assert.ok(active>=0 && active<=1);}
    assert.equal(active,0); assert.equal(max,1); assert.equal(starts,20);
    // A dynamically added forum avatar must also enter the bounded queue.
    const source = n => `/chrdk-skin/?u=00112233445566778899aabbccddeeff&v=${n.toString(16).padStart(64,'0')}&type=face&s=64`;
    await page.evaluate(src => { const img=document.createElement('img'); img.id='dynamic-avatar'; img.src=src; document.body.appendChild(img); }, source(21));
    await page.waitForFunction(() => { const img=document.getElementById('dynamic-avatar'); return new URL(img.src).searchParams.get('fresh') === '1' && img.naturalWidth > 0; }, null, {timeout:10000});
    // Changing an image to an unrelated source while the retry is in flight must win.
    const wanted = (22).toString(16).padStart(64,'0');
    const pending = page.waitForRequest(r => { const u=new URL(r.url()); return u.searchParams.get('v') === wanted && u.searchParams.get('retry') === '1'; }, {timeout:10000});
    await page.evaluate(src => { const img=document.createElement('img'); img.id='changed-avatar'; img.src=src; document.body.appendChild(img); }, source(22));
    await pending;
    await page.evaluate(() => { document.getElementById('changed-avatar').src='https://old.example/changed.png'; });
    await page.waitForTimeout(1500);
    assert.equal(await page.locator('#changed-avatar').getAttribute('src'), 'https://old.example/changed.png');
    // Deterministic temporary contention: two 503s followed by a successful retry.
    const busyHash=(23).toString(16).padStart(64,'0'); let attempts=0;
    await page.route('**/chrdk-skin/**', route => {
      const u=new URL(route.request().url());
      if (u.searchParams.get('v') === busyHash && u.searchParams.get('retry') === '1' && attempts++ < 2)
        return route.fulfill({status:503, headers:{'Retry-After':'1'}, body:''});
      return route.continue();
    });
    await page.evaluate(src => { const img=document.createElement('img'); img.id='busy-avatar'; img.src=src; document.body.appendChild(img); }, source(23));
    await page.waitForFunction(() => { const img=document.getElementById('busy-avatar'); return new URL(img.src).searchParams.get('fresh') === '1' && img.naturalWidth > 0; }, null, {timeout:12000});
    assert.equal(attempts, 3);
    assert.deepEqual(errors, []);
    console.log('Twenty cold avatars and dynamic/busy avatars loaded; changed image preserved (simulated origin).');
  } finally {
    if (browser) await browser.close();
    try { process.kill(-child.pid, 'SIGTERM'); } catch (_) {}
    await new Promise(resolve => { if (child.exitCode !== null) return resolve(); child.once('exit',resolve); setTimeout(resolve,3000); });
    fs.rmSync(tmp,{recursive:true,force:true});
  }
})().catch(e => { console.error(e); process.exitCode=1; });
