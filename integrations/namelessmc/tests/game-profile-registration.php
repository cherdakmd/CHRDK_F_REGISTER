<?php
declare(strict_types=1);
$root = $argv[1] ?? '';
if (!is_file($root . '/core/classes/Core/Module.php')) throw new RuntimeException('Pass NamelessMC 2.2.5 source root');
define('ROOT_PATH', sys_get_temp_dir());
class Cache {
    private static array $data = []; private string $name = '';
    public function __construct($options = null) {}
    public function setCache(string $name): self { $this->name = $name; return $this; }
    public function isCached(string $key): bool { return isset(self::$data[$this->name][$key]); }
    public function retrieve(string $key) { return self::$data[$this->name][$key] ?? null; }
    public function store(string $key, $value): self { self::$data[$this->name][$key] = $value; return $this; }
}
class FakeResult {
    public function __construct(private ?object $row) {}
    public function count(): int { return $this->row === null ? 0 : 1; }
    public function first(): ?object { return $this->row; }
}
class DB {
    private static ?self $instance = null; public array $rows = [];
    public static function getInstance(): self { return self::$instance ??= new self(); }
    public function get(string $table, array $where): FakeResult { return new FakeResult($this->rows[$where[1]] ?? null); }
    public function insert(string $table, array $data): void {
        $data['name'] = substr($data['name'], 0, 20); $data['id'] = count($this->rows) + 1; $this->rows[$data['name']] = (object) $data;
    }
}
class User {}
class Pages { public function getActivePage(): array { return ['widgets'=>true]; } }
class TemplateEngine {}
class TemplateBase { public function getEngine(): TemplateEngine { return new TemplateEngine(); } }
class Widgets { public array $added = []; public function add(AbstractWidget $widget): void { $this->added[] = $widget; } }
require_once $root . '/core/classes/Core/Module.php';
require_once $root . '/core/classes/Widgets/WidgetData.php';
require_once $root . '/core/classes/Widgets/AbstractWidget.php';
require_once $root . '/core/classes/Widgets/ProfileWidgetBase.php';
require_once __DIR__ . '/../modules/ChrdkProfile/init.php';
$widgets = new Widgets();
$module->onPageLoad(new User(), new Pages(), new Cache(), null, [], $widgets, new TemplateBase());
if (count($widgets->added) !== 1 || !($widgets->added[0] instanceof ProfileWidgetBase)) throw new RuntimeException('Profile widget was not registered');
$name = $widgets->added[0]->getName();
if (strlen($name) > 20 || !DB::getInstance()->get('widgets', ['name', $name])->first()) throw new RuntimeException('Missing widget row');
$widgets2 = new Widgets();
$module->onPageLoad(new User(), new Pages(), new Cache(), null, [], $widgets2, new TemplateBase());
if (count(DB::getInstance()->rows) !== 1) throw new RuntimeException('Duplicate widget row');
echo "Game profile registration with NamelessMC widget classes passed\n";
