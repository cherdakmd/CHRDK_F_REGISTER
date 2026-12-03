<?php
declare(strict_types=1);
$root = $argv[1] ?? '';
require_once $root . '/libs/Smarty.class.php';
$s = new Smarty(); $sec = new Smarty_Security($s);
$sec->php_modifiers = ['escape','count','key','round','ucfirst','defined','date','explode','implode','strtolower','strtoupper'];
$sec->php_functions = ['isset','empty','count','sizeof','in_array','is_array','time','nl2br','is_numeric','file_exists','array_key_exists'];
$templates = realpath(__DIR__.'/../panel-templates/Default'); $sec->secure_dir = [$templates]; $s->enableSecurity($sec);
$cache = sys_get_temp_dir().'/chrdk-news-smarty-'.bin2hex(random_bytes(6)); mkdir($cache); $s->setCompileDir($cache); $s->setTemplateDir($templates);
$s->assign(['CHRDK_NEWS_ENABLED'=>true,'CHRDK_NEWS_FORUM'=>3,'CHRDK_NEWS_AUTHOR'=>'<bad>','CHRDK_NEWS_FORUMS'=>[['id'=>3,'title'=>'<script>']], 'CHRDK_NEWS_LAST'=>['status'=>'ready'], 'TOKEN'=>'test-token']);
$html = $s->fetch('chrdk/forum_news.tpl');
if (!str_contains($html, '&lt;script&gt;') || str_contains($html, '<script>') || !str_contains($html, '&lt;bad&gt;') || !str_contains($html, 'test-token')) throw new RuntimeException('Invalid or unescaped form');
echo "Forum news settings Smarty security and escaping passed\n";
