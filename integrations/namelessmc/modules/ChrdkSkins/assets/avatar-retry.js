/* Progressive enhancement: warm a bounded number of same-origin avatar URLs.
 * Existing fallback images remain visible if JS, the route or Mojang is unavailable.
 * No more than one request is active in this tab, with a minimum start interval. */
(() => {
    'use strict';
    const MAX_URLS = 24, MAX_ATTEMPTS = 3, MIN_INTERVAL_MS = 1100, DEADLINE_MS = 60000;
    const started = Date.now(), jobs = new Map(), queue = [];
    let running = false, nextStart = 0;

    function managedUrl(img) {
        const src = img.getAttribute('src');
        if (!src) return null;
        let url;
        try { url = new URL(src, document.baseURI); } catch (_) { return null; }
        if (url.origin !== location.origin || url.searchParams.get('type') !== 'face') return null;
        const route = url.searchParams.get('route');
        if (!(url.pathname.endsWith('/chrdk-skin/') || url.pathname.endsWith('/chrdk-skin') || route === '/chrdk-skin/' || route === '/chrdk-skin')) return null;
        if (!/^[a-f0-9]{32,64}$/.test(url.searchParams.get('v') || '')) return null;
        if (!/^(?:[0-9a-f]{32}|[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})$/i.test(url.searchParams.get('u') || '')) return null;
        url.searchParams.delete('retry');
        url.searchParams.delete('fresh');
        return url.href;
    }
    function add(img) {
        const url = managedUrl(img);
        if (!url) return;
        let job = jobs.get(url);
        if (!job) {
            if (jobs.size >= MAX_URLS || Date.now() - started >= DEADLINE_MS) return;
            job = {url, imgs: new Set(), attempts: 0};
            jobs.set(url, job); queue.push(job);
        }
        job.imgs.add(img);
        if (!running) void run();
    }
    function scan(node) {
        if (!(node instanceof Element)) return;
        if (node.tagName === 'IMG') add(node);
        node.querySelectorAll('img').forEach(add);
    }
    const delay = ms => new Promise(resolve => setTimeout(resolve, ms));
    async function run() {
        running = true;
        while (queue.length && Date.now() - started < DEADLINE_MS) {
            const job = queue.shift();
            if (![...job.imgs].some(img => img.isConnected && managedUrl(img) === job.url)) continue;
            await delay(Math.max(0, nextStart - Date.now()));
            if (Date.now() - started >= DEADLINE_MS) break;
            nextStart = Date.now() + MIN_INTERVAL_MS;
            const request = new URL(job.url); request.searchParams.set('retry', '1');
            const controller = new AbortController();
            const timer = setTimeout(() => controller.abort(), 10000);
            let again = false;
            try {
                const response = await fetch(request.href, {credentials: 'same-origin', cache: 'no-store', redirect: 'manual', signal: controller.signal});
                if (response.status === 503) again = true;
                else if (response.status === 200 && (response.headers.get('content-type') || '').toLowerCase().startsWith('image/png')) {
                    const blob = await response.blob();
                    if (blob.size <= 524288) {
                        const elements = [...job.imgs].filter(img => img.isConnected && managedUrl(img) === job.url);
                        if (elements.length) {
                            // Reload through the route, which rechecks the current binding;
                            // do not rely on blob: URLs, which a site's CSP may block.
                            const refreshed = new URL(job.url); refreshed.searchParams.set('fresh', '1');
                            elements.forEach(img => { img.src = refreshed.href; });
                        }
                    }
                }
            } catch (_) { again = true; }
            finally { clearTimeout(timer); }
            if (again && ++job.attempts < MAX_ATTEMPTS) queue.push(job);
        }
        running = false;
    }
    function start() {
        scan(document.documentElement);
        new MutationObserver(records => {
            for (const record of records) {
                if (record.type === 'attributes') add(record.target);
                else record.addedNodes.forEach(scan);
            }
        }).observe(document.documentElement, {subtree: true, childList: true, attributes: true, attributeFilter: ['src']});
    }
    if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', start, {once: true});
    else start();
})();
