<?php
class ChrdkReleases_Module extends Module {
    public function __construct() {
        parent::__construct($this, 'ChrdkReleases', 'CHRDK', '0.2.0', '2.2.5');
    }
    public function onInstall() {}
    public function onUninstall() {}
    public function onEnable() {}
    public function onDisable() {}
    public function getDebugInfo(): array { return []; }
    public function onPageLoad(User $user, Pages $pages, Cache $cache, $smarty, iterable $navs, Widgets $widgets, TemplateBase $template) {
        if (defined('FRONT_END') && FRONT_END && Util::isModuleEnabled('Forum')) {
            try {
                $newsCache = new Cache(['name' => 'chrdk_forum_news_runner', 'extension' => '.cache', 'path' => ROOT_PATH . '/cache/']);
                ChrdkForumNewsRunner::tick(
                    ROOT_PATH . '/cache/chrdk_forum_news.lock', $newsCache,
                    static function () {
                        $json = Settings::get('forum_news_config', null, 'ChrdkReleases');
                        return $json === null ? null : json_decode($json, true);
                    },
                    [ChrdkReleaseFeed::class, 'download'],
                    static fn(array $settings, int $start, string $json): array => ChrdkForumNewsPublisher::publish(
                        DB::getInstance()->getPDO(), $settings['forum_id'], $settings['user_id'], $settings['username'], $start, $json
                    )
                );
            } catch (Throwable $e) {
                // A failing optional integration must not take down the website.
                error_log('CHRDK forum news: scheduler unavailable.');
            }
        }
        if ($pages->getActivePage()['widgets'] || (defined('PANEL_PAGE') && str_contains(PANEL_PAGE, 'widget'))) {
            $widget = new ChrdkReleaseWidget($template->getEngine());
            // Ensure NamelessMC has created the widget row before its panel queries the ID.
            $widget->getOrder();
            $widgets->add($widget);
        }
    }
}
