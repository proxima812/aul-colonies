# Игровые проверки Foundation — 2026-11-16

Пользователь разрешил запуск на текущем ПК и принял EULA для изолированных тестов.
Проверено на Windows, Gradle 9.9.1 / Microsoft JDK 25.0.3, игровой runtime и toolchain — JDK 21.0.7.
Minecraft 1.21.11, Fabric Loader 0.20.1, Fabric API 0.141.6+1.21.11.
Производственный код соответствует исходному `d7a9fc4`; клиентский тест — `7bf481d`.
Текущая ветка — `main`; старое имя `foundation-1.0` в журнале относится к прошлому окружению.

## Выполнено

- `./gradlew.bat clean build --warning-mode fail`: успешная полная сборка, 18 unit-тестов без ошибок и пропусков. Последующий `build --warning-mode fail` с клиентским тестом также успешен.
- `./gradlew.bat -PgameTests=true runGameTest --warning-mode fail`: настоящий тестовый сервер запущен и штатно остановлен. Runner сообщил `All 2 required tests passed`; в проекте объявлен один метод `initializationAndConsoleCommands`, поэтому это не заявляется как два теста проекта. Проверены entrypoint, серверная сессия, пустой реестр, help/version/status из консоли и ограничение прав status.
- `./gradlew.bat -PclientGameTests=true runClientGameTest --warning-mode fail`: настоящий клиент с подключённым игроком создал два мира и повторно открыл первый. Проверены help/version/status на источнике игрока с заданными правами, отказ исполнения status без прав, независимость менеджеров и освобождение всех трёх серверных сессий.
- В первом мире тест записал поселение только в менеджер сессии. Во втором и повторно открытом первом реестры пустые: состояние не протекает между мирами. Это ожидаемое поведение Foundation без persistence.
- Три скриншота после `waitForChunksRender()` просмотрены: мир отрисован; на первом и повторно открытом виден ответ status, версия и ноль поселений. В момент второго снимка чат уже исчез; выполнение команд подтверждено утверждениями теста и логом.
- `build --dry-run`: игровых запусков в обычной сборке нет.

## Dedicated server

Шесть отдельных процессов Java 21, обычный Fabric dedicated server без тестового мода;
каждый дождался `Done`, выполнил `aul help`, `aul version`, `aul status`, затем `stop`.
В каждом запуске подтверждены одна новая сессия, ноль поселений и освобождение сессии при остановке.

1. Отсутствующий конфиг: defaults созданы, enabled=true.
2. Повторный запуск того же мира: enabled=true, конфиг побайтно сохранён.
3. `general.enabled=false`: enabled=false, команды доступны.
4. Повреждённый JSON `{broken json`: enabled=false, предупреждение, файл побайтно сохранён.
5. `schemaVersion=999`: enabled=false, предупреждение, файл побайтно сохранён.
6. Восстановлены исходные defaults: enabled=true, команды доступны.

Изолированный каталог — `build/run/foundationDedicated`, мир `foundation-smoke`.
Сервер слушал только `127.0.0.1` со случайным портом и `online-mode=false` для локального теста.
Запуск выполнен временным Python-harness из `.gradle/aul-validation/`: команда Java экспортирована
из Loom `runServer`, затем использованы тот же classpath/main/JVM properties с отдельным workingDir.
Harness проверял коды выхода, ответы, лог освобождения и исходные байты конфигурации.
Это проверка dev runtime; установка remapped JAR в отдельный production-профиль этим не проверена.

## Артефакты

Игровой JAR: `build/libs/aul_colonies-1.0.jar`.
SHA-256 Windows-сборки: `b8295eae4aeaccdf8d038ca2824a9f996e00ed669d1c124ccdafd0fd51e02ab5`.
Хеш отличается от исторической macOS-сборки; межплатформенная побайтовая воспроизводимость не заявляется.

Локальные данные, исключённые из Git:

- `build/test-results/test/*.xml` и `build/reports/tests/test/index.html`;
- `build/run/gameTest/logs/latest.log`;
- `build/run/clientGameTest/logs/latest.log` и `screenshots/*.png`;
- `build/validation/foundation/dedicated-results.json` и шесть отдельных `*.log`;
- `build/validation/foundation/client-first-attempt/latest.log` — неуспешная подготовка первого клиентского теста;
- `build/validation/foundation/client-passed/` — копия успешного лога и трёх PNG перед повторным прогоном;
- `build/validation/foundation/client-gradle.log` — повторный прогон после коммита теста.

`clean` удалит `build`; следующий клиентский прогон удаляет свой `build/run/clientGameTest`.
Пользовательские миры и глобальные настройки не менялись. Все запущенные проверками серверы и клиенты остановлены.

## Границы результата

Автоматическая игровая проверка реализованного Foundation пройдена. Ручной ввод через интерфейс,
сетевое подключение внешнего игрока, отдельный production-профиль с remapped JAR и конфигурационные
варианты в отдельных процессах singleplayer не проверялись. Смена конфигурации проверена на dedicated server.
Управление окнами недоступно: `Computer Use native pipe is unavailable` (os error 2);
клиент проверялся через официальный Fabric Client GameTest API, без обхода этого ограничения.

Первый клиентский прогон остановился из-за ошибочного предположения теста о правах игрока:
стандартный мир Fabric создаётся без cheats. Исправлена подготовка источников команд
с ALL_PERMISSIONS и NO_PERMISSIONS; утверждения сохранены. Производственных дефектов не обнаружено.
В логах есть сообщения vanilla/dev окружения о Realms-токене, anisotropic filtering и отсутствующем
server.properties при первом Game Test; они не помешали успешному выполнению.
Профилирование и удалённый CI не выполнялись. Village Core, AI, экономика и строительство не реализованы.

API теста сверялся с [официальной документацией Fabric 1.21.11](https://github.com/FabricMC/fabric-docs/blob/main/versions/1.21.11/develop/automatic-testing.md)
и исходниками API установленной зависимости; сторонние моды и их ресурсы не использованы.
