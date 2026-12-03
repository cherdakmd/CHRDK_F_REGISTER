<?php
class ChrdkReleases_Module extends Module {
    public function __construct() {
        parent::__construct($this, 'ChrdkReleases', 'CHRDK', '0.1.0', '2.2.5');
    }
    public function onInstall() {}
    public function onUninstall() {}
    public function onEnable() {}
    public function onDisable() {}
    public function getDebugInfo(): array { return []; }
    public function onPageLoad(User $user, Pages $pages, Cache $cache, $smarty, iterable $navs, Widgets $widgets, TemplateBase $template) {
        if ($pages->getActivePage()['widgets'] || (defined('PANEL_PAGE') && str_contains(PANEL_PAGE, 'widget'))) {
            $widgets->add(new ChrdkReleaseWidget($template->getEngine()));
        }
    }
}
