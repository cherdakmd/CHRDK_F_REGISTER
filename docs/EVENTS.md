# Игровые события, которые вызывает CHRDK_F_REGISTER

Документ перечисляет **все события, которые плагин и его модули вызывают сами**
(`Bukkit.getPluginManager().callEvent(...)`). Это точка интеграции для аддонов:
подписка через обычный `@EventHandler`.

События, которые плагин только *слушает* (вход, чат, урон, GUI и т.п.), здесь
намеренно не перечислены — их сотни, и они не являются контрактом API.

> Все перечисленные ниже события вызываются **синхронно на главном потоке**.
> Если выдача проходки произошла в асинхронном потоке (например, опрос DonatePay),
> `AccessManager.fireEventSync(...)` переносит вызов в следующий tick. Асинхронных
> событий (`AsyncEvent`) плагин не вызывает.

## Сводная таблица

| Событие | Тип | Кто вызывает | Когда | Отменяемое |
|---|---|---|---|---|
| `PassGrantedEvent` | API, `Event` | ядро | выдача/продление проходки | нет |
| `PassRevokedEvent` | API, `Event` | ядро | отзыв проходки админом | нет |
| `PassExpiredEvent` | API, `Event` | ядро | истечение срока проходки | нет |
| `PlayerAuthCompletedEvent` | API, `PlayerEvent` | ядро | игрок полностью авторизован | нет |
| `AnvilPaidResultEvent` | API, `PlayerEvent` | ядро | ручная полная оплата наковальни | нет (read-only) |
| `RebirthEvent` | API, `Event` | модуль `skills` | завершено перерождение | нет |
| `BlockPlaceEvent` | Bukkit | ядро (`api.CropReplanting`) | авто-пересадка культуры | да |
| `AnvilDamagedEvent` | Paper | ядро (`api.AnvilUse`) | износ наковальни | да |
| `EntityTargetLivingEntityEvent` | Bukkit | модуль `enchants` | провокация моба | да |

---

## API-события ядра

Пакет: `ru.cherdakmd.chrdkregister.api.events`.

### `PassGrantedEvent`

`ru.cherdakmd.chrdkregister.api.events.PassGrantedEvent` — проходка выдана или продлена.

Вызывается в двух местах `AccessManager`:

* `grantPassManually(...)` — ручная выдача (`/pass grant`), покупка проходки в
  магазине (`shop:<id>`), подарок (`gift:Nick`);
* `onPassGranted(...)` — оплата доната (через `DonationService`) и привязка/перепроверка
  подписки Boosty.

Событие приходит **после** записи в хранилище, поэтому `getPassUntil()` — уже итоговый срок.

| Метод | Что возвращает |
|---|---|
| `getPlayerName()` | ник получателя (может быть оффлайн) |
| `getPassUntil()` | Unix-время окончания проходки, мс |
| `getDays()` | длительность выдачи в днях |
| `getSource()` | метка источника: `donatepay:#42`, `manual`, `gift:Nick`, `shop:<id>`, `boosty ...`, метка аддона |

Известные слушатели в репозитории: `vk` (`WallDigestService`).

> Осознанное исключение: `grantPassHours(...)` / `grantRewardBoostHours(...)`
> (часовые игровые награды) **не** вызывают это событие, чтобы награда не запускала
> повторные реакции на покупку/оплату.

### `PassRevokedEvent`

`ru.cherdakmd.chrdkregister.api.events.PassRevokedEvent` — проходка отозвана
администратором (`/pass remove`). Истечение срока — это `PassExpiredEvent`.

| Метод | Что возвращает |
|---|---|
| `getPlayerName()` | ник игрока (может быть оффлайн) |

Вызывается из `AccessManager.revokePass(...)` только при успешном отзыве.
Слушателей в репозитории нет.

### `PassExpiredEvent`

`ru.cherdakmd.chrdkregister.api.events.PassExpiredEvent` — срок проходки истёк.

| Метод | Что возвращает |
|---|---|
| `getPlayerName()` | ник игрока |

Вызывается из `AccessManager.tickOnlinePlayers()` в момент, когда онлайн-игрок
переводится в заблокированный режим. У оффлайн-игрока событие возникает при его
следующем входе (при первом tick с неактивной проходкой).

Известные слушатели: `claims` (`ClaimsPlugin`) — предупреждает, если после
потери ранга лимит чанков стал меньше текущего числа приватов.

### `PlayerAuthCompletedEvent`

`ru.cherdakmd.chrdkregister.api.events.PlayerAuthCompletedEvent` (`PlayerEvent`) —
игрок прошёл пароль и, если включена, 2FA и переведён в режим «играющий».

| Метод | Что возвращает |
|---|---|
| `getPlayer()` | онлайн-игрок |

Вызывается из `AccessManager.finishAuthentication(...)` — и после регистрации,
и после входа.

Известные слушатели: ядро (`BankService`, `BankChargeGuard`, `GuideBookService`,
`RewardBoostService`, `SpawnService`, `StarterKitService`) и модули `claims`,
`common-goals`, `cosmetics`, `diamond-shop`, `enchants`, `guilds`, `skills`,
`teleports`, `vk`.

### `AnvilPaidResultEvent`

`ru.cherdakmd.chrdkregister.api.events.AnvilPaidResultEvent` (`PlayerEvent`) —
синхронное **read-only** уведомление после ручной полной оплаты результата
наковальни. Это не preview и не запрос на выдачу: предмет уже оплачен и выдан,
слушатель не должен повторять оплату или выдачу. Обычный ванильный забор
результата сюда не дублируется.

| Метод | Что возвращает |
|---|---|
| `view()` | открытая `AnvilView` |
| `left()`, `right()`, `result()` | копии предметов |
| `levels()` | цена в уровнях XP; `0` при оплате алмазами |
| `diamonds()` | списано алмазов с `/bal`; `0` при оплате уровнями |

Конструктор требует ровно один способ оплаты: `levels >= 40` **или**
`diamonds > 0`. Вызывается из `AnvilCostListener.take(...)` после успешного
списания и размещения результата на курсоре.

Известные слушатели: `enchants` (`AnvilApplyListener`).

---

## API-событие модуля навыков

### `RebirthEvent`

`ru.cherdakmd.chrdkregister.api.events.RebirthEvent` — перерождение персонажа
завершено (уровни, атрибуты и ветки сброшены, счётчик увеличен).

| Метод | Что возвращает |
|---|---|
| `getPlayer()` | онлайн-игрок, который переродился |
| `getCount()` | номер перерождения (1 — первое) |

Вызывается модулем `skills` в `SkillService.rebirth(...)` в самом конце, когда
награды уже выданы. Если модуль навыков не установлен, событие просто не возникает.

Известные слушатели: `generator` (`GeneratorRebirthListener`) — сбрасывает тиры
и модули генератора ресурсов.

---

## Стандартные Bukkit/Paper-события

Плагин вызывает их сам, чтобы сторонние плагины (защита территорий, регионы,
античит) увидели корректное состояние мира и могли отменить действие.

### `BlockPlaceEvent`

`org.bukkit.event.block.BlockPlaceEvent` — синтетическое событие при
**авто-пересадке культуры** (`api.CropReplanting.plant`).

Блок уже переведён в состояние ростка, затем вызывается событие, чтобы плагины
защиты могли запретить посадку. При `isCancelled()` или `!canBuild()` плагин
откатывает блок и возвращает семя. Событие всегда синхронное.

### `AnvilDamagedEvent`

`com.destroystokyo.paper.event.block.AnvilDamagedEvent` (Paper) — износ
наковальни в `api.AnvilUse.finish(...)`.

При использовании наковальни в выживании/приключении с шансом 12 % плагин
выбирает следующую стадию износа (`ANVIL` → `CHIPPED_ANVIL` → `DAMAGED_ANVIL` → воздух)
и вызывает событие. Слушатель может изменить `getDamageState()`; отмена
(`callEvent() == false`) оставляет наковальню целой.

### `EntityTargetLivingEntityEvent`

`org.bukkit.event.entity.EntityTargetLivingEntityEvent` — «провокация» моба
зачарованием (`enchants`, `PveTaunt.apply`).

Перед сменой цели плагин вызывает событие с причиной
`TargetReason.CUSTOM`. Если событие отменено или цель изменена слушателем,
новая цель не применяется; затем вызывается обычный `mob.setTarget(...)`.

---

## Как подписаться

```java
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import ru.cherdakmd.chrdkregister.api.events.PassGrantedEvent;

public final class MyAddonListener implements Listener {

    @EventHandler
    public void onPassGranted(PassGrantedEvent event) {
        // event.getPlayerName(), event.getPassUntil(), event.getDays(), event.getSource()
    }
}
```

Не забудьте `Bukkit.getPluginManager().registerEvents(new MyAddonListener(), plugin)`
в `onEnable()`. Все API-события не отменяемые: реакция должна быть
идемпотентной (повторный вызов при релоаде/повторе платежа не должен выдавать
награду дважды).
