<?php
declare(strict_types=1);
require_once __DIR__ . '/../modules/ChrdkSkins/SkinSnapshot.php';
require_once $argv[1] . '/core/classes/Avatars/AvatarSourceBase.php';
require_once __DIR__ . '/../modules/ChrdkSkins/SkinAvatarSource.php';
require_once __DIR__ . '/../modules/ChrdkSkins/SkinUrls.php';
class URL { public static function getSelfURL(): string { return 'https://site.example'; } public static function build(string $path, string $params): string { return $path . '?' . $params; } }
function checkSkin(bool $v, string $m): void { if (!$v) throw new RuntimeException($m); }
class FakeStatement {
    public array $args = []; public $value = false;
    public function execute($args): void { $this->args = $args; }
    public function fetchColumn() { return $this->value; }
}
class FakePdo {
    public FakeStatement $stmt;
    public function __construct() { $this->stmt = new FakeStatement(); }
    public function prepare($sql): FakeStatement {
        checkSkin(str_contains($sql, 'ui.verified = 1') && str_contains($sql, 'p.server_id = ?') && str_contains($sql, 'ui.identifier = ?'), 'verified binding required');
        return $this->stmt;
    }
}
class DB {
    private static ?self $instance = null; public FakePdo $pdo;
    public function __construct() { $this->pdo = new FakePdo(); }
    public static function getInstance(): self { return self::$instance ??= new self(); }
    public function getPDO(): FakePdo { return $this->pdo; }
}
class OriginalAvatar extends AvatarSourceBase {
    public function getUrlToFormat(string $perspective): string { return 'https://old.example/{identifier}/{size}'; }
}
$hash = str_repeat('a', 64); $uuid = '00112233-4455-6677-8899-aabbccddeeff';
$json = json_encode(['v'=>1, 'skin'=>['texture'=>$hash,'model'=>'slim']], JSON_THROW_ON_ERROR);
checkSkin(ChrdkSkinSnapshot::parse($json) === ['texture'=>$hash,'model'=>'slim'], 'valid skin');
foreach (['unavailable', '{}', '{"v":2}', '{"v":1,"skin":{"texture":"http://evil","model":"slim"}}', '{"v":1,"skin":{"texture":"'. $hash .'","model":"bad"}}'] as $bad) checkSkin(ChrdkSkinSnapshot::parse($bad) === null, 'invalid skin');
$stmt = DB::getInstance()->pdo->stmt; $stmt->value = $json;
checkSkin(ChrdkSkinSnapshot::read($uuid)['texture'] === $hash, 'read skin');
checkSkin($stmt->args[0] === 1 && bin2hex($stmt->args[1]) === str_replace('-', '', $uuid) && $stmt->args[2] === 'chrdkprofile_snapshot' && $stmt->args[3] === 'Minecraft', 'pinned identity');
$source = new ChrdkSkinAvatarSource(new OriginalAvatar());
checkSkin($source->getAvatarForUser($uuid, 1, 'face', 128) === 'https://site.example/chrdk-skin?u=' . rawurlencode($uuid) . '&v=' . $hash . '&type=face&s=128', 'face URL');
$stmt->value = false;
$source = new ChrdkSkinAvatarSource(new OriginalAvatar());
checkSkin(str_starts_with($source->getAvatarForUser($uuid, 1, 'face', 64), 'https://old.example/'), 'fallback on unverified/missing');
checkSkin(ChrdkSkinSnapshot::read('../evil') === null && ChrdkSkinSnapshot::read(str_repeat('-',100) . str_replace('-', '', $uuid)) === null, 'invalid identity');
checkSkin(str_starts_with($source->getAvatar($uuid, 'face'), 'https://old.example/'), 'UUID alone never authorizes website skin');
checkSkin($source->fallbackUrl($uuid, 999) === 'https://old.example/' . rawurlencode($uuid) . '/256', 'bounded fallback');
echo "Skin allowlist, binding, model and avatar fallback passed\n";
