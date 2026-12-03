<?php
declare(strict_types=1);
$root = $argv[1] ?? '';
if (!is_file($root . '/core/classes/Widgets/ProfileWidgetBase.php')) throw new RuntimeException('Pass NamelessMC 2.2.5 source root');
require_once $root . '/core/classes/Widgets/AbstractWidget.php';
require_once $root . '/core/classes/Widgets/ProfileWidgetBase.php';
require_once __DIR__ . '/../modules/ChrdkProfile/ProfileWidget.php';
function ok(bool $condition, string $message): void { if (!$condition) throw new RuntimeException($message); }
$now = 1800000000;
$render = fn($json, $stamp = 1799999990) => ChrdkProfileWidget::render(['value' => $json, 'last_updated' => $stamp], $now);
$good = $render(json_encode(['v'=>1, 'title'=>'<script>alert(1)</script>', 'skills'=>['mining'=>15, 'fishing'=>1, 'private'=>900], 'achievements'=>0, 'password'=>'SECRET'], JSON_THROW_ON_ERROR));
ok(str_contains($good, '&lt;script&gt;') && !str_contains($good, '<script>'), 'title escaping');
ok(str_contains($good, 'Шахтёрство') && str_contains($good, '15') && str_contains($good, 'Рыбалка'), 'skills');
ok(str_contains($good, 'достижений:</strong> 0') && !str_contains($good, 'SECRET') && !str_contains($good, '900'), 'only allowlisted fields');
ok(str_contains($good, 'UTC') && str_contains($good, 'могут устареть'), 'staleness');
foreach (['', 'unavailable', '{}', '{"v":2,"title":"wrong"}', '{"v":1,"skills":{"mining":"50"},"achievements":-1}'] as $bad) {
    ok(str_contains($render($bad), 'недоступны'), 'invalid values must fail closed');
}
ok(str_contains($render('{"v":1,"title":"good"}', $now+301), 'недоступны'), 'future time');
ok(str_contains($render('{"v":1,"title":""}'), 'Пока нет'), 'known empty title');
ok(str_contains(ChrdkProfileWidget::render(null, $now), 'недоступны'), 'missing row');
echo "Game profile whitelist, escaping, unavailable, staleness and bounds passed\n";

// Real widget API, fake integration and statement: exercise verification gating
// and ensure the query is pinned to a single server, UUID and fixed placeholder.
class TemplateEngine {}
class FakeStatement {
    public array $args = [];
    public function execute(array $args): void { $this->args = $args; }
    public function fetch($mode) { return ['value'=>'{"v":1,"achievements":3}', 'last_updated'=>time()]; }
}
class FakePdo {
    public FakeStatement $statement;
    public function __construct() { $this->statement = new FakeStatement(); }
    public function prepare(string $sql): FakeStatement {
        ok(str_contains($sql, 'server_id = ? AND uuid = ? AND name = ?'), 'query must be pinned');
        return $this->statement;
    }
}
class DB {
    private static ?self $instance = null;
    public FakePdo $pdo;
    private function __construct() { $this->pdo = new FakePdo(); }
    public static function getInstance(): self { return self::$instance ??= new self(); }
    public function getPDO(): FakePdo { return $this->pdo; }
}
class FakeIntegration {
    public function __construct(public bool $verified, public string $uuid) {}
    public function exists(): bool { return true; }
    public function isVerified(): bool { return $this->verified; }
    public function data(): object { return (object)['identifier'=>$this->uuid]; }
}
class User {
    public function __construct(private ?FakeIntegration $integration) {}
    public function getIntegration(string $name): ?FakeIntegration { ok($name === 'Minecraft', 'wrong integration'); return $this->integration; }
}
$widget = new ChrdkProfileWidget(new TemplateEngine());
$widget->initialise(new User(null));
ok($widget->display() === '', 'unlinked account must not have a profile block');
$widget->initialise(new User(new FakeIntegration(false, '00112233445566778899aabbccddeeff')));
ok($widget->display() === '' && DB::getInstance()->pdo->statement->args === [], 'unverified account must not query or render');
$widget->initialise(new User(new FakeIntegration(true, 'invalid')));
ok($widget->display() === '', 'malformed identifier');
$widget->initialise(new User(new FakeIntegration(true, '00112233-4455-6677-8899-aabbccddeeff')));
$args = DB::getInstance()->pdo->statement->args;
ok($args[0] === 1 && bin2hex($args[1]) === '00112233445566778899aabbccddeeff' && $args[2] === 'chrdkprofile_snapshot', 'query binds correct identity and server');
ok(str_contains($widget->display(), 'достижений:</strong> 3'), 'verified profile renders snapshot');
echo "Game profile widget: verified-link gate, UUID binding and pinned query passed\n";

$extras = $render(json_encode([
    'v'=>1, 'paid_rank'=>'keeper', 'rebirths'=>3, 'playtime_seconds'=>7380,
    'guild'=>['name'=>'<script>Гильдия</script>', 'role'=>'officer'],
    'statistics'=>['mob_kills'=>1234, 'deaths'=>0, 'balance'=>500], 'blocks_mined'=>123456,
    'online'=>true, 'password'=>'SECRET'
], JSON_THROW_ON_ERROR));
ok(str_contains($extras, 'Хранитель') && str_contains($extras, 'Перерождений:</strong> 3'), 'rank and rebirths');
ok(str_contains($extras, '2 ч 3 мин') && str_contains($extras, '1 234') && str_contains($extras, '123 456'), 'time and statistics');
ok(str_contains($extras, '&lt;script&gt;Гильдия&lt;/script&gt;') && str_contains($extras, 'Офицер') && !str_contains($extras, '<script>'), 'guild escaping');
ok(!str_contains($extras, 'SECRET') && !str_contains($extras, '500') && !str_contains($extras, 'онлайн'), 'no private or stale online data');
$badExtras = $render('{"v":1,"paid_rank":"secret","rebirths":-1,"playtime_seconds":"0","guild":{"name":"bad","role":"secret"},"statistics":{"deaths":-1},"blocks_mined":-1}');
ok(str_contains($badExtras, 'недоступны'), 'invalid extra fields fail closed');
echo "Game profile extras, guild escaping and privacy passed\n";
