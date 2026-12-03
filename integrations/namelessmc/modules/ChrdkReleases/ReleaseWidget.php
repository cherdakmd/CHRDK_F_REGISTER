<?php
class ChrdkReleaseWidget extends WidgetBase {
    public function __construct(TemplateEngine $engine) {
        $this->_module = 'ChrdkReleases';
        // NamelessMC 2.2.5 stores widget names in VARCHAR(20).
        $this->_name = 'CHRDK Releases';
        $this->_description = 'Публичные релизы CHRDK, включая предварительные версии.';
        $this->_engine = $engine;
        $this->_settings = ROOT_PATH . '/modules/ChrdkReleases/forum-news-settings.php';
    }
    private static function escape(string $value): string {
        return htmlspecialchars($value, ENT_QUOTES | ENT_SUBSTITUTE, 'UTF-8');
    }
    public function initialise(): void {
        $cache = new Cache(['name' => 'chrdk_github_releases', 'extension' => '.cache', 'path' => ROOT_PATH . '/cache/']);
        $data = ChrdkReleaseFeed::load($cache, ROOT_PATH . '/cache/chrdk_github_releases.lock');
        $this->_content = self::render($data);
    }
    public static function render(array $data): string {
        $html = '<section class="ui fluid card chrdk-releases"><div class="content"><h4 class="ui header">Новости CHRDK</h4>';
        if ($data['status'] === 'stale') $html .= '<p>GitHub временно недоступен. Показаны сохранённые новости, они могут устареть.</p>';
        if ($data['status'] === 'unavailable') $html .= '<p>Новости временно недоступны.</p>';
        if ($data['status'] === 'ready' && !$data['releases']) $html .= '<p>Пока нет опубликованных релизов.</p>';
        if ($data['releases']) {
            $html .= '<div class="ui relaxed divided list">';
            foreach ($data['releases'] as $item) {
                $html .= '<article class="item"><div class="content"><a class="header" target="_blank" rel="noopener noreferrer" href="'
                    . self::escape($item['url']) . '">' . self::escape($item['title']) . '</a><div class="description">'
                    . ($item['prerelease'] ? 'Предварительная версия' : 'Релиз')
                    . ($item['date'] !== '' ? ' · ' . self::escape($item['date']) : '') . '</div></div></article>';
            }
            $html .= '</div>';
        }
        $html .= '<p>Публикация на GitHub не означает, что обновление установлено на сервере.</p></div></section>';
        return $html;
    }
}
