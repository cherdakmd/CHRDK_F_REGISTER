<?php
declare(strict_types=1);
class ChrdkSkins_Module extends Module {
    public function __construct() { parent::__construct($this, 'ChrdkSkins', 'CHRDK', '0.1.0-dev', '2.2.5'); }
    public function onInstall() {}
    public function onUninstall() {}
    public function onEnable() {}
    public function onDisable() {}
    public function getDebugInfo(): array { return []; }
    public function onPageLoad(User $user, Pages $pages, Cache $cache, $smarty, iterable $navs, Widgets $widgets, TemplateBase $template) {
        // Profile's core widget already validates the account; do it again here.
        global $profile_user;
        if (!defined('PAGE') || PAGE !== 'profile' || !isset($profile_user) || !($profile_user instanceof User)) return;
        $account = $profile_user->getIntegration('Minecraft');
        if ($account === null || !$account->exists() || !$account->isVerified()) return;
        $id = $account->data()->identifier ?? null;
        if (!is_string($id)) return;
        $skin = ChrdkSkinSnapshot::read($id);
        if ($skin !== null) $template->getEngine()->addVariables(['CHRDK_SKIN_TEXTURE' => $skin['texture'], 'CHRDK_SKIN_MODEL' => $skin['model']]);
    }
}
