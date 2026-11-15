# Отчёт Foundation — AUL Colonies 1.0

Дополнение 2026-11-16: автоматические игровые проверки на Windows пройдены — dedicated server,
конфигурационные перезапуски, singleplayer и независимость/освобождение сессий.
Актуальные результаты, локальные артефакты и оставшиеся ограничения: [игровой отчёт](FOUNDATION_RUNTIME_REPORT.md).
Ниже сохранён исторический отчёт сборки 2026-11-15.

Дата: 2026-11-15. Авторы: **proxima812 и const_proxima**. Рабочая ветка: `foundation-1.0`. Push не выполнялся.

## 1. Выполненные работы

Создан реальный Fabric-проект: Wrapper с проверенной SHA-256, фиксированные версии, Mojang Mappings, Java 21 toolchain/release и воспроизводимый порядок файлов JAR. Реализованы entrypoint с логированием, валидируемый JSON-конфиг, серверные сессии, события запуска/остановки и команды `/aul help`, `/aul version`, `/aul status`. Status требует прав модератора и явно сообщает об отсутствии следующих подсистем.

Добавлены VillageId/VillageLocation/Village/VillageState/VillageManager: immutable-снимки, регистрация, защита ID/центра от дублирования и смена состояния. Тестовое поселение создаётся только в unit-тестах. Созданы 18 unit-тестов и отдельный Foundation Game Test. CI настроен для Ubuntu/Windows без запуска Minecraft.

MIT, README, CONTRIBUTING, архитектура, зависимости, roadmap, решения и инструкции обновлены. Все логические изменения сохранены отдельными коммитами. Код написан независимо от сторонних модов.

## 2. Структура проекта

```text
aul-colonies/
├── .github/workflows/build.yml
├── .gitignore
├── AGENTS.md
├── README.md / LICENSE / CONTRIBUTING.md
├── assets/icon.svg                         # исходный ресурс репозитория
├── build.gradle / settings.gradle / gradle.properties
├── gradlew / gradlew.bat
├── gradle/wrapper/
│   ├── gradle-wrapper.jar
│   └── gradle-wrapper.properties
├── src/main/java/net/aulcolonies/
│   ├── AulColoniesMod.java
│   ├── core/{ModConstants,ModBootstrap,ServerSession}.java
│   ├── config/{AulConfig,ConfigLoader}.java
│   ├── village/{VillageId,VillageLocation,Village,VillageState,VillageManager}.java
│   ├── command/AulCommands.java
│   └── integration/fabric/FabricEventHandlers.java
├── src/main/resources/fabric.mod.json
├── src/test/java/net/aulcolonies/
│   ├── config/ConfigLoaderTest.java
│   └── village/VillageManagerTest.java
├── src/gametest/
│   ├── java/net/aulcolonies/FoundationGameTest.java
│   └── resources/fabric.mod.json
└── docs/
    ├── ARCHITECTURE.md
    ├── DEPENDENCIES.md
    ├── DEVELOPMENT.md
    ├── ROADMAP.md
    ├── DECISIONS.md
    ├── TESTING.md
    ├── FOUNDATION_PLAN.md
    ├── IMPLEMENTATION_LOG.md
    └── FOUNDATION_REPORT.md
```

`build/` — генерируемые файлы, исключены из Git. Пустые пакеты будущих AI/economy/construction не создавались. Клиентский entrypoint отсутствует, поскольку клиентских функций пока нет.

## 3. Зависимости

Minecraft **1.21.11**, Java игрового кода/тестов **21** (локально 21.0.12), Fabric Loader **0.20.1**, Fabric API **0.141.6+1.21.11**, remapping Loom **1.19.4**, Gradle Wrapper **9.9.1**, JUnit **6.1.3**. Локальная JVM Gradle — **26.0.1**, минимальное требование Loom — **25**; CI настроен на 25. Gson **2.13.2** предоставляется Minecraft.

Источники, checksums, лицензии и различие JVM сборки/игры — в [DEPENDENCIES.md](DEPENDENCIES.md).

## 4. Проверки

Финальный игровой код: коммит `920e1cc`. На неизменяемом наборе исходников выполнено:

```sh
JAVA_HOME=/opt/homebrew/opt/openjdk/libexec/openjdk.jdk/Contents/Home ./gradlew -Dorg.gradle.java.installations.paths=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home clean build --warning-mode fail
```

Результат: **BUILD SUCCESSFUL**, 11 задач выполнены, 18 unit-тестов без ошибок/пропусков. Game Test успешно скомпилирован, но не выполнен. При обычном build граф задач не содержит игровых запусков. Отдельно `-PgameTests=true runGameTest --dry-run` подтвердил существование явно включаемой задачи, без запуска сервера. dependencyInsight подтвердил Gson 2.13.2.

Проверен `build/libs/aul_colonies-1.0.jar`: 28 091 байт, метаданные 1.0/proxima812/const_proxima/MIT/Minecraft 1.21.11, корректный main entrypoint, 17 классов bytecode major 65 (Java 21). JUnit, GameTest, Minecraft и вложенные зависимости в игровой JAR не включены.

SHA-256 JAR:

```text
f87eb89817dcd52b73ef97af60c5a60059d3bf963cf7e7e477d3d62cfc3ad7fb
```

CI YAML прочитан парсером, actions закреплены проверенными commit SHA. Удалённый CI не запускался. Проверены относительные ссылки документации и git diff --check. Ранние RED-прогоны и устранённые проблемы отражены в [журнале](IMPLEMENTATION_LOG.md), а не скрыты как успешные проверки.

Независимое ревью кода не нашло Critical/Important. Minor с конкурентным созданием конфига воспроизведён тестом и исправлен через CREATE_NEW; полный набор тестов повторно прошёл.

## 5. Технические решения

Один модуль с логическими пакетами. Чистая модель не зависит от Minecraft; адаптеры и команды используют Fabric/Mojang API. Менеджеры принадлежат серверным сессиям и освобождаются при остановке. UUID и центр уникальны внутри соответствующих индексов. Конфиг — неизменяемый снимок на процесс, без hot reload.

Существующий ошибочный конфиг не заменяется defaults. Ошибки I/O/JSON/версии схемы отключают симуляцию с предупреждением. Первоначальная запись использует CREATE_NEW, чтобы не затереть файл другого процесса. Будущая persistence спроектирована на SavedData, но в текущей версии не подключена.

## 6. Ограничения

На дату исходного отчёта 2026-11-15 Minecraft, dedicated server и Game Tests не запускались по указанию пользователя. Этот пробел закрыт автоматическими проверками 2026-11-16; ручная приёмка интерфейса и установка remapped JAR в production-профиль остаются отдельными проверками. Подробности в [дополнении](FOUNDATION_RUNTIME_REPORT.md).

Нет автообнаружения/сохранения поселений, реального AI, профессий, экономики, стройки, GUI, торговли, экспедиций и войн. Нет измерений производительности. Флаги будущих подсистем не означают их готовность. Конфиг меняется только после перезапуска процесса. Нет публикации, GitHub-репозитория или автоматического push.

## 7. Следующий этап — Village Core

1. Подтвердить загрузку/команды по [TESTING.md](TESTING.md) на отдельном singleplayer и dedicated server.
2. Добавить ограниченное обнаружение по загруженным колоколам/жителям/POI и согласовать радиусы/пороги на тестовых мирах.
3. Добавить пространственный индекс, повторное обнаружение без новых UUID и обработку выгрузки чанков без принудительной загрузки.
4. Реализовать SavedData/Codec со schemaVersion, защитным режимом и тестами миграций/повреждений/рестарта.
5. Добавить `/aul villages` и диагностическую команду с правами, выполнить соответствующие Game Tests.

Citizen Core и лесоруб следуют после проверенного Village Core; весь мод сразу не реализуется, как и требует исходный промт.
