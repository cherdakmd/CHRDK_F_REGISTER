<?php
// CI-only, disposable MySQL. Uses actual NamelessMC DB, Cache, Module and Widgets classes.
declare(strict_types=1);
$root = $argv[1] ?? '';
if (getenv('GITHUB_ACTIONS') !== 'true' || getenv('CHRDK_DISPOSABLE_MYSQL') !== 'true') throw new RuntimeException('Disposable CI MySQL required');
if (!is_file($root . '/core/classes/Database/DB.php')) throw new RuntimeException('Pass NamelessMC source root');
$runtime = sys_get_temp_dir() . '/chrdk-nameless-widget-' . bin2hex(random_bytes(8));
if (!mkdir($runtime, 0700) || !mkdir($runtime . '/cache', 0700)) throw new RuntimeException('Cannot create temp directory');
define('ROOT_PATH', $runtime);
class Config {
    public static function get(string $key) {
        return ['mysql.host' => '127.0.0.1', 'mysql.db' => 'chrdk_ci', 'mysql.username' => 'root',
            'mysql.password' => 'ci-only-password', 'mysql.port' => 3306][$key] ?? null;
    }
}
class QueryRecorder {
    public static function getInstance(): self { return new self(); }
    public function pushQuery(string $sql, array $params): void {}
}
class User {}
class Pages { public function getActivePage(): array { return ['widgets' => true]; } }
class Language {}
class TemplateEngine {}
class TemplateBase { public function getEngine(): TemplateEngine { return new TemplateEngine(); } }
require_once $root . '/core/classes/Database/DB.php';
require_once $root . '/core/classes/Core/Cache.php';
require_once $root . '/core/classes/Core/Module.php';
require_once $root . '/core/classes/Widgets/WidgetData.php';
require_once $root . '/core/classes/Widgets/AbstractWidget.php';
require_once $root . '/core/classes/Widgets/WidgetBase.php';
require_once $root . '/core/classes/Widgets/ProfileWidgetBase.php';
require_once $root . '/core/classes/Widgets/Widgets.php';
require_once __DIR__ . '/../modules/ChrdkReleases/init.php';
$db = DB::getInstance();
$db->query("CREATE TABLE nl2_widgets (id INT AUTO_INCREMENT PRIMARY KEY, name VARCHAR(20) NOT NULL, enabled BOOLEAN NOT NULL DEFAULT 0, pages TEXT, `order` INT NOT NULL DEFAULT 10, location VARCHAR(20) NOT NULL DEFAULT 'right')");
$db->query("SET SESSION sql_mode = 'STRICT_ALL_TABLES'");
try {
    $db->insert('widgets', ['name' => 'CHRDK GitHub Releases', 'pages' => '[]']);
    throw new RuntimeException('Long widget name unexpectedly accepted in strict MySQL');
} catch (PDOException $expected) {
    if ($expected->getCode() !== '22001') throw $expected;
}
$cache = new Cache(['name' => 'core-widgets', 'path' => ROOT_PATH . '/cache/', 'extension' => '.cache']);
$template = new TemplateBase();
$manager = new Widgets($cache, new Language(), $template);
$module->onPageLoad(new User(), new Pages(), $cache, null, [], $manager, $template);
$widget = $manager->getWidget('CHRDK Releases');
if (!$widget) throw new RuntimeException('Widget not registered');
$row = $db->get('widgets', ['name', $widget->getName()])->first();
if (!$row || (int) $row->id < 1) throw new RuntimeException('Panel cannot construct widget enable URL');
$manager->enable($widget);
if (!$manager->isEnabled($widget)) throw new RuntimeException('Widget not enabled');
$row = $db->get('widgets', ['name', $widget->getName()])->first();
if ((int) $row->enabled !== 1) throw new RuntimeException('Database enable was not persisted');
$manager2 = new Widgets($cache, new Language(), $template);
$module->onPageLoad(new User(), new Pages(), $cache, null, [], $manager2, $template);
if (!$manager2->isEnabled($manager2->getWidget('CHRDK Releases'))) throw new RuntimeException('Enable cache not persisted');
echo "Real NamelessMC classes + disposable MySQL widget registration and enable passed\n";
