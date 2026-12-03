(() => {
    'use strict';
    const button = document.querySelector('.chrdk-copy-address');
    const status = document.querySelector('.chrdk-copy-status');
    if (!button || !status) return;
    const address = 'mc.chrdk.space';
    let statusTimer;
    function report(message) {
        status.textContent = message;
        clearTimeout(statusTimer);
        statusTimer = setTimeout(() => { status.textContent = ''; }, 4000);
    }
    function copyFallback() {
        const field = document.createElement('textarea');
        field.value = address;
        field.setAttribute('readonly', '');
        field.style.position = 'fixed';
        field.style.left = '-9999px';
        document.body.appendChild(field);
        field.select();
        let copied = false;
        try { copied = document.execCommand('copy'); } catch (_) { /* manual selection remains available */ }
        field.remove();
        button.focus({preventScroll: true});
        return copied;
    }
    button.addEventListener('click', async () => {
        let copied = false;
        if (navigator.clipboard && window.isSecureContext) {
            try { await navigator.clipboard.writeText(address); copied = true; } catch (_) { /* try fallback */ }
        }
        if (!copied) copied = copyFallback();
        report(copied ? 'Адрес скопирован' : 'Не удалось скопировать — выделите адрес вручную');
    });
})();
