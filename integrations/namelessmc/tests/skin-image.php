<?php
declare(strict_types=1);
require_once __DIR__ . '/../modules/ChrdkSkins/SkinImages.php';
function skinCheck(bool $value, string $description): void { if (!$value) throw new RuntimeException($description); }
$skin = imagecreatetruecolor(64, 64);
imagealphablending($skin, false); imagesavealpha($skin, true);
$transparent = imagecolorallocatealpha($skin, 0, 0, 0, 127); imagefill($skin, 0, 0, $transparent);
$red = imagecolorallocatealpha($skin, 220, 0, 0, 0); imagefilledrectangle($skin, 8, 8, 15, 15, $red);
$blue = imagecolorallocatealpha($skin, 0, 0, 220, 0); imagesetpixel($skin, 40, 8, $blue);
ob_start(); imagepng($skin); $png = ob_get_clean();
skinCheck(ChrdkSkinImages::validPng($png), 'valid skin PNG');
if (isset($argv[1])) file_put_contents($argv[1], $png);
skinCheck(!ChrdkSkinImages::validPng('<svg></svg>') && !ChrdkSkinImages::validPng(str_repeat('a', 150000)), 'reject invalid/large');
skinCheck(!ChrdkSkinImages::validHash('../evil') && !ChrdkSkinImages::validHash(str_repeat('f', 65)) && ChrdkSkinImages::validHash(str_repeat('f', 64)), 'strict hash');
$face = ChrdkSkinImages::face($png, 32); skinCheck(is_string($face), 'face');
$im = imagecreatefromstring($face); skinCheck(imagesx($im) === 32 && imagesy($im) === 32, 'size');
$a = imagecolorsforindex($im, imagecolorat($im, 10, 10));
$b = imagecolorsforindex($im, imagecolorat($im, 0, 0));
skinCheck($a['red'] > 200 && $a['blue'] < 20 && $b['blue'] > 200 && $b['red'] < 20, 'face and hat overlay');
$bounded = imagecreatefromstring(ChrdkSkinImages::face($png, 2000)); skinCheck(imagesx($bounded) === 256, 'size bound');
echo "Skin PNG validation, face and transparent overlay passed\n";
