<?php
// Render the actual homepage template with Smarty 4 and the NamelessMC security policy.
// Header/navbar/footer and page data are fixtures, not a full installed NamelessMC.
declare(strict_types=1);
$smartyRoot = $argv[1] ?? '';
if (!is_file($smartyRoot . '/libs/Smarty.class.php')) throw new RuntimeException('Pass Smarty 4 source root');
require_once $smartyRoot . '/libs/Smarty.class.php';
$root = sys_get_temp_dir() . '/chrdk-home-test-' . bin2hex(random_bytes(8));
$templates = $root . '/custom/templates/CHRDKDark';
if (!mkdir($templates, 0700, true) || !mkdir($root . '/cache', 0700, true)) throw new RuntimeException('Cannot create fixture');
copy(__DIR__ . '/../theme/home/index.tpl', $templates . '/index.tpl');
file_put_contents($templates . '/header.tpl', '<!doctype html><html><head><meta charset="utf-8"></head><body id="page-index" class="dark">');
file_put_contents($templates . '/navbar.tpl', '<div class="fixture-navbar">Menu</div><div class="ui masthead">Default banner</div><div class="ui container">');
file_put_contents($templates . '/footer.tpl', '</div></body></html>');
$smarty = new Smarty();
$security = new Smarty_Security($smarty);
$security->php_modifiers = ['escape','count','key','round','ucfirst','defined','date','explode','implode','strtolower','strtoupper'];
$security->php_functions = ['isset','empty','count','sizeof','in_array','is_array','time','nl2br','is_numeric','file_exists','array_key_exists'];
$security->secure_dir = [$root . '/custom/templates'];
$smarty->enableSecurity($security);
$smarty->setCompileDir($root . '/cache');
$smarty->setTemplateDir($templates);
$smarty->assign([
    'TEMPLATE' => ['path' => '/custom/templates/CHRDKDark/'],
    'NAV_LINKS' => ['forum' => ['link' => '/forum?foo=1&bar=2']],
    'HOME_TYPE' => 'news', 'BY' => 'by', 'USER_INFO_URL' => '/user/', 'READ_FULL_POST' => 'Открыть',
    'HOME_SESSION_FLASH' => 'Системное уведомление', 'SUCCESS_TITLE' => 'Успех',
    'NO_NEWS' => 'Пока нет постов',
    'NEWS' => [[
        'url' => '/forum/topic/1', 'title' => 'Пост сообщества', 'author_style' => '',
        'author_url' => '/profile/1', 'author_name' => 'Игрок', 'date' => '2026-01-01',
        'time_ago' => 'сейчас', 'content' => '<p>Содержимое форума</p>',
        'author_avatar' => '/avatar.png', 'author_id' => 1,
    ]],
    'WIDGETS_LEFT' => ['<div>Левый виджет</div>'],
    'WIDGETS_RIGHT' => ['<div>Новости GitHub</div>'],
]);
$html = $smarty->fetch('index.tpl');
foreach (['mc.chrdk.space', 'chrdk-copy-address', 'Пост сообщества', 'Содержимое форума', 'Левый виджет', 'Новости GitHub', 'Игровой чат', 'НЕ ПОДКЛЮЧЁН', 'Системное уведомление', 'href="#chrdk-updates"', 'Наше сообщество', '/forum?foo=1&amp;bar=2', 'chrdk-home.css?v=5', 'chrdk-home.js?v=1'] as $expected) {
    if (!str_contains($html, $expected)) throw new RuntimeException('Missing: ' . $expected);
}
if (substr_count($html, 'Новости GitHub') !== 1) throw new RuntimeException('Widget rendered more than once');
foreach (['Твой мир.', 'Твои люди.', 'Строй, исследуй и находи своих на Чердаке.', 'Открыть форум', 'Последние новости'] as $removed) {
    if (str_contains($html, $removed)) throw new RuntimeException('Removed hero content returned: ' . $removed);
}
if (substr_count($html, '<section class="chrdk-chat"') !== 1 || str_contains($html, '<form')) throw new RuntimeException('Chat placeholder must not send messages');
if (str_contains($html, 'mc.chrdk.space:25574')) throw new RuntimeException('Port should not be displayed');
$smarty->assign('HOME_TYPE', 'custom');
$smarty->assign('CUSTOM_HOME_CONTENT', '<p>Собственное содержание</p>');
$smarty->assign('NAV_LINKS', []);
$smarty->assign('WIDGETS_LEFT', []);
$smarty->assign('WIDGETS_RIGHT', []);
$custom = $smarty->fetch('index.tpl');
if (!str_contains($custom, 'Собственное содержание') || str_contains($custom, 'Новости GitHub') || str_contains($custom, 'Открыть форум') || str_contains($custom, 'Наше сообщество') || !str_contains($custom, 'chrdk-chat')) throw new RuntimeException('Custom-home, missing-forum or chat behavior');
$smarty->assign('HOME_TYPE', 'news');
$smarty->assign('NEWS', []);
$empty = $smarty->fetch('index.tpl');
if (!str_contains($empty, 'Пока нет постов') || str_contains($empty, 'Пост сообщества')) throw new RuntimeException('Empty news behavior');
if (isset($argv[2])) file_put_contents($argv[2], $html);
echo "Smarty 4 homepage render: news/custom/widgets/navigation passed\n";
