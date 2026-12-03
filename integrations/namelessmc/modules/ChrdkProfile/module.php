<?php
class ChrdkProfile_Module extends Module {
    public function __construct() { parent::__construct($this, 'ChrdkProfile', 'CHRDK', '0.1.0-dev', '2.2.5'); }
    // Nameless 2.2.5 registers new placeholders with profile/forum visibility ON.
    // Seed this exact internal snapshot BEFORE enabling the server sender, and
    // forcibly keep it out of the generic profile/forum/leaderboard surfaces.
    private function hideInternalPlaceholder(): void {
        $pdo = DB::getInstance()->getPDO();
        $q = $pdo->prepare('INSERT INTO nl2_placeholders_settings (server_id, name, show_on_profile, show_on_forum, leaderboard) VALUES (?, ?, 0, 0, 0) ON DUPLICATE KEY UPDATE show_on_profile = 0, show_on_forum = 0, leaderboard = 0');
        $q->execute([1, 'chrdkprofile_snapshot']);
    }
    public function onInstall() { $this->hideInternalPlaceholder(); }
    public function onUninstall() {}
    public function onEnable() { $this->hideInternalPlaceholder(); }
    public function onDisable() {}
    public function getDebugInfo(): array { return []; }
    public function onPageLoad(User $user, Pages $pages, Cache $cache, $smarty, iterable $navs, Widgets $widgets, TemplateBase $template) {
        if ($pages->getActivePage()['widgets'] || (defined('PANEL_PAGE') && str_contains(PANEL_PAGE, 'widget'))) {
            $widget = new ChrdkProfileWidget($template->getEngine());
            $widget->getOrder();
            $widgets->add($widget);
        }
    }
}
