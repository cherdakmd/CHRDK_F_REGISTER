'use strict';
// Development-only UI. It never starts itself and is not included in the Web JAR.
// The test harness injects a fake transport on staging.invalid; there is deliberately
// no production activation switch and no default network transport.
(() => {
  // Even accidental enabling cannot submit a form via normal browser navigation.
  document.querySelectorAll('form').forEach(form => form.addEventListener('submit', event => event.preventDefault()));
  let started = false;
  const categories = Object.freeze({DISCUSSION:'Обсуждения', QUESTIONS:'Вопросы', IDEAS:'Идеи', BUILDS:'Постройки', COMPLAINTS:'Жалобы'});
  const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
  const token = /^[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]$/;
  function start(send) {
    if (started || location.protocol !== 'https:' || location.host !== 'staging.invalid' || typeof send !== 'function') return false;
    started = true;
    const el = id => document.getElementById(id);
    const login = el('login-form'), loginFields = el('login-fields'), signed = el('signed-in');
    const topicForm = el('topic-form'), topicFields = el('topic-fields'), composer = el('composer');
    const searchFields = el('search-fields'), accountStatus = el('account-status'), forumStatus = el('forum-status');
    const topics = el('topics'), prev = el('prev'), next = el('next');
    const feedback = el('feedback'), feedbackList = el('feedback-list'), feedbackStatus = el('feedback-status');
    let user = null, busy = false, currentPage = 1, pages = 1, requestId = 0;
    function controls() {
      loginFields.disabled = busy || !!user;
      el('binding-fields').disabled = busy || !!user;
      signed.hidden = !user; composer.hidden = !user; feedback.hidden = !user;
      el('feedback-fields').disabled = busy || !user; el('feedback-refresh').disabled = busy || !user;
      feedbackList.querySelectorAll('button, textarea, select').forEach(node => { node.disabled = busy || !user; });
      topicFields.disabled = busy || !user; searchFields.disabled = busy;
      el('restore').disabled = busy || !!user; el('logout').disabled = busy;
      el('refresh').disabled = busy; prev.disabled = busy || currentPage <= 1; next.disabled = busy || currentPage >= pages;
      topics.querySelectorAll('.reply-form button, .reply-form textarea').forEach(node => { node.disabled = busy || !user; });
      el('player-name').textContent = user ? user.name : '';
    }
    function parsedResponse(response) {
      if (response && response.status === 429) throw new Error('rate-limit');
      if (!response || !response.ok || typeof response.json !== 'function') throw new Error('unavailable');
      return response.json();
    }
    async function post(route, data, csrf) {
      const endpoints = {bind:'/api-private.php?route=bind',login:'/api-private.php?route=login',session:'/api-private.php?route=session',logout:'/api-private.php?route=logout',forum:'/api-private.php?route=forum',feedback:'/api-private.php?route=feedback'};
      if (!Object.hasOwn(endpoints,route)) throw new Error('invalid route');
      const headers = {'Accept':'application/json','Content-Type':'application/json'};
      if (csrf) headers['X-CSRF-Token'] = csrf;
      const result = await parsedResponse(await send(endpoints[route], {method:'POST',headers,body:JSON.stringify(data),credentials:'same-origin',cache:'no-store',redirect:'error',referrerPolicy:'no-referrer'}));
      if (!result || result.ok !== true) throw new Error('invalid response');
      return result;
    }
    async function restore() {
      const data = await post('session',{},null);
      if (typeof data.name !== 'string' || !/^[A-Za-z0-9_]{1,16}$/.test(data.name) || typeof data.csrf !== 'string' || !token.test(data.csrf)) throw new Error('invalid session');
      user = {name:data.name,csrf:data.csrf};
    }
    async function operation(work) {
      if (busy) return;
      busy = true; controls();
      try { await work(); } finally { busy = false; controls(); }
    }
    el('binding-form').addEventListener('submit', event => {
      event.preventDefault();
      if (busy || user) return;
      const name=el('binding-name').value, code=el('binding-code').value;
      const password=el('binding-password').value, confirm=el('binding-confirm').value;
      el('binding-code').value=''; el('binding-password').value=''; el('binding-confirm').value='';
      if (!/^[A-Za-z0-9_]{1,16}$/.test(name) || !/^[A-Za-z0-9_-]{32}$/.test(code)
          || password.length<12 || password.length>128 || password!==confirm) {
        el('binding-status').textContent='Проверьте ник, код и совпадение паролей сайта.'; return;
      }
      void operation(async () => {
        el('binding-status').textContent='Проверяем привязку…';
        try {
          await post('bind',{name,code,password},null);
          el('login-name').value=name;
          el('binding-status').textContent='Аккаунт привязан. Теперь войдите с паролем сайта.';
        } catch {
          el('binding-status').textContent='Не удалось подтвердить привязку. Попробуйте войти; если не получится, получите новый код.';
        }
      });
    });
    login.addEventListener('submit', event => {
      event.preventDefault();
      if (busy || user) return;
      const name=el('login-name').value, password=el('login-password').value, remember=el('remember').checked;
      el('login-password').value='';
      if (!/^[A-Za-z0-9_]{1,16}$/.test(name) || password.length<12 || password.length>128) {
        accountStatus.textContent='Проверьте ник и пароль сайта.'; return;
      }
      void operation(async () => {
        accountStatus.textContent='Проверяем вход…';
        let issuedCsrf = null;
        try {
          const data=await post('login',{name,password,totp:'',remember},null);
          if (typeof data.csrf !== 'string' || !token.test(data.csrf)) throw new Error('invalid response');
          issuedCsrf=data.csrf;
          await restore();
          accountStatus.textContent='Вход выполнен.';
          await load(currentPage);
        } catch {
          // Login may have set a cookie even though the session bootstrap failed.
          // Best effort revoke, but do not claim logout if the network also fails.
          if (issuedCsrf) {
            try { await post('logout',{},issuedCsrf); accountStatus.textContent='Не удалось проверить сессию. Вход отменён.'; }
            catch { accountStatus.textContent='Не удалось проверить или отменить вход. Попробуйте восстановить сессию позже.'; }
          } else accountStatus.textContent='Не удалось войти или проверить сессию. Попробуйте восстановить сессию позже.';
        }
      });
    });
    el('restore').addEventListener('click', () => void operation(async () => {
      accountStatus.textContent='Проверяем сессию…';
      try { await restore(); accountStatus.textContent='Сессия восстановлена.'; await load(currentPage); }
      catch { user=null; accountStatus.textContent='Не удалось восстановить сессию.'; }
    }));
    el('logout').addEventListener('click', () => void operation(async () => {
      if (!user) return;
      accountStatus.textContent='Выходим…';
      try { await post('logout',{},user.csrf); user=null; feedbackList.replaceChildren(); el('feedback-body').value=''; feedbackStatus.textContent=''; accountStatus.textContent='Вы вышли.'; await load(currentPage); }
      catch { accountStatus.textContent='Не удалось подтвердить выход. Попробуйте снова.'; }
    }));
    const ticketStatuses=Object.freeze({NEW:'Новое',IN_PROGRESS:'В работе',CLOSED:'Закрыто'});
    async function loadFeedback() {
      const data=await post('feedback',{action:'list'},user.csrf);
      if (typeof data.moderator!=='boolean' || !Array.isArray(data.tickets) || data.tickets.length>2000) throw new Error('invalid feedback');
      const fragment=document.createDocumentFragment();
      for (const ticket of data.tickets) {
        if (!ticket || typeof ticket.id!=='string' || !uuid.test(ticket.id) || typeof ticket.author!=='string'
          || !/^[A-Za-z0-9_]{1,16}$/.test(ticket.author) || typeof ticket.body!=='string' || ticket.body.length>4000
          || !Object.hasOwn(ticketStatuses,ticket.status) || !Array.isArray(ticket.messages) || ticket.messages.length>100) throw new Error('invalid feedback');
        const card=text('article','','topic');
        card.append(text('div',`${ticket.author} · ${ticketStatuses[ticket.status]}`,'meta'),text('p',ticket.body));
        for (const message of ticket.messages) {
          if (!message || typeof message.author!=='string' || !/^[A-Za-z0-9_]{1,16}$/.test(message.author)
              || typeof message.body!=='string' || message.body.length>4000) throw new Error('invalid feedback');
          const row=text('div','','reply'); row.append(text('strong',message.author),text('p',message.body)); card.append(row);
        }
        if (ticket.status!=='CLOSED') {
          const form=text('form','','feedback-reply'); form.method='post'; form.action='';
          const label=text('label','Ответ'), input=document.createElement('textarea');
          input.maxLength=4000; input.rows=3; input.required=true; label.append(input);
          const button=text('button','Отправить ответ'); button.type='submit'; form.append(label,button); card.append(form);
          form.addEventListener('submit',event => {
            event.preventDefault(); if (busy || !user || !input.value.trim() || input.value.length>4000) return;
            void operation(async () => {
              feedbackStatus.textContent='Отправляем ответ…';
              try { await post('feedback',{action:'reply',ticketId:ticket.id,body:input.value},user.csrf); await loadFeedback(); feedbackStatus.textContent='Ответ отправлен.'; }
              catch { feedbackStatus.textContent='Не удалось подтвердить отправку. Проверьте обращение перед повтором.'; }
            });
          });
        }
        if (data.moderator) {
          const select=document.createElement('select');
          for (const [value,label] of Object.entries(ticketStatuses)) { const opt=text('option',label); opt.value=value; select.append(opt); }
          select.value=ticket.status; select.setAttribute('aria-label','Статус обращения');
          const button=text('button','Изменить статус'); button.type='button'; card.append(select,button);
          button.addEventListener('click',() => {
            if (busy || !user || !Object.hasOwn(ticketStatuses,select.value)) return;
            void operation(async () => {
              try { await post('feedback',{action:'status',ticketId:ticket.id,status:select.value},user.csrf); await loadFeedback(); feedbackStatus.textContent='Статус изменён.'; }
              catch { feedbackStatus.textContent='Не удалось подтвердить изменение статуса.'; }
            });
          });
        }
        fragment.append(card);
      }
      feedbackList.replaceChildren(fragment);
      feedbackStatus.textContent=data.tickets.length ? '' : 'Обращений пока нет.';
    }
    el('feedback-refresh').addEventListener('click',() => {
      if (busy || !user) return;
      void operation(async () => {
        try { await loadFeedback(); }
        catch { feedbackList.replaceChildren(); feedbackStatus.textContent='Не удалось загрузить обращения.'; }
      });
    });
    el('feedback-form').addEventListener('submit',event => {
      event.preventDefault(); const input=el('feedback-body');
      if (busy || !user || !input.value.trim() || input.value.length>4000) return;
      void operation(async () => {
        feedbackStatus.textContent='Отправляем обращение…';
        try { await post('feedback',{action:'create',body:input.value},user.csrf); input.value=''; await loadFeedback(); feedbackStatus.textContent='Обращение отправлено.'; }
        catch { feedbackStatus.textContent='Не удалось подтвердить отправку. Проверьте обращения перед повтором.'; }
      });
    });
    function validTopic(t) {
      return t && typeof t.id==='string' && uuid.test(t.id) && typeof t.author==='string' && /^[A-Za-z0-9_]{1,16}$/.test(t.author)
        && typeof t.title==='string' && t.title.length<=120 && typeof t.body==='string' && t.body.length<=4000
        && Object.hasOwn(categories,t.category) && Array.isArray(t.replies) && t.replies.length<=100;
    }
    function text(tag,value,className) {
      const node=document.createElement(tag); node.textContent=value;
      if (className) node.className=className;
      return node;
    }
    function render(data) {
      const list=document.createDocumentFragment();
      for (const topic of data.topics) {
        if (!validTopic(topic)) continue;
        const card=text('article','','topic');
        card.append(text('div',`${topic.author} · ${categories[topic.category]}${topic.closed === true ? ' · Закрыто' : ''}`,'meta'),text('h3',topic.title),text('p',topic.body));
        for (const reply of topic.replies) {
          if (!reply || typeof reply.author!=='string' || !/^[A-Za-z0-9_]{1,16}$/.test(reply.author) || typeof reply.body!=='string' || reply.body.length>4000) continue;
          const row=text('div','','reply'); row.append(text('strong',reply.author),text('p',reply.body)); card.append(row);
        }
        if (user && topic.closed !== true) {
          const form=text('form','','reply-form'); form.method='post'; form.action='';
          const label=text('label','Ваш ответ'), input=document.createElement('textarea');
          input.maxLength=4000; input.rows=3; input.required=true; label.append(input);
          const submit=text('button','Ответить'); submit.type='submit'; submit.disabled=busy;
          form.append(label,submit); card.append(form);
          form.addEventListener('submit', event => {
            event.preventDefault();
            if (busy || !user || !input.value.trim() || input.value.length>4000) return;
            void operation(async () => {
              forumStatus.textContent='Отправляем ответ…';
              try { await post('forum',{action:'reply',topicId:topic.id,body:input.value},user.csrf); await load(currentPage); forumStatus.textContent='Ответ опубликован.'; }
              catch (error) { forumStatus.textContent=error && error.message==='rate-limit'
                ? 'Слишком много действий. Подождите минуту и повторите.'
                : 'Не удалось подтвердить отправку. Проверьте форум перед повторной попыткой.'; }
            });
          });
        }
        list.append(card);
      }
      topics.replaceChildren(list);
    }
    async function load(page) {
      const id=++requestId;
      const params=new URLSearchParams({route:'forum',page:String(page),sort:'recent',category:el('filter-category').value,q:el('search').value.trim()});
      try {
        const data=await parsedResponse(await send('/api-https.php?'+params.toString(),{method:'GET',credentials:'omit',cache:'no-store',redirect:'error',referrerPolicy:'no-referrer',headers:{'Accept':'application/json'}}));
        if (id!==requestId) return;
        if (!data || !Array.isArray(data.topics) || data.topics.length>10 || !Number.isSafeInteger(data.page) || !Number.isSafeInteger(data.pages) || data.page<1 || data.pages<1 || data.page>data.pages || data.pages>200) throw new Error('invalid forum');
        currentPage=data.page; pages=data.pages; el('page').textContent=`Страница ${currentPage} из ${pages}`;
        render(data); forumStatus.textContent=data.topics.length ? '' : 'Тем пока нет.';
      } catch {
        if (id!==requestId) return;
        topics.replaceChildren(); forumStatus.textContent='Форум временно недоступен.';
      } finally { if (id===requestId) controls(); }
    }
    topicForm.addEventListener('submit', event => {
      event.preventDefault();
      const title=el('title').value, body=el('body').value, category=el('category').value;
      if (busy || !user || !title.trim() || title.length>120 || !body.trim() || body.length>4000 || !Object.hasOwn(categories,category)) return;
      void operation(async () => {
        forumStatus.textContent='Создаём тему…';
        try {
          await post('forum',{action:'create',category,title,body},user.csrf);
          el('title').value=''; el('body').value=''; el('search').value=''; el('filter-category').value='';
          await load(1); forumStatus.textContent='Тема опубликована.';
        } catch (error) { forumStatus.textContent=error && error.message==='rate-limit'
          ? 'Слишком много действий. Подождите минуту и повторите.'
          : 'Не удалось подтвердить создание. Проверьте форум перед повторной попыткой.'; }
      });
    });
    el('search-form').addEventListener('submit', event => { event.preventDefault(); if (!busy) void load(1); });
    el('refresh').addEventListener('click', () => { if (!busy) void load(currentPage); });
    prev.addEventListener('click', () => { if (!busy && currentPage>1) void load(currentPage-1); });
    next.addEventListener('click', () => { if (!busy && currentPage<pages) void load(currentPage+1); });
    controls(); accountStatus.textContent='Введите тестовые данные. Реальные пароли на стенде запрещены.';
    void load(1);
    return true;
  }
  Object.defineProperty(window,'CHRDKPrivateForumStage',{value:Object.freeze({start}),writable:false,configurable:false});
})();
