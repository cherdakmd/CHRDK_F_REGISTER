#!/usr/bin/env python3
"""Build a self-contained fictional site design preview. Not a production deployment."""
import argparse
import base64
import json
from pathlib import Path
import preview

SITE=Path(__file__).resolve().parents[1]/'src/main/resources/site'

def build(output: Path):
    html=(SITE/'index.html').read_text(encoding='utf-8')
    css=(SITE/'style.css').read_text(encoding='utf-8')
    app=(SITE/'app.js').read_text(encoding='utf-8')
    if '</style' in css.lower() or '</script' in app.lower(): raise ValueError('Unsafe inline asset')
    tag='<link rel="stylesheet" href="/style.css"><script src="/app.js" defer></script>'
    if html.count(tag)!=1 or html.count('src="/hero.png"')!=1 or html.count('</body></html>')!=1:
        raise ValueError('Unexpected site layout')
    html=html.replace(tag,'<style>'+css+'</style>')
    image=base64.b64encode((SITE/'hero.png').read_bytes()).decode('ascii')
    html=html.replace('src="/hero.png"','src="data:image/png;base64,'+image+'"')
    html=html.replace('ОБТ САЙТА · ТОЛЬКО ПРОСМОТР','ЛОКАЛЬНЫЙ ПРЕДПРОСМОТР · ДАННЫЕ ВЫМЫШЛЕННЫЕ')
    marker='<p id="chat-status"'
    if html.count(marker)!=1: raise ValueError('Unexpected chat layout')
    html=html.replace(marker,'<p class="chat-demo">Пример чата: сообщения вымышленные.</p>'+marker)
    topics=json.dumps(json.loads(preview.demo_forum())['topics'],ensure_ascii=True).replace('<','\\u003c')
    mock='''
// Completely offline demo: no real site, account or chat requests.
const offlineTopics=DATA;
window.fetch=async function(url) {
  if (typeof url === 'string' && url.startsWith('/api/forum?')) {
    const p=new URL(url,'https://offline.invalid').searchParams;
    const q=(p.get('q')||'').trim().toLowerCase(), cat=p.get('category')||'', sort=p.get('sort')||'recent';
    const filtered=offlineTopics.slice().reverse().filter(t=>(!cat||t.category===cat)&&(!q||[t.title,t.body,t.author,...t.replies.flatMap(r=>[r.author,r.body])].some(v=>v.toLowerCase().includes(q))));
    filtered.sort((a,b)=>Number(b.pinned)-Number(a.pinned) || (sort==='replies' ? b.replies.length-a.replies.length : 0) || (sort==='oldest' ? a.createdAt.localeCompare(b.createdAt) : b.createdAt.localeCompare(a.createdAt)));
    const pages=Math.max(1,Math.ceil(filtered.length/10)),page=Math.min(Math.max(1,Number(p.get('page'))||1),pages);
    return {ok:true,json:async()=>({available:true,demo:true,topics:filtered.slice((page-1)*10,page*10),totalTopics:offlineTopics.length,totalMatches:filtered.length,page,pages,pageSize:10})};
  }
  if(url==='/api/news') return {ok:true,json:async()=>({status:'disabled',releases:[]})};
  if(url==='/api/chat') return {ok:true,json:async()=>({available:true,messages:[{playerName:'Alex',text:'Всем привет! Кто сегодня строит?'},{playerName:'Steve',text:'Я собираюсь исследовать новые места.'},{playerName:'Lina',text:'Увидимся на сервере!'}]})};
  return {ok:false,json:async()=>({available:false})};
};
'''.replace('DATA',topics)
    html=html.replace('</body></html>','<script>'+mock+'\n'+app+'\ndocument.getElementById("chat-refresh").click();</script></body></html>')
    output.parent.mkdir(parents=True,exist_ok=True)
    output.write_text(html,encoding='utf-8')

if __name__=='__main__':
    parser=argparse.ArgumentParser()
    parser.add_argument('--output',type=Path,required=True)
    build(parser.parse_args().output)
