<?php
declare(strict_types=1);
$root = $argv[1] ?? '';
require_once $root . '/libs/Smarty.class.php';
$tmp = sys_get_temp_dir() . '/chrdk-skin-test-' . bin2hex(random_bytes(6));
if (!mkdir($tmp,0700,true) || !mkdir($tmp.'/cache',0700,true)) throw new RuntimeException('fixture directories');
copy(__DIR__ . '/../theme/widgets/minecraft_account.tpl', $tmp . '/widget.tpl');
$smarty = new Smarty(); $sec = new Smarty_Security($smarty);
$sec->php_modifiers = ['escape']; $sec->php_functions = ['isset']; $sec->secure_dir = [$tmp];
$smarty->enableSecurity($sec); $smarty->setCompileDir($tmp.'/cache'); $smarty->setTemplateDir($tmp);
$smarty->assign(['MINECRAFT_ACCOUNT'=>'Minecraft', 'LAST_SEEN_TEXT'=>'Seen', 'ALL_UNKNOWN'=>true, 'SERVER_UNKNOWN'=>true,
 'LAST_ONLINE_AGO'=>'now', 'LAST_ONLINE_SERVER'=>'Unknown', 'ON'=>'on', 'MINECRAFT_FONT_URL'=>'/font', 'SKINVIEW_3D_JS_URL'=>'/skinview.js',
 'UUID'=>'00112233445566778899aabbccddeeff', 'USERNAME'=>"Steve';alert(1);//",
 'CHRDK_SKIN_URL'=>'https://skin-fixture.invalid/chrdk-skin/?u=abc&v=def&type=skin&s=128', 'CHRDK_SKIN_MODEL'=>'slim']);
$html=$smarty->fetch('widget.tpl');
if (!str_contains($html, 'https://skin-fixture.invalid/chrdk-skin/') || !str_contains($html, 'model: "slim"') || str_contains($html, "nameTag = 'Steve';alert")) throw new RuntimeException('skin model or JS escaping');
if (isset($argv[2])) {
    file_put_contents($argv[2] . '-slim.html', $html);
    $smarty->assign('CHRDK_SKIN_MODEL', 'classic');
    file_put_contents($argv[2] . '-classic.html', $smarty->fetch('widget.tpl'));
}
$smarty->clearAssign('CHRDK_SKIN_URL'); $html=$smarty->fetch('widget.tpl');
if (!str_contains($html, 'https://crafthead.net/skin/')) throw new RuntimeException('fallback missing');
echo "Skin widget Smarty and Javascript escaping passed\n";
