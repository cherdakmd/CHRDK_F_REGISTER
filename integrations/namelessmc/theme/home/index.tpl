{include file='header.tpl'}
{include file='navbar.tpl'}
<link rel="stylesheet" href="{$TEMPLATE.path|escape:'html'}css/chrdk-home.css?v=5">

{if isset($HOME_SESSION_FLASH)}
<div class="ui success icon message"><i class="check icon"></i><div class="content"><div class="header">{$SUCCESS_TITLE}</div>{$HOME_SESSION_FLASH}</div></div>
{/if}
{if isset($HOME_SESSION_ERROR_FLASH)}
<div class="ui error icon message"><i class="x icon"></i><div class="content"><div class="header">{$ERROR_TITLE}</div>{$HOME_SESSION_ERROR_FLASH}</div></div>
{/if}

<main class="chrdk-home">
    <section class="chrdk-hero" aria-labelledby="chrdk-hero-title">
        <h1 id="chrdk-hero-title" class="chrdk-visually-hidden">Чердак — сервер Minecraft</h1>
        <div class="chrdk-hero-inner">
            <div class="chrdk-address"><button class="chrdk-copy-address" type="button" aria-label="Скопировать адрес сервера mc.chrdk.space"><span class="chrdk-address-icon" aria-hidden="true">✦</span><span class="chrdk-address-text"><span class="chrdk-address-label">АДРЕС СЕРВЕРА</span><code>mc.chrdk.space</code></span><span class="chrdk-address-copy" aria-hidden="true">КОПИРОВАТЬ <span>↗</span></span></button></div>
            <span class="chrdk-copy-status" role="status" aria-live="polite"></span>
        </div>
        <div class="chrdk-hero-bottom" aria-hidden="true"><span>ЧЕРДАК / МИР ДЛЯ СВОИХ</span><span>ИССЛЕДУЙ · СОЗДАВАЙ · ОБЩАЙСЯ</span></div>
    </section>

    <nav class="chrdk-discover" aria-label="Быстрые переходы главной">
        <a class="chrdk-discover-item" href="#chrdk-updates"><span class="chrdk-discover-icon" aria-hidden="true">✦</span><span><small>ЧТО НОВОГО</small><strong>Истории Чердака</strong></span><span class="chrdk-discover-arrow" aria-hidden="true">↗</span></a>
        {if isset($NAV_LINKS.forum.link)}<a class="chrdk-discover-item" href="{$NAV_LINKS.forum.link|escape:'html'}"><span class="chrdk-discover-icon" aria-hidden="true">⌘</span><span><small>ВМЕСТЕ ИНТЕРЕСНЕЕ</small><strong>Наше сообщество</strong></span><span class="chrdk-discover-arrow" aria-hidden="true">↗</span></a>{/if}
    </nav>

    <div class="chrdk-home-grid" id="chrdk-updates">
        <div class="chrdk-section-heading"><div><span class="chrdk-eyebrow">СООБЩЕСТВО ЧЕРДАКА</span><h2 id="chrdk-community-title">Истории и обсуждения</h2></div>
            {if isset($NAV_LINKS.forum.link)}<a href="{$NAV_LINKS.forum.link|escape:'html'}">Все обсуждения <span aria-hidden="true">↗</span></a>{/if}
        </div>
        <section class="chrdk-main-column" aria-labelledby="chrdk-community-title">
            {if $HOME_TYPE === 'news'}
                {foreach from=$NEWS item=item}
                <article class="ui fluid card chrdk-forum-post">
                    <div class="content">
                        <div class="header">{if isset($item.label)}{$item.label}{/if} <a href="{$item.url}" data-toggle="popup">{$item.title}</a>
                            <div class="ui popup wide transition hidden"><h4 class="ui header">{$item.title}</h4>{$BY|capitalize} <a style="{$item.author_style}" href="{$item.author_url}">{$item.author_name}</a> | {$item.date}</div>
                        </div>
                        <div class="meta" data-toggle="tooltip" data-content="{$item.date}">{$item.time_ago}</div>
                        <div class="description forum_post">{$item.content}</div>
                    </div>
                    <div class="extra content"><div class="right floated author"><img class="ui avatar image" src="{$item.author_avatar}" alt="{$item.author_name}"> <a style="{$item.author_style}" href="{$item.author_url}" data-poload="{$USER_INFO_URL}{$item.author_id}">{$item.author_name}</a></div>
                        <a class="ui mini primary button" href="{$item.url}">{$READ_FULL_POST}</a>
                    </div>
                </article>
                {foreachelse}
                    <div class="chrdk-empty">{$NO_NEWS}</div>
                {/foreach}
            {elseif $HOME_TYPE === 'custom'}
                <div class="chrdk-custom-content">{$CUSTOM_HOME_CONTENT}</div>
            {/if}
            <div class="chrdk-invitation"><div><span class="chrdk-eyebrow">ТВОЁ МЕСТО В ИСТОРИИ</span><h3>Есть что рассказать?</h3><p>Покажи постройку, задай вопрос или поделись идеей с другими игроками.</p></div>
                {if isset($NAV_LINKS.forum.link)}<a class="chrdk-button chrdk-button-secondary" href="{$NAV_LINKS.forum.link|escape:'html'}">К сообществу <span aria-hidden="true">↗</span></a>{/if}
            </div>
            {if count($WIDGETS_LEFT)}<div class="chrdk-widgets-left">{foreach from=$WIDGETS_LEFT item=widget}{$widget}{/foreach}</div>{/if}
        </section>
        <div class="chrdk-sidebar-heading"><span class="chrdk-eyebrow">В КУРСЕ СОБЫТИЙ</span></div>
        <aside class="chrdk-sidebar" aria-label="Игровой чат и виджеты сайта">
            <section class="chrdk-chat" aria-labelledby="chrdk-chat-title">
                <div class="chrdk-chat-heading"><div><span class="chrdk-eyebrow">НА СЕРВЕРЕ</span><h2 id="chrdk-chat-title">Игровой чат</h2></div><span class="chrdk-chat-state">НЕ ПОДКЛЮЧЁН</span></div>
                <div class="chrdk-chat-empty"><span class="chrdk-chat-icon" aria-hidden="true">✦</span><p>Здесь будет глобальный игровой чат.</p><span>Подключение пока не настроено.</span></div>
            </section>
            {foreach from=$WIDGETS_RIGHT item=widget}{$widget}{/foreach}
        </aside>
    </div>
</main>
<script src="{$TEMPLATE.path|escape:'html'}js/chrdk-home.js?v=1" defer></script>
{include file='footer.tpl'}
