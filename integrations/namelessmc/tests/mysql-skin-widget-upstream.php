<?php
// Real Nameless module/widget classes, real Smarty and disposable MySQL;
// runtime services, login state and HTTP are fixtures, not a deployed site.
declare(strict_types=1);
if (getenv('GITHUB_ACTIONS') !== 'true' || getenv('CHRDK_DISPOSABLE_MYSQL') !== 'true') throw new RuntimeException('Disposable CI only');
$root=$argv[1] ?? ''; $smartyRoot=$argv[2] ?? '';
require_once $smartyRoot . '/libs/Smarty.class.php';
class DB {
    private static ?self $db=null; private PDO $pdo;
    private function __construct() { $this->pdo=new PDO('mysql:host=127.0.0.1;dbname=chrdk_ci;charset=utf8mb4','root','ci-only-password',[PDO::ATTR_ERRMODE=>PDO::ERRMODE_EXCEPTION]); }
    public static function getInstance(): self { return self::$db ??= new self(); }
    public function getPDO(): PDO { return $this->pdo; }
}
class URL { public static function getSelfURL(): string { return 'https://site.example/'; } public static function build(string $path, string $params=''): string { return $path.'/?'.$params; } public static function buildAssetPath(string $path): string { return $path; } }
class ProfileUtils { public static function formatUUID($value): string { return $value; } }
class Cache { public function setCache(string $name): void {} public function isCached(string $key): bool { return false; } }
class Language { public function get(string $group, string $key): string { return $key; } }
class Account { public function __construct(private string $uuid, private bool $verified) {} public function exists(): bool { return true; } public function isVerified(): bool { return $this->verified; } public function data(): object { return (object)['identifier'=>$this->uuid, 'username'=>'Player']; } }
class User { public function __construct(private ?Account $account=null) {} public function getIntegration(string $name): ?Account { return $name === 'Minecraft' ? $this->account : null; } }
class Pages { public array $routes=[]; public function add(...$args): void { $this->routes[]=$args; } }
class Widgets {}
class TemplateEngine {
    private Smarty $smarty;
    public function __construct() {
        $this->smarty=new Smarty(); $this->smarty->setTemplateDir(__DIR__ . '/../theme');
        $this->smarty->setCompileDir(sys_get_temp_dir() . '/chrdk-skin-widget-smarty');
        if (!is_dir($this->smarty->getCompileDir())) mkdir($this->smarty->getCompileDir(),0700,true);
    }
    public function addVariables(array $vars): void { foreach ($vars as $k=>$v) $this->smarty->assign($k,$v); }
    public function addVariable(string $k, $v): void { $this->smarty->assign($k,$v); }
    public function fetch(string $path): string { return $this->smarty->fetch($path . '.tpl'); }
}
class TemplateBase { public static array $scripts=[]; public function __construct(private TemplateEngine $engine) {} public function getEngine(): TemplateEngine { return $this->engine; } public function addJSFiles(array $files): void { self::$scripts += $files; } }
define('PAGE', 'profile');
require_once $root.'/core/classes/Core/Module.php';
require_once $root.'/core/classes/Widgets/AbstractWidget.php';
require_once $root.'/core/classes/Widgets/ProfileWidgetBase.php';
require_once $root.'/modules/Core/widgets/MinecraftAccountProfileWidget.php';
require_once __DIR__.'/../modules/ChrdkSkins/SkinSnapshot.php';
require_once __DIR__.'/../modules/ChrdkSkins/SkinUrls.php';
require_once __DIR__.'/../modules/ChrdkSkins/module.php';
function widgetCheck(bool $ok,string $message): void { if (!$ok) throw new RuntimeException($message); }
$db=DB::getInstance()->getPDO();
$db->exec('CREATE TEMPORARY TABLE nl2_users_placeholders (server_id INT, uuid VARBINARY(16), name VARCHAR(186), value TEXT, last_updated INT, PRIMARY KEY(server_id,uuid,name))');
$db->exec('CREATE TEMPORARY TABLE nl2_integrations (id INT PRIMARY KEY, name VARCHAR(32), enabled BOOLEAN)');
$db->exec('CREATE TEMPORARY TABLE nl2_users_integrations (user_id INT, integration_id INT, identifier VARCHAR(64), verified BOOLEAN)');
$db->exec("INSERT INTO nl2_integrations VALUES (1,'Minecraft',1)");
$uuid='00112233445566778899aabbccddeeff'; $hash=str_repeat('a',64);
$db->prepare('INSERT INTO nl2_users_integrations VALUES (1,1,?,1)')->execute([$uuid]);
$db->prepare('INSERT INTO nl2_users_placeholders VALUES (1,?,?,?,?)')->execute([hex2bin($uuid),'chrdkprofile_snapshot',json_encode(['v'=>1,'skin'=>['texture'=>$hash,'model'=>'slim']],JSON_THROW_ON_ERROR),time()]);
$pages=new Pages(); $module=new ChrdkSkins_Module($pages);
widgetCheck(count($pages->routes)===1 && $pages->routes[0][1]==='/chrdk-skin', 'route registered');
$run=static function(?Account $account) use ($module,$pages): string {
    global $profile_user;
    $profile_user=new User($account); $engine=new TemplateEngine(); $template=new TemplateBase($engine); $cache=new Cache();
    $module->onPageLoad(new User(),$pages,$cache,null,[],new Widgets(),$template);
    $widget=new MinecraftAccountProfileWidget($engine,$cache,new Language());
    $widget->initialise($profile_user); return $widget->display();
};
$html=$run(new Account($uuid,true));
widgetCheck(isset(TemplateBase::$scripts['/modules/ChrdkSkins/assets/avatar-retry.js']), 'progressive avatar script registered');
widgetCheck(str_contains($html, 'https://site.example/chrdk-skin/') && str_contains($html,$hash) && str_contains($html,'model: "slim"'), 'module hook must assign texture before core widget renders');
widgetCheck($run(new Account($uuid,false)) === '' && $run(null) === '', 'unverified/unlinked core widget invisible');
$db->exec("UPDATE nl2_users_placeholders SET value = '{\"v\":1}'");
$html=$run(new Account($uuid,true));
widgetCheck(!str_contains($html,'/chrdk-skin/') && str_contains($html,'https://crafthead.net/skin/'), 'missing snapshot uses old 3D source');
echo "Nameless module hook -> real core profile widget -> Smarty -> MySQL passed (fixtures)\n";
