'use strict';
// Test-only page. No default network transport; it cannot activate on the real site.
(() => {
  const get = id => document.getElementById(id);
  const bindForm = get('binding-form'), loginForm = get('login-form');
  // Even if a control is accidentally enabled, never fall back to browser form navigation.
  bindForm.addEventListener('submit', event => event.preventDefault());
  loginForm.addEventListener('submit', event => event.preventDefault());
  let started = false, busy = false;
  function start(send) {
    if (started || location.protocol !== 'https:' || location.host !== 'staging.invalid' || typeof send !== 'function') return false;
    started = true;
    const bindFields=get('binding-fields'), loginFields=get('login-fields');
    function disabled(value) { bindFields.disabled=value; loginFields.disabled=value; }
    async function post(route, data) {
      const endpoints={bind:'/api-private.php?route=bind',login:'/api-private.php?route=login'};
      if (!Object.hasOwn(endpoints,route)) throw new Error('invalid route');
      const result=await send(endpoints[route],{method:'POST',headers:{'Accept':'application/json','Content-Type':'application/json'},
        body:JSON.stringify(data),credentials:'same-origin',cache:'no-store',redirect:'error',referrerPolicy:'no-referrer'});
      if (!result || !result.ok || typeof result.json!=='function') throw new Error('failed');
      const body=await result.json();
      if (!body || body.ok!==true) throw new Error('failed');
      return body;
    }
    bindForm.addEventListener('submit', () => {
      if (busy) return;
      const name=get('binding-name').value, code=get('binding-code').value;
      const password=get('binding-password').value, confirm=get('binding-confirm').value;
      get('binding-code').value=''; get('binding-password').value=''; get('binding-confirm').value='';
      if (!/^[A-Za-z0-9_]{1,16}$/.test(name) || !/^[A-Za-z0-9_-]{32}$/.test(code)
          || password.length<12 || password.length>128 || password!==confirm) {
        get('binding-status').textContent='Проверьте ник, код и совпадение паролей сайта.'; return;
      }
      busy=true; disabled(true); get('binding-status').textContent='Проверяем привязку…';
      void post('bind',{name,code,password}).then(() => {
        get('login-name').value=name;
        get('binding-status').textContent='Аккаунт привязан. Теперь войдите с паролем сайта.';
      }).catch(() => { get('binding-status').textContent='Не удалось привязать аккаунт. Получите новый код и попробуйте снова.'; })
        .finally(() => { busy=false; disabled(false); });
    });
    loginForm.addEventListener('submit', () => {
      if (busy) return;
      const name=get('login-name').value, password=get('login-password').value, remember=get('remember').checked;
      get('login-password').value='';
      if (!/^[A-Za-z0-9_]{1,16}$/.test(name) || password.length<12 || password.length>128) {
        get('login-status').textContent='Проверьте ник и пароль сайта.'; return;
      }
      busy=true; disabled(true); get('login-status').textContent='Проверяем вход…';
      // Legacy test API has a totp field: empty means no game code is requested or sent.
      void post('login',{name,password,totp:'',remember}).then(() => { get('login-status').textContent='Тестовый вход выполнен.'; })
        .catch(() => { get('login-status').textContent='Не удалось войти. Проверьте данные и попробуйте снова.'; })
        .finally(() => { busy=false; disabled(false); });
    });
    disabled(false);
    get('binding-status').textContent='Тестовая привязка готова.';
    get('login-status').textContent='Тестовый вход готов.';
    return true;
  }
  Object.defineProperty(window,'startSeparateLoginTest',{value:start,writable:false,configurable:false});
})();
