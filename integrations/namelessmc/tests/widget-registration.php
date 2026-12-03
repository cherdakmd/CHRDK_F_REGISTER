<?php
// Real 2.2.5 WidgetBase/Module with an in-memory DB that models VARCHAR(20).
// This checks registration order and name length, not a real MySQL installation.
declare(strict_types=1);
$root = $argv[1] ?? '';
if (!is_file($root . '/core/classes/Core/Module.php')) throw new RuntimeException('Pass NamelessMC 2.2.5 source root');
define('ROOT_PATH', sys_get_temp_dir());
class Cache {
    private static array $data = [];
    private string $name = '';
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
    private static ?self $instance = null;
    public array $rows = [];
    public static function getInstance(): self { return self::$instance ??= new self(); }
    public function get(string $table, array $where): FakeResult {
        if ($table !== 'widgets' || $where[0] !== 'name') throw new RuntimeException('Unexpected query');
        return new FakeResult($this->rows[$where[1]] ?? null);
    }
    public function insert(string $table, array $data): void {
        if ($table !== 'widgets') throw new RuntimeException('Unexpected table');
        $data['name'] = substr($data['name'], 0, 20); // non-strict MySQL can silently truncate
        $data['id'] = count($this->rows) + 1;
        $this->rows[$data['name']] = (object) $data;
    }
}
class User {}
class Pages { public function getActivePage(): array { return ['widgets' => true]; } }
class TemplateEngine {}
class TemplateBase { public function getEngine(): TemplateEngine { return new TemplateEngine(); } }
class Widgets {
    public array $added = [];
    public function add(AbstractWidget $widget): void { $this->added[] = $widget; }
}
require_once $root . '/core/classes/Core/Module.php';
require_once $root . '/core/classes/Widgets/WidgetData.php';
require_once $root . '/core/classes/Widgets/AbstractWidget.php';
require_once $root . '/core/classes/Widgets/WidgetBase.php';
require_once __DIR__ . '/../modules/ChrdkReleases/init.php';
$widgets = new Widgets();
$module->onPageLoad(new User(), new Pages(), new Cache(), null, [], $widgets, new TemplateBase());
if (count($widgets->added) !== 1) throw new RuntimeException('Widget was not registered');
$name = $widgets->added[0]->getName();
if (strlen($name) > 20) throw new RuntimeException('Widget name exceeds NamelessMC VARCHAR(20)');
// widgets.php queries the row ID before calling getOrder() in the list entry.
$row = DB::getInstance()->get('widgets', ['name', $name])->first();
if (!$row || !is_int($row->id) || $row->id < 1) throw new RuntimeException('Missing widget ID in initial panel render');
$widgets2 = new Widgets();
$module->onPageLoad(new User(), new Pages(), new Cache(), null, [], $widgets2, new TemplateBase());
if (count(DB::getInstance()->rows) !== 1) throw new RuntimeException('Widget row duplicated');
echo "Widget registration and 20-character limit checks passed\n";
