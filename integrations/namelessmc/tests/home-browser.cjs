// Browser layout smoke test of a Smarty-rendered fixture, NOT a running NamelessMC.
const {chromium} = require('../../../web/node_modules/playwright-core');
const fs = require('node:fs');
const assert = require('node:assert/strict');

(async () => {
  const html = fs.readFileSync(process.argv[2], 'utf8')
    .replace('</head>', `<style>body{margin:0;background:#101a14;color:#e5eadb;font-family:Arial,sans-serif}.ui.container{width:calc(100% - 36px);max-width:1127px;margin:auto}.fixture-navbar{background:#15221a;padding:18px;color:#edf0df}.ui.card{background:#1b2a20;border:1px solid #394f3d;color:#e5eadb}.ui.card>.content,.ui.card>.extra{padding:18px}.ui.card .header{font-size:18px;font-weight:bold}.ui.card a{color:#c5d79e}.ui.card .meta{color:#a0b09f}.ui.card .description{color:#edf0df}.ui.card .extra{border-top:1px solid #394f3d}.ui.button{background:#b9ce92;color:#142016;padding:8px 12px}.ui.popup{display:none}.ui.avatar{width:25px;height:25px}.right.floated{float:right}button{background:white;color:black}code{background:#eee;color:#eee}</style></head>`)
    .replace('<div>Новости GitHub</div>', `<div class="ui fluid card chrdk-releases"><div class="content"><h4 class="ui header">Новости CHRDK</h4><div class="ui relaxed divided list"><article class="item"><div class="content"><a class="header">CHRDK игровые плагины 2.0.26-rc.64 — предварительный выпуск</a><div class="description">Предварительная версия · 2026-12-01</div></div></article><article class="item"><div class="content"><a class="header">CHRDK полный комплект 2.0.26-rc.64</a><div class="description">Предварительная версия · 2026-12-01</div></div></article></div><p>Публикация на GitHub не означает, что обновление установлено на сервере.</p></div></div>`);
  const css = fs.readFileSync('integrations/namelessmc/theme/home/chrdk-home.css');
  const script = fs.readFileSync('integrations/namelessmc/theme/home/chrdk-home.js');
  const image = fs.readFileSync('web/src/main/resources/site/hero.png');
  const browser = await chromium.launch({executablePath: process.env.CHROME_BIN, args: ['--no-sandbox'], headless: true});
  try {
    for (const [width, height] of [[1440, 1000], [900, 1000], [701, 1000], [390, 900], [320, 800]]) {
      const page = await browser.newPage({viewport: {width, height}, deviceScaleFactor: 1});
      await page.addInitScript(() => {
        Object.defineProperty(navigator, 'clipboard', {configurable: true, value: {
          writeText: async value => { window.__copiedAddress = value; },
        }});
      });
      await page.route('https://home-fixture.invalid/**', async route => {
        const u = new URL(route.request().url());
        if (u.pathname.endsWith('.css')) return route.fulfill({status: 200, contentType: 'text/css', body: css});
        if (u.pathname.endsWith('.js')) return route.fulfill({status: 200, contentType: 'text/javascript', body: script});
        if (u.pathname.endsWith('.png')) return route.fulfill({status: 200, contentType: 'image/png', body: image});
        return route.fulfill({status: 200, contentType: 'text/html; charset=utf-8', body: html});
      });
      await page.goto('https://home-fixture.invalid/');
      assert.equal(await page.locator('.ui.masthead').isVisible(), false);
      assert.equal(await page.locator('.chrdk-hero').isVisible(), true);
      assert.equal(await page.locator('.chrdk-releases').count(), 1);
      assert.match(await page.locator('.chrdk-hero').evaluate(el => getComputedStyle(el).backgroundImage), /chrdk-hero\.png/);
      assert.equal(await page.locator('.chrdk-hero .chrdk-button').count(), 0);
      assert.equal(await page.locator('.chrdk-section-heading a').getAttribute('href'), '/forum?foo=1&bar=2');
      assert.equal(await page.locator('.chrdk-discover-item').count(), 2);
      assert.equal(await page.locator('.chrdk-discover-item').nth(0).getAttribute('href'), '#chrdk-updates');
      assert.equal(await page.locator('.chrdk-discover-item').nth(1).getAttribute('href'), '/forum?foo=1&bar=2');
      assert.equal(await page.locator('.chrdk-forum-post').count(), 1);
      assert.equal(await page.getByText('Системное уведомление').isVisible(), true);
      assert.equal(await page.locator('.chrdk-chat').count(), 1);
      assert.equal(await page.locator('.chrdk-chat-state').innerText(), 'НЕ ПОДКЛЮЧЁН');
      assert.equal(await page.locator('.chrdk-chat input, .chrdk-chat button, .chrdk-chat form').count(), 0);
      assert.equal(await page.getByText('Твой мир.').count(), 0);
      assert.equal(await page.getByText('Твои люди.').count(), 0);
      assert.equal(await page.getByText('Строй, исследуй и находи своих на Чердаке.').count(), 0);
      if (width > 700) {
        const layout = await page.evaluate(() => {
          const rect = selector => document.querySelector(selector).getBoundingClientRect();
          return {left: rect('.chrdk-section-heading').toJSON(), right: rect('.chrdk-sidebar-heading').toJSON(),
                  title: rect('#chrdk-community-title').toJSON(), sideTitle: rect('.chrdk-sidebar-heading .chrdk-eyebrow').toJSON(),
                  news: rect('.chrdk-forum-post').toJSON(), chat: rect('.chrdk-chat').toJSON()};
        });
        assert.ok(Math.abs(layout.left.bottom - layout.right.bottom) < 1, `Heading lines not aligned at ${width}: ${JSON.stringify(layout)}`);
        assert.ok(Math.abs(layout.title.bottom - layout.sideTitle.bottom) <= 4, `Heading text not aligned at ${width}: ${JSON.stringify(layout)}`);
        assert.ok(Math.abs(layout.news.top - layout.chat.top) < 1, `Columns not aligned at ${width}: ${JSON.stringify(layout)}`);
      }
      const copy = page.locator('.chrdk-copy-address');
      assert.match(await copy.innerText(), /mc\.chrdk\.space/);
      assert.doesNotMatch(await copy.innerText(), /25574/);
      const styles = await copy.evaluate(el => ({
        background: getComputedStyle(el).backgroundColor,
        text: getComputedStyle(el.querySelector('code')).color,
        codeBackground: getComputedStyle(el.querySelector('code')).backgroundColor,
        rect: el.getBoundingClientRect().toJSON(),
      }));
      assert.equal(styles.text, 'rgb(240, 244, 232)');
      assert.equal(styles.codeBackground, 'rgba(0, 0, 0, 0)');
      assert.ok(styles.rect.width > 180 && styles.rect.height >= 67.5, `Copy button geometry at ${width}px: ${JSON.stringify(styles.rect)}`);
      const copyLabel = await copy.locator('.chrdk-address-copy').boundingBox();
      assert.ok(copyLabel.x + copyLabel.width <= styles.rect.right + 1, `Copy label clipped at ${width}px`);
      if (width === 1440) {
        const heroHeight = await page.locator('.chrdk-hero').evaluate(el => el.getBoundingClientRect().height);
        assert.ok(heroHeight < 360, `Desktop hero too tall: ${heroHeight}`);
      }
      await copy.click();
      await page.waitForFunction(() => window.__copiedAddress === 'mc.chrdk.space');
      assert.equal(await page.locator('.chrdk-copy-status').innerText(), 'Адрес скопирован');
      await page.evaluate(() => {
        Object.defineProperty(navigator, 'clipboard', {configurable: true, value: {writeText: async () => { throw new Error('denied'); }}});
        document.execCommand = () => false;
      });
      await copy.click();
      await page.waitForFunction(() => document.querySelector('.chrdk-copy-status').textContent.includes('Не удалось'));
      await page.emulateMedia({reducedMotion: 'reduce'});
      assert.equal(await page.locator('.chrdk-hero-inner').evaluate(el => getComputedStyle(el).animationName), 'none');
      const size = await page.evaluate(() => [document.documentElement.scrollWidth, innerWidth]);
      assert.ok(size[0] <= size[1], `Horizontal overflow at ${width}: ${size}`);
      await page.screenshot({path: `/tmp/chrdk-home-fixture-${width}.png`, fullPage: true});
      await page.close();
      console.log(`Smarty fixture layout ${width}px OK`);
    }
  } finally { await browser.close(); }
})().catch(error => { console.error(error); process.exit(1); });
