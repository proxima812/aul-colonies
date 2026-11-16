<img src="assets/icon.svg" width="64" height="64" alt="">

# AUL Colonies

Мод для Minecraft Java Edition: автономные поселения, жители, реальные ресурсы и постепенное развитие деревень.

**Авторы:** proxima812 и const_proxima. **Начальная версия:** 1.0. **Лицензия:** [MIT](LICENSE).

Целевая платформа: **Minecraft 1.21.11 · Fabric · Java 21 · Official Mojang Mappings**.

## Статус

Реализованы Foundation, защищённые сохранения и обнаружение загруженных деревень. Продолжается Village Core: генерация трёх складов подключена за экспериментальным флагом, журнал и миграция данных проверены. Сборка и 50 unit-тестов проходят, игровые проверки описаны в документации. Версия 1.0 — начальная версия проекта, а не заявление о готовности всех механик.

На этом ПК выполняем сборочные и unit-проверки; 2026-11-16 пользователь также разрешил изолированные игровые запуски. Автоматические проверки Foundation на dedicated server и singleplayer пройдены: [результаты и ограничения](docs/FOUNDATION_RUNTIME_REPORT.md). Изменения сохраняем локальными Git-коммитами; push выполняется только по отдельному запросу.

## Документация

- [Архитектура](docs/ARCHITECTURE.md) — подсистемы, жизненные циклы, сохранение и бюджеты.
- [Зависимости](docs/DEPENDENCIES.md) — проверенные публикации и ограничения совместимости.
- [План Foundation](docs/FOUNDATION_PLAN.md) — порядок реализации и критерии приёмки.
- [Долгосрочный план](docs/LONG_TERM_PLAN.md) — путь от Village Core к автономным поселениям и крупному масштабу.
- [Идеи разработки](docs/DEVELOPMENT_IDEAS.md) — backlog с пользой, зависимостями, рисками и проверками.
- [Реализация трёх складов](docs/WAREHOUSE_IMPLEMENTATION_PLAN.md) — следующий шаг, исследование и порядок проверок.
- [Журнал складов](docs/WAREHOUSE_JOURNAL.md) — фактическая проверка построек, команды и миграция данных 1→2.
- [Отчёт Foundation](docs/FOUNDATION_REPORT.md) — результат, структура проекта и оставшиеся проверки.
- [Разработка](docs/DEVELOPMENT.md) — окружение и будущая сборка.
- [Тестирование](docs/TESTING.md) — автоматические проверки и сценарии для другого ПК.
- [Дорожная карта](docs/ROADMAP.md) и [решения](docs/DECISIONS.md).
- [Участие в проекте](CONTRIBUTING.md).

## Сборка

Нужны JDK 25+ для Gradle и установленный JDK 21 для toolchain. Используйте Wrapper:

```sh
./gradlew clean build
```

Windows PowerShell: `.\gradlew.bat clean build`.

Игровой артефакт: `build/libs/aul_colonies-1.0.jar` (remapped JAR). Сборка запускает unit-тесты и компилирует Game Test, но не запускает Minecraft. Если Gradle не видит JDK 21, укажите путь по [инструкции](docs/DEVELOPMENT.md).

Команды: `/aul help`, `/aul version`, `/aul status`, `/aul villages [страница]`, `/aul villages here`, `/aul warehouses [страница]`, `/aul warehouses detail <UUID>` (status/villages/warehouses требуют прав модератора, уровень 1+). Реестры выводят до 10 записей на страницу; `here` ищет поселение в текущем измерении и точке источника команды. Конфигурация: `config/aul_colonies.json`. Реализованы [защищённые сохранения](docs/PERSISTENCE.md) и [обнаружение загруженных деревень](docs/DISCOVERY.md) по колоколу, жителям и кроватям-POI. [Склады](docs/WAREHOUSE_IMPLEMENTATION_PLAN.md) включаются только через `worldGeneration.glassWarehouses=true` при `general.enabled=true`, до полной приёмки выключены по умолчанию. Профессии/AI, экономика и строительство пока не реализованы.

Проект имеет независимую кодовую базу. Исходники и ресурсы сторонних модов не используются. Неофициальный мод; не связан с Mojang или Microsoft.
