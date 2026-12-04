<?php
declare(strict_types=1);
class ChrdkSkins_Module extends Module {
    public function __construct(Pages $pages) {
        parent::__construct($this, 'ChrdkSkins', 'CHRDK', '0.1.0-dev', '2.2.5');
        $pages->add('ChrdkSkins', '/chrdk-skin', 'pages/image.php');
    }
    public function onInstall() {}
    public function onUninstall() {}
    public function onEnable() {}
    public function onDisable() {}
    public function getDebugInfo(): array { return []; }
    public function onPageLoad(User $user, Pages $pages, Cache $cache, $smarty, iterable $navs, Widgets $widgets, TemplateBase $template) {
        // Harmless progressive enhancement: existing fallback stays visible until a retry succeeds.
        $template->addJSFiles([URL::buildAssetPath('/modules/ChrdkSkins/assets/avatar-retry.js') => ['defer' => true]]);
        // Profile's core widget already validates the account; do it again here.
        global $profile_user;
        if (!defined('PAGE') || PAGE !== 'profile' || !isset($profile_user) || !($profile_user instanceof User)) return;
        $account = $profile_user->getIntegration('Minecraft');
        if ($account === null || !$account->exists() || !$account->isVerified()) return;
        $id = $account->data()->identifier ?? null;
        if (!is_string($id)) return;
        $skin = ChrdkSkinSnapshot::read($id);
        if ($skin !== null) $template->getEngine()->addVariables(['CHRDK_SKIN_URL' => ChrdkSkinUrls::image($id, $skin['texture'], 'skin'), 'CHRDK_SKIN_MODEL' => $skin['model']]);
    }
}
