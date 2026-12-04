// Real skinview3d in a browser against Smarty-rendered fixture HTML, not a running Nameless site.
const { chromium } = require('../../../web/node_modules/playwright-core');
const fs = require('node:fs');
const assert = require('node:assert/strict');
const [prefix, bundlePath, imagePath, fontPath] = process.argv.slice(2);
const bundle = fs.readFileSync(bundlePath), image = fs.readFileSync(imagePath), font = fs.readFileSync(fontPath);
(async () => {
  const browser = await chromium.launch({ executablePath: process.env.CHROME_BIN, headless: true,
    args: ['--no-sandbox', '--use-gl=angle', '--use-angle=swiftshader', '--enable-unsafe-swiftshader'] });
  try {
    for (const [model, mode] of [['slim', 'normal'], ['classic', 'normal'], ['slim', 'fail'], ['slim', 'busy']]) {
      const html = fs.readFileSync(`${prefix}-${model}.html`, 'utf8');
      const page = await browser.newPage({viewport: {width: 390, height: 900}});
      let requestedSkin = false, requestedFallback = false, attempts = 0;
      const fail = mode === 'fail';
      const errors = [];
      page.on('pageerror', e => errors.push(e.message));
      await page.route('**/*', async route => {
        const url = route.request().url();
        if (url === 'https://skin-fixture.invalid/') return route.fulfill({status: 200, contentType: 'text/html; charset=utf-8', body: html});
        if (url === 'https://skin-fixture.invalid/skinview.js') return route.fulfill({status: 200, contentType: 'application/javascript', body: bundle});
        if (url === 'https://skin-fixture.invalid/font') return route.fulfill({status: 200, contentType: 'font/woff2', body: font});
        if (url.startsWith('https://skin-fixture.invalid/chrdk-skin/')) {
          requestedSkin = true;
          attempts++;
          if (fail) return route.fulfill({status: 404, body: ''});
          if (mode === 'busy' && attempts < 3) return route.fulfill({status: 503, body: ''});
          return route.fulfill({status: 200, contentType: 'image/png', body: image});
        }
        if (url.startsWith('https://crafthead.net/skin/')) {
          requestedFallback = true;
          return route.fulfill({status: 200, contentType: 'image/png', body: image, headers: {'Access-Control-Allow-Origin': '*'}});
        }
        return route.abort();
      });
      await page.goto('https://skin-fixture.invalid/');
      await page.waitForFunction(() => skinViewer.playerObject.skin.visible, null, {timeout: 15000});
      const state = await page.evaluate(() => ({model: skinViewer.playerObject.skin.modelType,
        width: skinViewer.width, height: skinViewer.height, color: [...skinViewer.skinCanvas.getContext('2d').getImageData(8,8,1,1).data]}));
      assert(requestedSkin); assert.equal(requestedFallback, fail);
      if (mode === 'busy') assert.equal(attempts, 3);
      if (!fail) assert.equal(state.model, model === 'slim' ? 'slim' : 'default');
      assert.equal(state.width, 150); assert.equal(state.height, 200);
      assert.ok(state.color[0] > 200 && state.color[1] < 20, `fixture texture not loaded: ${state.color}`);
      assert.deepEqual(errors, []);
      await page.close();
      console.log(`Real skinview3d: ${model}, mode=${mode}: OK`);
    }
  } finally { await browser.close(); }
})().catch(error => { console.error(error); process.exit(1); });
