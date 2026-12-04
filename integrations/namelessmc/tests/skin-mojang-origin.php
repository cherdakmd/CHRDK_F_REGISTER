<?php
declare(strict_types=1);
// Opt-in network integration against a known public Mojang texture, never a user server.
if (getenv('GITHUB_ACTIONS') !== 'true') throw new RuntimeException('CI only');
$root=sys_get_temp_dir().'/chrdk-mojang-origin-'.bin2hex(random_bytes(8));
mkdir($root.'/cache',0700,true); define('ROOT_PATH',$root);
require_once __DIR__.'/../modules/ChrdkSkins/SkinCache.php';
require_once __DIR__.'/../modules/ChrdkSkins/SkinImages.php';
$hash='cb50beab76e56472637c304a54b330780e278decb017707bf7604e484e4d6c9f';
try {
    $skin=ChrdkSkinImages::fetch($hash);
    if (!is_string($skin) || !ChrdkSkinImages::validPng($skin) || ChrdkSkinImages::face($skin,64) === null) throw new RuntimeException('Mojang fetch or PNG face failed');
    if (ChrdkSkinImages::fetch($hash) !== $skin || !is_file($root.'/cache/chrdk-skins/'.$hash.'.png.cache')) throw new RuntimeException('positive cache failed');
    echo "Real public Mojang texture -> bounded fetch -> PNG face and cache passed\n";
} finally {
    foreach (glob($root.'/cache/chrdk-skins/*') ?: [] as $file) @unlink($file);
    @rmdir($root.'/cache/chrdk-skins'); @rmdir($root.'/cache'); @rmdir($root);
}
