'use strict';
const notice = document.getElementById('notice');
let noticeTimer;
function announce(message) {
  notice.textContent = message; notice.hidden = false;
  clearTimeout(noticeTimer); noticeTimer = setTimeout(() => { notice.hidden = true; }, 5000);
}
document.querySelectorAll('.disabled-action').forEach(button => button.addEventListener('click', () => announce(button.dataset.explanation)));
document.getElementById('copy-ip').addEventListener('click', async () => {
  try { await navigator.clipboard.writeText('chrdk.ru-mc.ru'); document.getElementById('copy-status').textContent = 'Адрес скопирован: chrdk.ru-mc.ru'; }
  catch { document.getElementById('copy-status').textContent = 'Адрес сервера: chrdk.ru-mc.ru'; }
});
const feed = document.getElementById('news-feed');
const newsStatus = document.getElementById('news-status');
function message(title, description) {
  feed.replaceChildren(); const box = document.createElement('div'); box.className = 'empty-news';
  const symbol = document.createElement('span'); symbol.className = 'empty-icon'; symbol.textContent = '✳';
  const info = document.createElement('div'), heading = document.createElement('strong'), paragraph = document.createElement('p');
  heading.textContent = title; paragraph.textContent = description; info.append(heading, paragraph); box.append(symbol, info); feed.append(box);
}
async function loadNews() {
  try {
    const res = await fetch('/api/news', {headers: {'Accept':'application/json'}});
    if (!res.ok) throw new Error('news unavailable');
    const data = await res.json();
    if (!data || !Array.isArray(data.releases)) throw new Error('invalid news response');
    newsStatus.textContent = data.status === 'stale' ? 'Источник GitHub временно недоступен. Показаны последние успешно загруженные данные; они могут устареть.' : '';
    if (data.releases.length === 0) {
      if (data.status === 'loading') message('Новости загружаются', 'Проверяем последние публикации GitHub.');
      else if (data.status === 'disabled') message('Новости GitHub отключены', 'Источник отключён в настройках сайта.');
      else if (data.status === 'unavailable') message('Новости временно недоступны', 'Не удалось получить данные GitHub.');
      else if (data.status === 'stale') message('Нет сохранённых релизов', 'Последняя успешная проверка не нашла подходящих выпусков.');
      else if (data.status === 'ready') message('Нет подходящих релизов', 'Среди последних проверенных выпусков нет стабильных.');
      else message('Пока нет загруженных новостей', 'Релизы появятся здесь после подключения источника.');
      return;
    }
    feed.replaceChildren();
    for (const release of data.releases) {
      if (feed.childElementCount >= 3) break;
      if (!release || release.prerelease !== false || typeof release.title !== 'string') continue;
      let link; try { link = new URL(release.url); } catch { continue; }
      if (link.origin !== 'https://github.com' || link.username || link.password || link.search || link.hash || !/^\/cherdakmd\/CHRDK_F_REGISTER\/releases\/tag\/[A-Za-z0-9._-]{1,100}$/.test(link.pathname)) continue;
      const card = document.createElement('article'); card.className = 'news-card';
      const head = document.createElement('div'); head.className = 'card-top';
      const badge = document.createElement('span'); badge.className = 'badge'; badge.textContent = 'РЕЛИЗ';
      const date = document.createElement('time'); const parsed = new Date(release.publishedAt);
      date.textContent = Number.isNaN(parsed.valueOf()) ? '' : new Intl.DateTimeFormat('ru-RU', {day:'numeric',month:'long',year:'numeric'}).format(parsed);
      head.append(badge,date); const h = document.createElement('h3'); h.textContent = release.title;
      const desc = document.createElement('p'); desc.textContent = 'Стабильный выпуск CHRDK на GitHub. Это не означает, что он установлен на сервере.';
      const anchor = document.createElement('a'); anchor.href=link.href; anchor.target='_blank'; anchor.rel='noopener noreferrer'; anchor.textContent='Читать о выпуске ↗';
      card.append(head,h,desc,anchor); feed.append(card);
    }
    if (!feed.childElementCount) message('Нет доступных публикаций', 'Откройте страницу релизов напрямую.');
  } catch { newsStatus.textContent = ''; message('Новости временно недоступны', 'Источник пока не подключён или недоступен.'); }
}
loadNews();

const forumFeed = document.getElementById('forum-feed');
const forumDemo = document.getElementById('forum-demo');
const forumSearch = document.getElementById('forum-search');
const forumCategory = document.getElementById('forum-category');
const forumSort = document.getElementById('forum-sort');
const forumFilterStatus = document.getElementById('forum-filter-status');
const forumPages = document.getElementById('forum-pages');
const forumPrev = document.getElementById('forum-prev'), forumNext = document.getElementById('forum-next');
const forumPageLabel = document.getElementById('forum-page-label');
const FORUM_PAGE_SIZE = 10;
let forumPage = 1, forumTotal = null;
const categoryNames = {DISCUSSION:'Обсуждения', QUESTIONS:'Вопросы', IDEAS:'Идеи', BUILDS:'Постройки', COMPLAINTS:'Жалобы'};
function filterForum() {
  const query = forumSearch.value.trim().toLocaleLowerCase('ru');
  const category = forumCategory.value;
  const cards = [...forumFeed.querySelectorAll('.topic-card')];
  cards.sort((a,b) => {
    const pinned = Number(b.dataset.pinned) - Number(a.dataset.pinned);
    if (pinned) return pinned;
    const aTime = Number(a.dataset.time), bTime = Number(b.dataset.time);
    let order = forumSort.value === 'oldest' ? aTime - bTime : bTime - aTime;
    if (forumSort.value === 'replies') order = Number(b.dataset.replies) - Number(a.dataset.replies) || bTime - aTime;
    return order || Number(a.dataset.order) - Number(b.dataset.order);
  });
  const matches = cards.filter(card => (category === '' || card.dataset.category === category) && card.textContent.toLocaleLowerCase('ru').includes(query));
  const pages = Math.max(1, Math.ceil(matches.length / FORUM_PAGE_SIZE));
  forumPage = Math.min(Math.max(1, forumPage), pages);
  const pageCards = new Set(matches.slice((forumPage - 1) * FORUM_PAGE_SIZE, forumPage * FORUM_PAGE_SIZE));
  for (const card of cards) { card.hidden = !pageCards.has(card); forumFeed.append(card); }
  const truncated = Number.isSafeInteger(forumTotal) && forumTotal > cards.length ? ` Загружено ${cards.length} из ${forumTotal} тем; поиск и сортировка работают только по загруженным.` : '';
  forumFilterStatus.textContent = !cards.length ? '' : matches.length ? `Совпадений: ${matches.length} из ${cards.length}.` + truncated : 'По выбранным условиям среди загруженных тем ничего не найдено.' + truncated;
  forumPages.hidden = pages <= 1;
  forumPrev.disabled = forumPage <= 1; forumNext.disabled = forumPage >= pages;
  forumPageLabel.textContent = `Страница ${forumPage} из ${pages}`;
}
function resetForumPage() { forumPage = 1; filterForum(); }
forumSearch.addEventListener('input', resetForumPage);
forumCategory.addEventListener('change', resetForumPage);
forumSort.addEventListener('change', resetForumPage);
forumPrev.addEventListener('click', () => { forumPage--; filterForum(); });
forumNext.addEventListener('click', () => { forumPage++; filterForum(); });
function forumMessage(title, detail) {
  forumFilterStatus.textContent = ''; forumPages.hidden = true; forumDemo.hidden = true; forumTotal = null; forumPage = 1;
  forumFeed.replaceChildren(); const box = document.createElement('div'); box.className = 'empty-news';
  const symbol = document.createElement('span'); symbol.className = 'empty-icon'; symbol.textContent = '◇';
  const info = document.createElement('div'), h = document.createElement('strong'), p = document.createElement('p');
  h.textContent = title; p.textContent = detail; info.append(h,p); box.append(symbol,info); forumFeed.append(box);
}
async function loadForum() {
  try {
    const res = await fetch('/api/forum', {headers:{'Accept':'application/json'}});
    if (!res.ok) throw new Error('forum unavailable');
    const data = await res.json();
    if (data.available === false) { forumMessage('Форум ещё не подключён', 'Раздел появится после запуска серверной части.'); return; }
    if (!Array.isArray(data.topics)) throw new Error('unexpected response');
    if (!data.topics.length) { forumMessage('Пока нет тем', 'Создание тем откроется после подключения авторизации.'); return; }
    forumFeed.replaceChildren();
    forumDemo.hidden = data.demo !== true;
    forumTotal = Number.isSafeInteger(data.totalTopics) && data.totalTopics >= data.topics.length && data.totalTopics <= 2000 ? data.totalTopics : null;
    forumPage = 1;
    for (const topic of data.topics.slice(0,50)) {
      if (!topic || typeof topic.title !== 'string' || typeof topic.body !== 'string' || typeof topic.author !== 'string') continue;
      const card = document.createElement('article'); card.className = 'topic-card';
      card.dataset.category = Object.hasOwn(categoryNames, topic.category) ? topic.category : 'DISCUSSION';
      card.dataset.order = forumFeed.childElementCount;
      card.dataset.pinned = topic.pinned === true ? '1' : '0';
      const stamp = Date.parse(topic.createdAt);
      card.dataset.time = Number.isFinite(stamp) ? stamp : 0;
      card.dataset.replies = Array.isArray(topic.replies) ? Math.min(topic.replies.length, 100) : 0;
      const meta = document.createElement('div'); meta.className = 'topic-meta';
      const author = document.createElement('span'); author.textContent = topic.author;
      const time = document.createElement('time'), date = new Date(topic.createdAt);
      time.textContent = Number.isNaN(date.valueOf()) ? '' : new Intl.DateTimeFormat('ru-RU', {day:'numeric',month:'long',year:'numeric'}).format(date);
      const category = document.createElement('span'); category.textContent = categoryNames[card.dataset.category];
      meta.append(author,time,category);
      if (topic.pinned === true) { const pin = document.createElement('span'); pin.textContent = 'Закреплено'; meta.append(pin); }
      if (topic.closed === true) { const closed = document.createElement('span'); closed.textContent = 'Закрыто'; meta.append(closed); }
      const h = document.createElement('h3'); h.textContent = topic.title;
      const body = document.createElement('p'); body.textContent = topic.body; body.className = 'topic-body';
      card.append(meta,h,body);
      if (Array.isArray(topic.replies) && topic.replies.length) {
        const details = document.createElement('details'), summary = document.createElement('summary');
        summary.textContent = 'Ответы: ' + topic.replies.length; details.append(summary);
        for (const reply of topic.replies.slice(0,100)) {
          if (!reply || typeof reply.author !== 'string' || typeof reply.body !== 'string') continue;
          const row = document.createElement('div'); row.className='topic-reply';
          const label = document.createElement('strong'), content = document.createElement('p');
          label.textContent = reply.author; content.textContent = reply.body; row.append(label,content); details.append(row);
        }
        card.append(details);
      }
      forumFeed.append(card);
    }
    if (!forumFeed.childElementCount) forumMessage('Темы недоступны', 'Ответ сервера не содержит подходящих записей.');
    else filterForum();
  } catch { forumMessage('Форум временно недоступен', 'Проверить подключение можно позже.'); }
}
loadForum();
