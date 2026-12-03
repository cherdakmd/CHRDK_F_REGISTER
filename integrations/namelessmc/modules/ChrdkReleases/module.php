<?php
class ChrdkReleases_Module extends Module {
    public function __construct() {
        parent::__construct($this, 'ChrdkReleases', 'CHRDK', '0.1.1', '2.2.5');
    }
    public function onInstall() {}
    public function onUninstall() {}
    public function onEnable() {}
    public function onDisable() {}
    public function getDebugInfo(): array { return []; }
    public function onPageLoad(User $user, Pages $pages, Cache $cache, $smarty, iterable $navs, Widgets $widgets, TemplateBase $template) {
        if ($pages->getActivePage()['widgets'] || (defined('PANEL_PAGE') && str_contains(PANEL_PAGE, 'widget'))) {
            $widget = new ChrdkReleaseWidget($template->getEngine());
            // Ensure NamelessMC has created the widget row before its panel queries the ID.
            $widget->getOrder();
            $widgets->add($widget);
        }
    }
}
