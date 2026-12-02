'use strict';
const notice = document.getElementById('notice');
let noticeTimer;
function announce(message) {
  notice.textContent = message; notice.hidden = false;
  clearTimeout(noticeTimer); noticeTimer = setTimeout(() => { notice.hidden = true; }, 5000);
}
document.querySelectorAll('.disabled-action').forEach(button => button.addEventListener('click', () => announce(button.dataset.explanation)));
document.getElementById('copy-ip').addEventListener('click', async () => {
  try { await navigator.clipboard.writeText('mc.chrdk.space'); document.getElementById('copy-status').textContent = 'Адрес скопирован: mc.chrdk.space'; }
  catch { document.getElementById('copy-status').textContent = 'Адрес сервера: mc.chrdk.space'; }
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
const demoEditor = document.getElementById('forum-demo-editor'), demoActor = document.getElementById('demo-actor');
const demoTopicForm = document.getElementById('demo-topic-form'), demoStatus = document.getElementById('demo-status');
let interactiveDemo = false;
let forumPage = 1, forumPageCount = 1, forumRequest = 0, forumTimer;
const categoryNames = {DISCUSSION:'Обсуждения', QUESTIONS:'Вопросы', IDEAS:'Идеи', BUILDS:'Постройки', COMPLAINTS:'Жалобы'};
function reloadForumAfterFilter() {
  clearTimeout(forumTimer); forumRequest++; forumPage = 1;
  forumFilterStatus.textContent = 'Ищем темы…';
  forumPrev.disabled = true; forumNext.disabled = true;
  forumTimer = setTimeout(() => loadForum(1), 250);
}
forumSearch.addEventListener('input', reloadForumAfterFilter);
forumCategory.addEventListener('change', reloadForumAfterFilter);
forumSort.addEventListener('change', reloadForumAfterFilter);
forumPrev.addEventListener('click', () => { if (forumPage > 1) loadForum(forumPage - 1); });
forumNext.addEventListener('click', () => { if (forumPage < forumPageCount) loadForum(forumPage + 1); });
function appendLikeCount(parent, count) {
  // Older read-only servers omit this field; never invent a count or a working button.
  if (!Number.isSafeInteger(count) || count < 0 || count > 20000) return;
  const label = document.createElement('span'); label.className = 'like-count';
  label.textContent = '♥ Нравится: ' + count; parent.append(label);
}
function forumMessage(title, detail) {
  forumFeed.replaceChildren();
  const box = document.createElement('div'); box.className = 'empty-news';
  const symbol = document.createElement('span'); symbol.className = 'empty-icon'; symbol.textContent = '◇';
  const info = document.createElement('div'), h = document.createElement('strong'), p = document.createElement('p');
  h.textContent = title; p.textContent = detail; info.append(h,p); box.append(symbol,info); forumFeed.append(box);
}
async function loadForum(page = 1) {
  clearTimeout(forumTimer);
  const request = ++forumRequest;
  forumPrev.disabled = true; forumNext.disabled = true;
  const params = new URLSearchParams({page: String(page), sort: forumSort.value, category: forumCategory.value, q: forumSearch.value.trim()});
  try {
    const res = await fetch('/api/forum?' + params.toString(), {headers:{'Accept':'application/json'}});
    if (!res.ok) throw new Error('forum unavailable');
    const data = await res.json();
    if (request !== forumRequest) return;
    if (data.available === false) {
      interactiveDemo = false; demoEditor.hidden = true;
      forumDemo.hidden = true; forumPages.hidden = true; forumFilterStatus.textContent = '';
      forumMessage('Форум ещё не подключён', 'Раздел появится после запуска серверной части.'); return;
    }
    if (!Array.isArray(data.topics) || data.topics.length > 10 || !Number.isSafeInteger(data.totalTopics) || data.totalTopics < 0 || data.totalTopics > 2000
        || !Number.isSafeInteger(data.totalMatches) || data.totalMatches < 0 || data.totalMatches > data.totalTopics
        || !Number.isSafeInteger(data.pages) || data.pages !== Math.max(1, Math.ceil(data.totalMatches / 10))
        || !Number.isSafeInteger(data.page) || data.page < 1 || data.page > data.pages) throw new Error('invalid forum response');
    forumPage = data.page; forumPageCount = data.pages;
    forumDemo.hidden = data.demo !== true;
    interactiveDemo = data.demo === true && data.interactiveDemo === true;
    demoEditor.hidden = !interactiveDemo;
    document.getElementById('demo-storage-notice').textContent = data.persistentDemo === true
      ? 'Это не действующий форум и не игровой вход. Записи общедоступны и сохраняются в тестовом хранилище; не вводите пароли и личные данные.'
      : 'Это не действующий форум и не игровой вход. Записи общедоступны, исчезнут после перезапуска; не вводите пароли и личные данные.';
    forumFilterStatus.textContent = `Совпадений: ${data.totalMatches} из ${data.totalTopics}.`;
    forumPages.hidden = data.pages <= 1;
    forumPrev.disabled = data.page <= 1; forumNext.disabled = data.page >= data.pages;
    forumPageLabel.textContent = `Страница ${data.page} из ${data.pages}`;
    if (!data.topics.length) {
      if (data.totalTopics === 0) forumMessage('Пока нет тем', interactiveDemo ? 'Создайте первую тему в демонстрационном макете выше.' : 'Создание тем откроется после подключения авторизации.');
      else forumMessage('Ничего не найдено', 'Попробуйте изменить поиск или раздел.');
      return;
    }
    forumFeed.replaceChildren();
    for (const topic of data.topics) {
      if (!topic || typeof topic.title !== 'string' || typeof topic.body !== 'string' || typeof topic.author !== 'string') continue;
      const card = document.createElement('article'); card.className = 'topic-card';
      card.dataset.category = Object.hasOwn(categoryNames, topic.category) ? topic.category : 'DISCUSSION';
      const meta = document.createElement('div'); meta.className = 'topic-meta';
      const author = document.createElement('span'); author.textContent = topic.author;
      const time = document.createElement('time'), date = new Date(topic.createdAt);
      time.textContent = Number.isNaN(date.valueOf()) ? '' : new Intl.DateTimeFormat('ru-RU', {day:'numeric',month:'long',year:'numeric'}).format(date);
      const category = document.createElement('span'); category.textContent = categoryNames[card.dataset.category];
      meta.append(author,time,category);
      if (topic.pinned === true) { const pin = document.createElement('span'); pin.textContent = 'Закреплено'; meta.append(pin); }
      if (topic.closed === true) { const closed = document.createElement('span'); closed.textContent = 'Закрыто'; meta.append(closed); }
      appendLikeCount(meta, topic.likes);
      const h = document.createElement('h3'); h.textContent = topic.title;
      const body = document.createElement('p'); body.textContent = topic.body; body.className = 'topic-body';
      card.append(meta,h,body);
      if (interactiveDemo) addDemoControls(card,topic);
      if (Array.isArray(topic.replies) && topic.replies.length) {
        const details = document.createElement('details'), summary = document.createElement('summary');
        summary.textContent = 'Ответы: ' + topic.replies.length; details.append(summary);
        for (const reply of topic.replies.slice(0,100)) {
          if (!reply || typeof reply.author !== 'string' || typeof reply.body !== 'string') continue;
          const row = document.createElement('div'); row.className='topic-reply';
          const label = document.createElement('strong'), content = document.createElement('p');
          label.textContent = reply.author; content.textContent = reply.body; row.append(label,content);
          appendLikeCount(row, reply.likes); details.append(row);
        }
        card.append(details);
      }
      forumFeed.append(card);
    }
    if (!forumFeed.childElementCount) forumMessage('Темы недоступны', 'Ответ сервера не содержит подходящих записей.');
  } catch { if (request === forumRequest) { interactiveDemo = false; demoEditor.hidden = true; forumDemo.hidden = true; forumPages.hidden = true; forumFilterStatus.textContent = ''; forumMessage('Форум временно недоступен', 'Проверить подключение можно позже.'); } }
}
// Fictional, in-memory preview only. The live read-only server has no /api/forum-demo route.
// This is deliberately not an authentication flow and never sends credentials or cookies.
async function demoAction(action, fields) {
  if (!interactiveDemo || !['Demo','Alice','Bob'].includes(demoActor.value)) return false;
  demoStatus.textContent = 'Сохраняем в макете…';
  try {
    const response = await fetch('/api/forum-demo', {method:'POST', credentials:'omit', cache:'no-store',
      headers:{'Content-Type':'application/json'}, body:JSON.stringify({action,actor:demoActor.value,...fields})});
    if (!response.ok) throw new Error('demo action failed');
    demoStatus.textContent = 'Готово в макете. На настоящий сайт ничего не отправлено.';
    await loadForum(forumPage); return true;
  } catch { demoStatus.textContent = 'Не получилось изменить макет. Попробуйте ещё раз.'; return false; }
}
demoActor.addEventListener('change', () => { if (interactiveDemo) loadForum(forumPage); });
demoTopicForm.addEventListener('submit', async event => {
  event.preventDefault();
  const title=document.getElementById('demo-title'), body=document.getElementById('demo-body');
  const submit=demoTopicForm.querySelector('button[type="submit"]');
  if (!title.value.trim() || !body.value.trim() || !interactiveDemo) return;
  submit.disabled=true;
  try {
    // Reset filters so a newly created topic is visible immediately.
    forumSearch.value=''; forumCategory.value=''; forumSort.value='recent'; forumPage=1;
    if (await demoAction('create',{title:title.value,body:body.value,category:document.getElementById('demo-category').value})) {
      title.value=''; body.value=''; demoTopicForm.closest('details').open=false;
    }
  } finally { submit.disabled=false; }
});
function addDemoControls(card, topic) {
  if (typeof topic.id !== 'string' || !/^[0-9a-f-]{36}$/.test(topic.id)) return;
  const actions=document.createElement('div'); actions.className='demo-actions';
  const panel=document.createElement('div');
  function button(label, callback) {
    const node=document.createElement('button'); node.type='button'; node.textContent=label;
    node.addEventListener('click',callback); actions.append(node);
  }
  function editor(edit) {
    panel.replaceChildren();
    const form=document.createElement('form'); form.className='demo-inline-form';
    let title;
    if (edit) {
      const label=document.createElement('label'); label.textContent='Заголовок';
      title=document.createElement('input'); title.value=topic.title; title.maxLength=120; title.required=true;
      label.append(title); form.append(label);
    }
    const label=document.createElement('label'); label.textContent=edit?'Текст темы':'Ваш ответ';
    const text=document.createElement('textarea'); text.rows=3; text.maxLength=4000; text.required=true;
    if (edit) text.value=topic.body;
    label.append(text); form.append(label);
    const save=document.createElement('button'); save.type='submit'; save.textContent=edit?'Сохранить':'Ответить';
    const cancel=document.createElement('button'); cancel.type='button'; cancel.textContent='Отмена';
    cancel.addEventListener('click',()=>panel.replaceChildren()); form.append(save,cancel);
    form.addEventListener('submit',async event=>{
      event.preventDefault(); if (!text.value.trim() || (title && !title.value.trim())) return;
      save.disabled=true;
      try { await demoAction(edit?'edit':'reply',{id:topic.id,body:text.value,...(edit?{title:title.value}:{})}); }
      finally { save.disabled=false; }
    });
    panel.append(form); text.focus();
  }
  button('Ответить',()=>editor(false));
  button('♥ Нравится',()=>demoAction('like',{id:topic.id}));
  if (topic.author === demoActor.value) {
    button('Изменить',()=>editor(true));
    button('Удалить',()=>{ if (window.confirm('Удалить демонстрационную тему?')) demoAction('delete',{id:topic.id}); });
  }
  card.append(actions,panel);
}
loadForum();

// Public read-only chat: poll only while visible and only while the source responds.
// An unavailable source stops polling; no send route or credentials are used.
const chatFeed = document.getElementById('chat-feed');
const chatStatus = document.getElementById('chat-status');
const chatRefresh = document.getElementById('chat-refresh');
let chatRequest = 0;
let chatVisible = false;
let chatTimer = null;
let chatBusy = false;
function cancelChatTimer() { if (chatTimer !== null) clearTimeout(chatTimer); chatTimer = null; }
async function refreshChat() {
  if (chatBusy) return;
  cancelChatTimer();
  chatBusy = true;
  let sourceReady = false;
  const request = ++chatRequest;
  const controller = new AbortController();
  const deadline = setTimeout(() => controller.abort(), 8000);
  chatRefresh.disabled = true; chatStatus.textContent = 'Обновляем чат…';
  try {
    const res = await fetch('/api/chat', {headers:{'Accept':'application/json'}, credentials:'omit', cache:'no-store', signal:controller.signal});
    if (!res.ok) throw new Error('unavailable');
    const data = await res.json();
    if (request !== chatRequest) return;
    if (!data || data.available !== true || !Array.isArray(data.messages) || data.messages.length > 1000
        || data.messages.some(item => !item || typeof item.playerName !== 'string' || !/^[A-Za-z0-9_]{1,16}$/.test(item.playerName)
          || typeof item.text !== 'string' || !item.text.trim() || item.text.length > 2048 || /[\x00-\x1f\x7f-\x9f]/.test(item.text))) throw new Error('invalid chat response');
    const fragment = document.createDocumentFragment();
    for (const item of data.messages) {
      const row = document.createElement('article'); row.className = 'topic-card';
      const author = document.createElement('strong'), text = document.createElement('p');
      author.textContent = item.playerName; text.textContent = item.text; row.append(author, text); fragment.append(row);
    }
    chatFeed.replaceChildren(fragment);
    chatStatus.textContent = data.messages.length ? 'Последние сообщения глобального чата.' : 'Пока нет сообщений глобального чата.';
    sourceReady = true;
  } catch {
    if (request !== chatRequest) return;
    chatFeed.replaceChildren(); chatStatus.textContent = 'Игровой чат пока недоступен или ещё не подключён.';
  } finally {
    clearTimeout(deadline);
    if (request === chatRequest) chatRefresh.disabled = false;
    chatBusy = false;
    if (sourceReady && chatVisible && !document.hidden) {
      chatTimer = setTimeout(() => { chatTimer = null; if (chatVisible && !document.hidden) refreshChat(); }, 30000);
    }
  }
}
chatRefresh.addEventListener('click', refreshChat);
// If IntersectionObserver is missing, the manual refresh continues to work.
if ('IntersectionObserver' in window) {
  const observer = new IntersectionObserver(entries => {
    const entry = entries.find(item => item.target === document.getElementById('chat'));
    if (!entry || entry.isIntersecting === chatVisible) return;
    chatVisible = entry.isIntersecting;
    if (!chatVisible) cancelChatTimer();
    else if (!document.hidden) refreshChat();
  }, {threshold: 0});
  observer.observe(document.getElementById('chat'));
  document.addEventListener('visibilitychange', () => {
    if (document.hidden) cancelChatTimer();
    else if (chatVisible) refreshChat();
  });
  window.addEventListener('pagehide', cancelChatTimer);
}
