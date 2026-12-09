<img src="assets/icon.svg" width="64" height="64" alt="">

# AUL Colonies

Мод для Minecraft Java Edition: автономные поселения, жители, реальные ресурсы и постепенное развитие деревень.

**Авторы:** proxima812 и const_proxima. **Начальная версия:** 1.0. **Лицензия:** [MIT](LICENSE).

Целевая платформа: **Minecraft 1.21.11 · Fabric · Java 21 · Official Mojang Mappings**.

## Статус

Foundation готов и проверен. Идёт **Village Core**: волны 1–4 закрыты, волна 5 реализована кодом, рост поселения ускоряется по [плану роста](docs/GROWTH_PLAN.md). Сейчас этап кода и архитектуры: новые проверки откладываются в [план проверок](docs/TEST_PLAN.md) и выполняются по запросу. Последний полный прогон: сборка, 251 unit-тест и 111/111 обязательных Game Tests (2026-12-09, до изменений плана роста). Версия 1.0 — начальная версия проекта, а не заявление о готовности всех механик.

Что работает в поселении без игрока:

- **Обнаружение и сохранение.** Загруженные деревни находятся по колоколу, жителям и кроватям; реестр поселений и журналы сохраняются с защитой от повреждённых данных ([сохранения](docs/PERSISTENCE.md), [обнаружение](docs/DISCOVERY.md)).
- **Склады.** В новых деревнях генерируются три стеклянных склада; контейнеры поселения регистрируются, остатки и резервы учитываются ([склады](docs/WAREHOUSE_IMPLEMENTATION_PLAN.md)).
- **Роли по спросу.** Планировщик рабочей силы назначает роли с цветными тегами: строитель, ремесленник, курьер, плавильщик, лесоруб, фермер, каменотёс, пастух; мэр управляет приоритетами ([профессии](docs/PROFESSIONS.md), [управление](docs/GOVERNANCE_PLAN.md)).
- **Экономика.** Потребности → запросы → заказы работ с резервами, старением запросов и дневной статистикой; ремесленник работает по ванильным рецептам, плавильщик — у настоящей печи ([экономика](docs/ECONOMY_PLAN.md), [ремесло](docs/CRAFTING.md)).
- **Игрок.** У каждой деревни есть имя. Shift+ПКМ по колоколу показывает любому игроку сводку: жители и кровати, стройка, мэр и что деревне нужно от игрока ([план роли игрока](docs/PLAYER_PLAN.md)).
- **Рост.** Курьер кормит жителей едой со склада для ванильного размножения; план развития строит дома по чертежам, когда кроватей не хватает (с запасом, растущим вместе с населением); число работников профессии растёт с числом взрослых, и мастерскую с печами, когда нужна плавка ([строительство](docs/CONSTRUCTION.md)).

## Документация

- [Архитектура](docs/ARCHITECTURE.md) — подсистемы, жизненные циклы, сохранение и бюджеты.
- [План Village Core](docs/VILLAGE_CORE_PLAN.md), [экономика и волны работ](docs/ECONOMY_PLAN.md), [план роста поселения](docs/GROWTH_PLAN.md), [план роли игрока](docs/PLAYER_PLAN.md).
- [Профессии](docs/PROFESSIONS.md), [строительство](docs/CONSTRUCTION.md), [ремесло](docs/CRAFTING.md), [управление](docs/GOVERNANCE_PLAN.md).
- [Долгосрочный план](docs/LONG_TERM_PLAN.md), [идеи разработки](docs/DEVELOPMENT_IDEAS.md), [дорожная карта](docs/ROADMAP.md), [решения](docs/DECISIONS.md).
- [План проверок](docs/TEST_PLAN.md), [тестирование](docs/TESTING.md), [отчёт Village Core](docs/VILLAGE_CORE_RUNTIME_REPORT.md), [журнал реализации](docs/IMPLEMENTATION_LOG.md).
- [Разработка](docs/DEVELOPMENT.md) — окружение, сборка и конфигурация; [зависимости](docs/DEPENDENCIES.md); [исследования](docs/RESEARCH_NOTES.md).
- [Участие в проекте](CONTRIBUTING.md), [правила для агентов](AGENTS.md) и [настройка навыков агентов](docs/agents/issue-tracker.md): трекер задач в планах `docs/`, метки триажа, доменные документы; [навыки Minecraft/Fabric](docs/agents/minecraft-skills.md) с поправками под 1.21.11.

## Сборка

Нужны JDK 25+ для Gradle и установленный JDK 21 для toolchain. Используйте Wrapper:

```sh
./gradlew clean build
```

Windows PowerShell: `.\gradlew.bat clean build`.

Игровой артефакт: `build/libs/aul_colonies-1.0.jar` (remapped JAR). Сборка запускает unit-тесты и компилирует Game Test, но не запускает Minecraft. Если Gradle не видит JDK 21, укажите путь по [инструкции](docs/DEVELOPMENT.md). Клиентский таймлапс естественной деревни: `-Ptimelapse=true` (`VillageTimelapseClientGameTest`).

## Команды и настройки

Корневая команда — `/aul`: `help`, `version`, `status`, `villages [страница]`, `villages here`, `warehouses [страница]`, `warehouses detail <UUID>`, `warehouses stock <поселение>`, `warehouses containers add|remove|list`, `citizen role`, `build start|auto|status|cancel` и группа `village`: `needs`, `requests`, `priority [reset]`, `plan`, `plot`, `stats`, `mayor`. Административные команды требуют прав модератора (уровень 1+); подробности — в `/aul help` и [документации](docs/DEVELOPMENT.md).

Конфигурация: `config/aul_colonies.json` — обнаружение деревень, квоты профессий `citizens.*PerVillage` (верх; действующую квоту ограничивает население), генерация складов, удержание симуляции ([описание полей](docs/DEVELOPMENT.md)).

Проект имеет независимую кодовую базу. Исходники и ресурсы сторонних модов не используются. Неофициальный мод; не связан с Mojang или Microsoft.
