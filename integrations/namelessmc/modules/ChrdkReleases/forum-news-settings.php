<?php
// Included only by the NamelessMC widget settings page (admincp.widgets).
// Creating forum topics as another account additionally requires forum administration.
if (!$user->hasPermission('admincp.forums')) {
    require ROOT_PATH . '/403.php';
    die();
}
$newsConfig = json_decode(Settings::get('forum_news_config', '{}', 'ChrdkReleases'), true);
if (!is_array($newsConfig)) $newsConfig = [];
$newsLockPath = ROOT_PATH . '/cache/chrdk_forum_news.lock';
if (Input::exists()) {
    $errors = [];
    if (!Token::check()) {
        $errors[] = $language->get('general', 'invalid_token');
    } else {
        $lock = @fopen($newsLockPath, 'c');
        if (!$lock || !flock($lock, LOCK_EX)) {
            if ($lock) fclose($lock);
            $errors[] = 'Не удалось заблокировать настройки автоновостей.';
        } else {
            try {
                $enabled = ($_POST['chrdk_enabled'] ?? '') === '1';
                if (!$enabled) {
                    Settings::set('forum_news_config', json_encode(['enabled' => false], JSON_THROW_ON_ERROR), 'ChrdkReleases');
                    $newsConfig = ['enabled' => false];
                    $success = 'Автопубликация выключена; история публикаций сохранена.';
                } else {
                    if (!Util::isModuleEnabled('Forum')) throw new RuntimeException('Модуль форума выключен.');
                    $fid = $_POST['chrdk_forum'] ?? '';
                    if (!is_string($fid) || !preg_match('/\A[1-9][0-9]{0,8}\z/D', $fid)) throw new RuntimeException('Выберите раздел форума.');
                    $pdo = DB::getInstance()->getPDO();
                    $q = $pdo->prepare("SELECT id FROM nl2_forums WHERE id = ? AND forum_type = 'forum' AND redirect_forum = 0");
                    $q->execute([(int) $fid]);
                    if (!$q->fetchColumn()) throw new RuntimeException('Выбранный раздел не существует.');
                    $uid = (int) $user->data()->id;
                    $username = (string) $user->data()->username;
                    if ($uid < 1 || $username === '') throw new RuntimeException('Не удалось определить автора.');
                    // DDL runs only after an authorised, CSRF-checked enabling action.
                    // It deliberately never drops existing state on disable/uninstall.
                    $sql = file_get_contents(__DIR__ . '/forum-news-schema.sql');
                    if ($sql === false) throw new RuntimeException('Файл схемы отсутствует.');
                    foreach (explode(';', $sql) as $statement) if (trim($statement) !== '') $pdo->exec($statement);
                    $state = $pdo->query('SELECT cutoff, forum_id, user_id, username FROM nl2_chrdk_news_state WHERE id = 1')->fetch(PDO::FETCH_ASSOC);
                    if ($state && $state['cutoff'] !== null) {
                        if ((int) $state['forum_id'] !== (int) $fid || (int) $state['user_id'] !== $uid) {
                            throw new RuntimeException('Публикация уже привязана к другому разделу или автору. Изменение требует отдельного переноса.');
                        }
                        // Preserve the original fixed binding token after a rename.
                        // The actual author is still the same Nameless user ID.
                        $username = (string) $state['username'];
                        if ($username === '') throw new RuntimeException('Некорректное состояние автора автоновостей.');
                    }
                    $newsConfig = ['enabled' => true, 'forum_id' => (int) $fid, 'user_id' => $uid, 'username' => $username];
                    Settings::set('forum_news_config', json_encode($newsConfig, JSON_THROW_ON_ERROR), 'ChrdkReleases');
                    $newsCache = new Cache(['name' => 'chrdk_forum_news_runner', 'extension' => '.cache', 'path' => ROOT_PATH . '/cache/']);
                    $newsCache->setCache('chrdk_forum_news_runner')->store('next', 0);
                    $success = 'Автопубликация включена. Первая успешная проверка запомнит существующие релизы без публикации.';
                }
            } catch (Throwable $e) {
                $errors[] = ($e instanceof RuntimeException && !$e instanceof PDOException) ? $e->getMessage() : 'Не удалось сохранить настройки. Проверьте права базы данных и журнал PHP.';
                error_log('CHRDK forum news: settings update failed.');
            } finally { flock($lock, LOCK_UN); fclose($lock); }
        }
    }
}
$forums = [];
if (Util::isModuleEnabled('Forum')) {
    $results = DB::getInstance()->query("SELECT id, forum_title FROM nl2_forums WHERE forum_type = 'forum' AND redirect_forum = 0 ORDER BY forum_order ASC")->results();
    foreach ($results as $forum) $forums[] = ['id' => (int) $forum->id, 'title' => (string) $forum->forum_title];
}
$newsCache = new Cache(['name' => 'chrdk_forum_news_runner', 'extension' => '.cache', 'path' => ROOT_PATH . '/cache/']);
$newsCache->setCache('chrdk_forum_news_runner');
$last = $newsCache->retrieve('last');
$newsAuthor = (string) ($newsConfig['username'] ?? $user->data()->username);
if (isset($newsConfig['user_id']) && is_int($newsConfig['user_id']) && $newsConfig['user_id'] > 0) {
    try {
        $q = DB::getInstance()->getPDO()->prepare('SELECT username FROM nl2_users WHERE id = ?');
        $q->execute([$newsConfig['user_id']]);
        $currentAuthor = $q->fetchColumn();
        if (is_string($currentAuthor) && $currentAuthor !== '') $newsAuthor = $currentAuthor;
    } catch (Throwable $e) {
        // Keep the last configured label when the database is temporarily unavailable.
    }
}
$smarty->assign([
    'CHRDK_NEWS_ENABLED' => ($newsConfig['enabled'] ?? null) === true,
    'CHRDK_NEWS_FORUM' => (int) ($newsConfig['forum_id'] ?? 0),
    'CHRDK_NEWS_AUTHOR' => $newsAuthor,
    'CHRDK_NEWS_FORUMS' => $forums,
    'CHRDK_NEWS_LAST' => is_array($last) ? $last : null,
    'SETTINGS_TEMPLATE' => 'chrdk/forum_news.tpl',
]);
