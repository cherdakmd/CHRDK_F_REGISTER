<?php
// Uses the actual NamelessMC 2.2.5 Module/Widget base classes with small runtime doubles.
// This is not an installed NamelessMC or an HTTP/database integration test.
declare(strict_types=1);
$root = $argv[1] ?? '';
if (!is_file($root . '/core/classes/Core/Module.php')) throw new RuntimeException('Pass NamelessMC 2.2.5 source root');
define('ROOT_PATH', sys_get_temp_dir());
class Cache {
    private string $name = '';
    public function __construct($options = null) {}
    public function setCache(string $name): self { $this->name = $name; return $this; }
    public function isCached(string $key): bool { return $this->name === 'widgets'; }
    public function retrieve(string $key) {
        if ($this->name === 'widgets') return (object) ['location' => 'right', 'order' => 10, 'pages' => ['index']];
        return ['next' => time() + 600, 'status' => 'ready', 'releases' => [[
            'title' => 'Тест <img>', 'url' => 'https://github.com/cherdakmd/CHRDK_F_REGISTER/releases/tag/rc-1',
            'date' => '2026-06-15', 'prerelease' => true,
        ]]];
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
if ($module->getName() !== 'ChrdkReleases' || count($widgets->added) !== 1) throw new RuntimeException('widget not registered');
$widget = $widgets->added[0];
$widget->initialise();
$html = $widget->display();
if (!str_contains($html, 'CHRDK') || !str_contains($html, 'Предварительная версия') || !str_contains($html, '&lt;img&gt;') || str_contains($html, '<img>')) throw new RuntimeException('widget output');
echo "NamelessMC base-class contract passed\n";
