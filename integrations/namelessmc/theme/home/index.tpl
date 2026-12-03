{include file='header.tpl'}
{include file='navbar.tpl'}
<link rel="stylesheet" href="{$TEMPLATE.path|escape:'html'}css/chrdk-home.css?v=2">

{if isset($HOME_SESSION_FLASH)}
<div class="ui success icon message"><i class="check icon"></i><div class="content"><div class="header">{$SUCCESS_TITLE}</div>{$HOME_SESSION_FLASH}</div></div>
{/if}
{if isset($HOME_SESSION_ERROR_FLASH)}
<div class="ui error icon message"><i class="x icon"></i><div class="content"><div class="header">{$ERROR_TITLE}</div>{$HOME_SESSION_ERROR_FLASH}</div></div>
{/if}

<main class="chrdk-home">
    <section class="chrdk-hero" aria-labelledby="chrdk-hero-title">
        <div class="chrdk-hero-inner">
            <span class="chrdk-eyebrow"><span class="chrdk-dot" aria-hidden="true"></span> MINECRAFT · СООБЩЕСТВО</span>
            <h1 id="chrdk-hero-title">Твой мир.<br><span>Твои люди.</span></h1>
            <p>Строй, исследуй и находи своих на Чердаке.</p>
            <div class="chrdk-actions">
                {if isset($NAV_LINKS.forum.link)}<a class="chrdk-button chrdk-button-primary" href="{$NAV_LINKS.forum.link|escape:'html'}">Открыть форум <span aria-hidden="true">↗</span></a>{/if}
                <a class="chrdk-button chrdk-button-secondary" href="#chrdk-updates">Последние новости <span aria-hidden="true">↓</span></a>
            </div>
            <div class="chrdk-address"><span>АДРЕС СЕРВЕРА</span><button class="chrdk-copy-address" type="button" aria-label="Скопировать адрес сервера mc.chrdk.space"><code>mc.chrdk.space</code><span aria-hidden="true">КОПИРОВАТЬ ↗</span></button></div>
            <span class="chrdk-copy-status" role="status" aria-live="polite"></span>
        </div>
        <div class="chrdk-hero-bottom" aria-hidden="true"><span>ЧЕРДАК / МИР ДЛЯ СВОИХ</span><span>ИССЛЕДУЙ · СОЗДАВАЙ · ОБЩАЙСЯ</span></div>
    </section>

    <div class="chrdk-intro">
        <div><span class="chrdk-eyebrow">МЕСТО ВСТРЕЧИ</span><h2>Всё начинается <em>здесь.</em></h2></div>
        <p>Следи за обновлениями, делись идеями и присоединяйся к жизни сообщества.</p>
        {if isset($NAV_LINKS.forum.link)}<a href="{$NAV_LINKS.forum.link|escape:'html'}">На форум <span aria-hidden="true">↗</span></a>{/if}
    </div>

    <div class="chrdk-home-grid{if !count($WIDGETS_RIGHT)} chrdk-home-grid-full{/if}" id="chrdk-updates">
        <section class="chrdk-main-column" aria-labelledby="chrdk-community-title">
            <div class="chrdk-section-heading"><div><span class="chrdk-eyebrow">СООБЩЕСТВО ЧЕРДАКА</span><h2 id="chrdk-community-title">Истории и обсуждения</h2></div>
                {if isset($NAV_LINKS.forum.link)}<a href="{$NAV_LINKS.forum.link|escape:'html'}">Все обсуждения <span aria-hidden="true">↗</span></a>{/if}
            </div>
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
        {if count($WIDGETS_RIGHT)}
        <aside class="chrdk-sidebar" aria-label="Новости и виджеты сайта"><span class="chrdk-eyebrow">В КУРСЕ СОБЫТИЙ</span>
            {foreach from=$WIDGETS_RIGHT item=widget}{$widget}{/foreach}
        </aside>
        {/if}
    </div>
</main>
<script src="{$TEMPLATE.path|escape:'html'}js/chrdk-home.js?v=1" defer></script>
{include file='footer.tpl'}
