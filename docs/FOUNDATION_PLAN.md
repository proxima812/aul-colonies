# План реализации Foundation 1.0

Статус: шаги 1–6 реализованы по запросу пользователя. Сборка, 18 unit-тестов и автоматические игровые проверки на Windows успешны: [отчёт](FOUNDATION_RUNTIME_REPORT.md). Ручной интерфейс и отдельный production-профиль остаются вне выполненных проверок. Результаты и отклонения фиксируются в IMPLEMENTATION_LOG.md. Последующие этапы не реализованы.

## 1. Воспроизводимая сборка

Файлы: `settings.gradle`, `build.gradle`, `gradle.properties`, `gradlew`, `gradlew.bat`, `gradle/wrapper/*`, `.gitignore`.

Зафиксировать версии из DEPENDENCIES.md, remap plugin и Official Mojang Mappings. JVM Gradle 25, toolchain/release/test launcher 21. Указать Fabric Maven и необходимые официальные репозитории. Wrapper с checksum; без динамических селекторов (`1.+`, `latest.*`) и SNAPSHOT. Суффикс `+1.21.11` — часть фиксированной версии Fabric API. Исключить build, .gradle, run, логи, миры, IDE и локальные секреты. Не затирать исходные assets.

Проверить wrapper, разрешение Loom и зависимостей. Не считать опубликованные версии доказательством успешной сборки. Проверка → немедленный коммит сборочного фундамента.

## 2. Метаданные и минимальный entrypoint

Файлы: `src/main/resources/fabric.mod.json`, `src/main/java/net/aulcolonies/AulColoniesMod.java`, `core/ModConstants.java`.

ID `aul_colonies`, name `AUL Colonies`, main entrypoint `net.aulcolonies.AulColoniesMod`, version из единого Gradle-свойства `1.0`, authors `proxima812`, `const_proxima`, MIT, Minecraft ровно 1.21.11, Java >=21, проверенные ограничения Loader/API. Не добавлять фиктивные ссылки GitHub, mixin-конфиги и клиентский entrypoint без потребителя. Исходную иконку не выдавать за готовый Minecraft-ресурс и не генерировать новую без запроса.

Проверить обработанные ресурсы, компиляцию и версию в JAR. Коммит.

## 3. Конфигурация

Файлы: `config/AulConfig.java`, `config/ConfigLoader.java`, соответствующие `src/test/java/.../config/*Test.java`.

Неизменяемая валидированная модель; файловый ввод отдельно от правил. Использовать Gson из окружения только после подтверждения classpath. Тесты с временными каталогами: отсутствие файла, defaults, ошибки полей/типов/JSON, null, новая схема, недоступный путь. Исходный ошибочный файл сохраняется. Не менять реальный config пользователя. Коммит после unit-тестов.

## 4. Минимальная доменная модель

Файлы: `village/VillageId.java`, `Village.java`, `VillageState.java`, `VillageManager.java` и необходимые небольшие value objects; тесты в `src/test/java/.../village/`.

Проверить непустой UUID, координаты/измерение, регистрацию, точные дубликаты ID и центра, независимость измерений и неизменяемые результаты. Persistence ещё не подключать; снимок модели должен быть пригоден для будущего codec. Тестовое поселение — только в тесте. Коммит.

## 5. Серверный жизненный цикл и команды

Файлы: `core/ModBootstrap.java`, `integration/fabric/FabricEventHandlers.java`, `command/AulCommands.java`; небольшой объект серверной сессии при необходимости.

Регистрация событий однократная; сессия на конкретный сервер и очистка на остановке. Команды help/version/status без зависимости от клиентских классов и наличия игрока, права для status. Статус не обещает работающий AI/persistence. При disabled конфигурации доступны команды. Логи содержат Minecraft 1.21.11 и мод 1.0. Коммит после доступных проверок.

## 6. Проверки и CI

Файлы: `.github/workflows/build.yml`, необходимые тесты, актуализация README и TESTING.md.

CI: checkout, проверка wrapper, JDK 25 + доступный toolchain 21, `./gradlew clean build`, сохранение JAR и тестовых отчётов. Закрепить actions проверенными commit SHA при реализации. Никакой автоматической публикации и запуска реальных миров.

Game Test задачи подключать только после проверки DSL Loom/Fabric для выбранных версий. Не писать фиктивный тест загрузки и не выдавать его за прогон Minecraft. Игровой запуск требует разрешения пользователя; 2026-11-16 разрешены изолированные проверки на текущем ПК.

## Приёмка

Локально или в CI: чистая сборка, реальные unit-тесты, remapped JAR, корректные обработанные метаданные и LICENSE, отсутствие клиентских классов в серверном пути. Отдельно на другом ПК: загрузка singleplayer/dedicated server, команды, создание/повреждение конфига и повторное открытие мира. Foundation завершён только после подтверждённых проверок; иначе указать оставшийся перечень.

Следующий этап — Village Core: реальное обнаружение, пространственный индекс, SavedData со schemaVersion, миграции и `/aul villages`, затем расширение новой ванильной генерации тремя складами. Порядок и критерии — в [VILLAGE_CORE_PLAN.md](VILLAGE_CORE_PLAN.md); профессии и теги ru/en — в [PROFESSIONS.md](PROFESSIONS.md). Полноценный AI не входит в Village Core.
