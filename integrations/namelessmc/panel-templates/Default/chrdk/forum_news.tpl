<div class="alert alert-info">
    <strong>Автоновости GitHub → форум</strong><br>
    При первой успешной проверке старые релизы запоминаются без создания тем. Проверка запускается при посещении сайта не чаще раза в 10 минут; без посещений она не работает. При ошибке повтор через 2 минуты. Публикуются стабильные релизы и RC из последних 30.
</div>
{if isset($CHRDK_NEWS_LAST)}
<p>Последняя проверка: {if $CHRDK_NEWS_LAST.status == 'ready'}успешно{else}ошибка — проверьте журнал PHP и настройки{/if}.</p>
{else}
<p>Проверок пока не было.</p>
{/if}
<form method="post" action="">
    <div class="form-group">
        <label for="chrdk-forum">Раздел для новостей</label>
        <select class="form-control" id="chrdk-forum" name="chrdk_forum">
            <option value="">Выберите форум</option>
            {foreach from=$CHRDK_NEWS_FORUMS item=forum}<option value="{$forum.id}"{if $forum.id == $CHRDK_NEWS_FORUM} selected{/if}>{$forum.title|escape:'html'}</option>{/foreach}
        </select>
    </div>
    <p>Автор публикаций: <strong>{$CHRDK_NEWS_AUTHOR|escape:'html'}</strong>. После первой проверки смена аккаунта автора и раздела требует отдельного переноса. Переименование того же аккаунта допускается.</p>
    <div class="form-group form-check">
        <input type="checkbox" class="form-check-input" id="chrdk-enabled" name="chrdk_enabled" value="1"{if $CHRDK_NEWS_ENABLED} checked{/if}>
        <label class="form-check-label" for="chrdk-enabled">Включить автопубликацию</label>
    </div>
    <input type="hidden" name="token" value="{$TOKEN}">
    <button type="submit" class="btn btn-primary">Сохранить</button>
</form>
