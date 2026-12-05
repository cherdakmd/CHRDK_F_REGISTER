# Coin economy — изолированные модели и инструменты

**Не производство.** Здесь находятся только чистые модели и read-only
инструменты для перехода экономики CHRDK на монеты. Ни один из файлов не
читает и не пишет реальные данные игроков, не подключён к банку, магазину,
TradeMC или игровому серверу и не является мигратором.

## Содержимое

- `src/main/java/ru/cherdakmd/coinmigration/BalancePreview.java` — чистая
  read-only модель точного пересчёта старых алмазов в монеты (1 старый алмаз
  `/bal` = 100 монет, сотые без плавающей точки). Не мигратор.
- `src/main/java/ru/cherdakmd/coinmigration/CoinBank.java` — изолированная
  модель банка монет: балансы в целых сотых, депозиты, списания и переводы
  с комиссией, **обязательства** (intent) и **квитанции** (receipt), защита
  от повторов, лимиты без обрезки остатков, эпоха валюты. Не присоединён
  к реальному банку и не пишет файлы.
- `src/test/java/ru/cherdakmd/coinmigration/BalancePreviewTest.java` и
  `CoinBankTest.java` — изолированные тесты моделей.
- `audit_balances.py` — ограниченная read-only сводка балансов из **уже
  имеющегося офлайн-снимка** `bank.json` схем 9/10; не выводит UUID/ники и
  не даёт разрешения на миграцию.
- `audit_daily_receipts.py` — read-only частичная сверка только источника
  `daily-rewards-money` между bank schema 10 и Daily schema 2.

## Проверка

```bash
javac -d /tmp/coin-model src/main/java/ru/cherdakmd/coinmigration/*.java src/test/java/ru/cherdakmd/coinmigration/*.java
java -cp /tmp/coin-model ru.cherdakmd.coinmigration.BalancePreviewTest
java -cp /tmp/coin-model ru.cherdakmd.coinmigration.CoinBankTest
python3 -m unittest discover -s . -p 'test_*.py' -v
```

Точное описание решений владельца и плана — `docs/roadmaps/coin-economy-proposal.md`.
