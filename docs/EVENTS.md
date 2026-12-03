# События подсистемы донатов и алертов CHRDK_F_REGISTER

> **DonationAlerts (donationalerts.com) в этом репозитории не подключён.**
> Донаты приходят от **DonatePay**, **EasyDonate** и **Boosty**; **TradeMC** — это
> магазин, а не поллер донатов. Ниже описаны все сигналы, которые возникают при
> донате, и единственное Bukkit-событие, которое подсистема вызывает.

Документ отвечает на вопрос «что может поймать аддон/алерт при донате»:

* Bukkit-событие — только `PassGrantedEvent` (после успешной выдачи проходки);
* внутренние статусы платежа — журнал `/pass donations`;
* алерты — Discord-вебхук, чат админов, консоль, сообщения игроку;
* `donation-actions` — консольные команды (broadcast/title и т.п.);
* здоровье провайдеров — `donatepay.down` / `donatepay.up`.

## Сводная таблица

| Сигнал | Тип | Когда возникает | Как поймать |
|---|---|---|---|
| `PassGrantedEvent` | Bukkit API | проходка выдана/продлена (в т.ч. после `/pass approve`) | `@EventHandler` |
| `pass.granted` | Discord-уведомление | автоматическая выдача или approve | вебхук `notifications` |
| `donate.pending` | Discord-уведомление | платёж ушёл в `PENDING_*` | вебхук `notifications` |
| `donatepay.down` | Discord + чат админов | серия отказов провайдера | вебхук / `donatepay.alert-admins` |
| `donatepay.up` | Discord + чат админов | первый успех после сбоя | вебхук / `donatepay.alert-admins` |
| `donatepay.error` | Discord | ошибка опроса/диагностики | вебхук `notifications` |
| `donation-actions` | консольные команды | новый успешный платёж ≥ `sum` | `donation-actions` в `config.yml` |
| `donation.pending-notice` | сообщение игроку | сумма ниже минимума | чат донатера, если он онлайн |
| `pass.activated` | сообщение игроку | выдача/продление проходки | чат/экран получателя |
| запись журнала | данные | любой обработанный платёж | `/pass donations`, `/pass pending` |

---

## 1. Провайдеры и источники

| Провайдер | Секция конфига | Как приходит платёж | Метка источника в журнале |
|---|---|---|---|
| DonatePay | `donatepay` | API-опрос `/transactions` раз в `poll-seconds` | `donatepay` |
| EasyDonate | `easydonate` | API-опрос магазина; при первом включении backfill за 24 ч | `easydonate` |
| Boosty | `boosty` | привязка подписки + периодическая перепроверка | не журналируется как донат |
| TradeMC | `trademc` | покупка в магазине → RCON-команда `pass shoppay` | `trademc` |

`trademc.enabled: true` выключает опросы DonatePay/EasyDonate и Boosty-подписки
единым переключателем.

---

## 2. Конвейер платежа (`DonationService.process`)

Каждая транзакция проходит один и тот же путь (метод `synchronized`):

1. **Дубликат** — если `source:id` уже обработан, ранний выход `REJECTED`
   («Already processed»), без новой записи в журнале.
2. **Тестовая транзакция** — `REJECTED`, в журнал пишется пометка
   `donation.note.test-payment`.
3. **Не успешный донат** (`isSuccessfulDonation() == false`) — `REJECTED`.
4. **Сумма ниже `donatepay.minimum-rubles`** — `PENDING_AMOUNT`.
5. **Выбор получателя** (см. ниже).
6. **Резерв платежа + выдача** (`reservePayment` → `grantPassFromDonation`).
   Если не удалось (например, `strict-case-match`), — `PENDING_REVIEW`.
7. **Журнал, аудит, уведомления**, затем вызывающий код запускает
   `donation-actions`.

### Приоритет получателя

1. Ник из комментария:
   * явный (`ник:`, `никнейм`, `nick`, `nickname`, `для`, `на`, `игроку`,
     `получатель`, `кому`, `@Nick`, либо весь комментарий = ник) —
     если аккаунт существует, дни получает он;
   * если явного ника нет, но в комментарии упомянут существующий игрок —
     дни получает он;
   * если явный ник не найден — дни получает стример из
     `donatepay.streamer-nickname` (по умолчанию `kalinin_play`);
     пустое значение → `PENDING_NAME`.
2. Имя плательщика (`vars.name`), если это валидный Minecraft-ник.
3. Платёжный код в имени (`payment-code`).
4. Иначе — `PENDING_NAME`.

### Статусы журнала

| Статус | Значение |
|---|---|
| `GRANTED` | проходка выдана автоматически или после `/pass approve` |
| `PENDING_NAME` | не удалось определить ник |
| `PENDING_AMOUNT` | сумма ниже минимума |
| `PENDING_REVIEW` | регистр ника/резерв/прочая ручная сверка |
| `REJECTED` | тест, не успешный платёж, дубликат или решение админа |

`DonationService.Outcome` возвращает: `status`, `playerName`, `passUntil`,
`days`, `note`, `suggestion`. `granted()` истинно только для `GRANTED`.

---

## 3. `PassGrantedEvent` — единственное Bukkit-событие

`ru.cherdakmd.chrdkregister.api.events.PassGrantedEvent` (`Event`, не отменяемое).

Вызывается из `AccessManager.onPassGranted(...)` после того, как проходка уже
записана в хранилище:

* автоматическая выдача по донату (`DonationService.process` → `GRANTED`);
* ручное подтверждение (`/pass approve` → `DonationService.approve`);
* привязка/перепроверка подписки Boosty;
* ручная выдача/подарок/покупка проходки (не только донаты).

| Метод | Что возвращает |
|---|---|
| `getPlayerName()` | ник получателя (может быть оффлайн) |
| `getPassUntil()` | Unix-время окончания проходки, мс |
| `getDays()` | длительность, вычисленная из `passUntil` |
| `getSource()` | человекочитаемый источник |

Примеры `getSource()`:

* `DonatePay 500₽`
* `EasyDonate 300₽`
* `DonatePay #42 (подтверждено админом)`
* `boosty (имя подписчика)`
* `manual`, `gift:Nick`, `shop:<id>`

Событие приходит **после** записи в журнал/хранилище и синхронно на главном
потоке: если платёж обрабатывался в async-потоке, `fireEventSync(...)` переносит
вызов в следующий tick.

> `getSource()` — человекочитаемая строка, а не стабильный код. Для надёжной
> интеграции используйте `donation-actions` или добавьте отдельное событие
> (см. раздел 8).

**Не вызывается** для `PENDING_*` и `REJECTED`: «сырое» получение платежа
аддонам не видно, видна только успешная выдача.

---

## 4. Алерты и уведомления

### Discord-вебхук

`notifications.discord-webhook-url` + список `notifications.events`.

| Ключ | Когда | Текст (messages.yml) |
|---|---|---|
| `pass.granted` | автовыдача или approve | `donation.notify.granted-*`, `donation.notify.approved-*` |
| `donate.pending` | платёж в `PENDING_*` | `donation.notify.pending-*` |
| `donatepay.down` | серия отказов провайдера | `donation.notify.down-*` |
| `donatepay.up` | восстановление связи | `donation.notify.up-*` |
| `donatepay.error` | ошибка опроса/диагностики | заголовок «Ошибка DonatePay» |

### Чат админов и консоль

* `donatepay.alert-admins: true` — дублировать тревоги о падении/восстановлении
  онлайн-админам (`donation.alert-offline`, `donation.alert-online`).
* `donatepay.alert-fail-streak` — сколько отказов подряд считать падением.
* `donatepay.alert-repeat-minutes` — повтор тревоги, пока провайдер недоступен
  (`0` — один раз на эпизод).
* `donatepay.pending-notify-hours` — напоминание о «залежавшихся» платежах
  (`donation.alert-pending-stale`).
* `donatepay.health-seconds` — heartbeat-строка в консоли.
* `/pass health` — состояние `OK` / `FLAKY` / `NO_CONTACT`, uptime, латентность,
  курсор, число обработанных транзакций.

### Сообщения игроку

* `donation.pending-notice` — донатеру в чат, если сумма ниже минимума
  (онлайн).
* `pass.activated` — получателю после выдачи/продления (источник и срок).
* `donation.testpay-*`, `donation.shoppay-*` — ответы на тестовые/магазинные
  сценарии.

### Встроенного «алерта на экране» нет

Плагин не показывает оверлей/титры на весь сервер сам по себе. Для этого
используется `donation-actions` (ниже) — например, `broadcast` или `title @a`.

---

## 5. `donation-actions` — консольные команды по донату

Секция `donation-actions` в `config.yml`:

```yaml
donation-actions:
  - sum: 50
    command: "broadcast <gold>{username}</gold> поддержал сервер на <yellow>{sum} ₽</yellow>!"
  - sum: 500
    command: 'title @a title {"text":"{username} — ЛЕГЕНДА!","color":"gold"}'
```

Плейсхолдеры:

| Плейсхолдер | Значение |
|---|---|
| `{username}` | имя из формы оплаты |
| `{player}` | ник получателя проходки (или `username`, если не сматчился) |
| `{sum}` | сумма в рублях |
| `{message}` | комментарий донатера |

Правила:

* выполняются от имени консоли с паузой 2 секунды между командами;
* донорский ввод очищается от кавычек, слэшей и управляющих символов;
* только **новые успешные реальные платежи** с `GRANTED` и суммой ≥ `sum`;
* **не** выполняются для backfill, retry старых pending и тестовых платежей.

---

## 6. Очередь ручного разбора

| Команда | Что делает |
|---|---|
| `/pass pending` | показать платежи, ждущие решения |
| `/pass pending retry` | переобработать ожидающие платежи |
| `/pass approve <id> [ник] [дней]` | подтвердить и выдать (вызывает `PassGrantedEvent`) |
| `/pass reject <id> [причина]` | отклонить (событие не вызывается) |
| `/pass claim <id>` | игрок подтверждает свой платёж |
| `/pass donations [фильтр]` | журнал: `all`, `granted`, `pending`, `rejected`, `name`, `amount`, `review` |
| `/pass recheck` | внеочередной опрос провайдеров |
| `/pass health` | здоровье опросов |
| `/pass testpay <ник> <сумма>` | синтетический прогон движка (без реальной оплаты) |

`approve` дополнительно: резервирует платёж, пишет `GRANTED`, аудит,
Discord-уведомление `pass.granted` и вызывает `PassGrantedEvent`.
`reject` пишет `REJECTED` и аудит, Bukkit-событие не вызывает.

---

## 7. Здоровье провайдеров (`DonatePulse`)

Состояния: `OK`, `FLAKY` (были сбои, но связь есть), `NO_CONTACT`
(ни одного успеха с запуска).

События-алерты:

* `donatepay.down` — при переходе серии отказов через
  `donatepay.alert-fail-streak` (один раз на эпизод + повтор раз в
  `alert-repeat-minutes`);
* `donatepay.up` — первый успешный опрос после эпизода;
* `donatepay.error` — ошибка опроса/диагностики (не чаще раза в 5 минут).

Bukkit-событий здесь нет: это Discord + чат админов + консоль + `/pass health`.

---

## 8. Чего в репозитории нет

* Провайдера/интеграции **DonationAlerts** (donationalerts.com) — нет.
* Отдельного Bukkit-события «донат получен» (`DonationReceivedEvent`,
  `DonationAlertEvent` и т.п.) — нет.
* Bukkit-событий для `PENDING_*`, `REJECTED`, падения/восстановления провайдера —
  нет.

Если аддону нужна реакция на **факт платежа**, а не только на выдачу проходки,
варианты такие:

1. слушать `PassGrantedEvent` и фильтровать `getSource()` (работает только для
   успешных выдач);
2. использовать `donation-actions` (консольные команды — самый стабильный
   контракт);
3. добавить отдельное событие в `DonationService.process` (это изменение кода,
   а не конфигурации).

---

## 9. Пример подписки

```java
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import ru.cherdakmd.chrdkregister.api.events.PassGrantedEvent;

public final class DonationAlertListener implements Listener {

    @EventHandler
    public void onPassGranted(PassGrantedEvent event) {
        String source = event.getSource();
        // source — человекочитаемый: "DonatePay 500₽", "EasyDonate 300₽", ...
        if (!source.startsWith("DonatePay") && !source.startsWith("EasyDonate")) {
            return;
        }
        // event.getPlayerName(), event.getPassUntil(), event.getDays()
    }
}
```

Регистрация: `Bukkit.getPluginManager().registerEvents(new DonationAlertListener(), plugin)`
в `onEnable()`. Событие не отменяемое; обработчик должен быть идемпотентным.
