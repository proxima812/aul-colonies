# Разработка

## Окружение и сборка

Проверено 2026-11-15 на macOS aarch64: системный java указывает на OpenJDK 17.0.20, но локально доступны JDK 21.0.12 и 26.0.1. Для Gradle 9.9.1 использован JDK 26.0.1, для компиляции и unit-тестов — toolchain 21. Глобальные настройки не менялись. Loom требует JVM 25+; код мода имеет target/release 21.

Нужны оба JDK: 25+ для сборочного процесса и 21 для toolchain. Автоскачивание toolchain отключено; установите JDK 21 отдельно. Системный Gradle не нужен — используйте Wrapper.

Если JDK обнаружены автоматически:

```sh
./gradlew clean build --warning-mode fail
```

Проверенная команда для этого Mac:

```sh
JAVA_HOME=/opt/homebrew/opt/openjdk/libexec/openjdk.jdk/Contents/Home ./gradlew -Dorg.gradle.java.installations.paths=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home clean build --warning-mode fail
```

В Windows PowerShell укажите собственные установленные пути:

```powershell
$env:JAVA_HOME = "C:\Java\jdk-25"
.\gradlew.bat "-Dorg.gradle.java.installations.paths=C:\Java\jdk-21" clean build --warning-mode fail
```

Это примеры расположения JDK на Windows, а не автоматически создаваемые каталоги. Для другого пути с пробелами передавайте весь `-D...` аргумент в кавычках.

`build` выполняет unit-тесты и compileGametestJava, но не запускает Minecraft. Результат — `build/libs/aul_colonies-1.0.jar`; sources и dev JAR для установки не подходят. Game Test включается только явным `-PgameTests=true`: см. [TESTING.md](TESTING.md). EULA автоматически не принимается.

CI настроен для Ubuntu/Windows, устанавливает Temurin 21 и 25, валидирует Wrapper, собирает мод и сохраняет JAR/отчёты. CI ещё не выполнялся удалённо. Push не выполнялся.

## Конфигурация

Файл `config/aul_colonies.json` создаётся при первом запуске, UTF-8:

```json
{
  "schemaVersion": 1,
  "general": {"enabled": true, "debugLogging": false},
  "villages": {
    "autoDiscovery": true,
    "maxVillagesPerDimension": 100,
    "discoveryIntervalTicks": 200,
    "discoveryRadius": 32,
    "minimumVillagers": 2,
    "minimumBeds": 2
  },
  "citizens": {"aiEnabled": true, "maxUpdatesPerTick": 20, "lumberjacksPerVillage": 4, "farmersPerVillage": 4, "buildersPerVillage": 2, "craftersPerVillage": 2, "couriersPerVillage": 2, "smeltersPerVillage": 1, "quarrymenPerVillage": 1, "shepherdsPerVillage": 1, "guardsPerVillage": 1, "merchantsPerVillage": 1, "childGrowthMultiplier": 2},
  "economy": {"enabled": true},
  "construction": {"enabled": false},
  "worldGeneration": {"glassWarehouses": true},
  "simulation": {"keepActiveVillagesLoaded": false, "maxLoadedVillages": 4, "tickingRadiusChunks": 2, "maxLoadedChunks": 324}
}
```

Работают сохранения реестра, [ограниченное обнаружение](DISCOVERY.md), [генерация складов](WAREHOUSE_IMPLEMENTATION_PLAN.md), назначение ролей, работы жителей, экономика запросов, стройка и механики игрока ([README](../README.md)). Флаги `economy.enabled` и `construction.enabled` зарезервированы и сейчас ни на что не влияют: экономика и стройка работают всегда, пока включены `general.enabled` и `citizens.aiEnabled` (учитывать их начнут, только когда значение по умолчанию станет `true`, иначе старые конфиги с `false` остановили бы стройку). При `general.enabled=false` команды и загрузка данных доступны в диагностических целях, симуляция остановлена. `autoDiscovery=false` отключает обнаружение. `aiEnabled=false` отключает обработку ролей и работ. Отсутствующее поле `glassWarehouses` включает генерацию, явное `false` и неверный тип значения выключают её.

Версия схемы строго поддерживаемая. Отсутствующие поля получают значения по умолчанию. Допустимы `maxVillagesPerDimension` 1–1000, `discoveryIntervalTicks` 20–72000, `maxUpdatesPerTick` 1–200 , `lumberjacksPerVillage` и `farmersPerVillage` 0–16, `buildersPerVillage`, `craftersPerVillage`, `couriersPerVillage`, `smeltersPerVillage`, `quarrymenPerVillage`, `shepherdsPerVillage`, `guardsPerVillage` и `merchantsPerVillage` 0–4. Значение неверного типа заменяется запасным значением с предупреждением. Исходный файл сохраняется целиком, включая неизвестные поля.

Множитель `citizens.childGrowthMultiplier` принимает целые числа от 1 до 16. Если ключ отсутствует, действует 2×. Значение 1 возвращает ванильную скорость. При 2× ребёнок в активной деревне вырастает примерно за 10 минут при 20 TPS, при 4× — за 5 минут. Требуется включённый ИИ жителей. Подробнее в [плане роста](GROWTH_PLAN.md#r7-ускоренное-взросление).

Квоты `citizens.*PerVillage` — наибольшее число работников профессии в поселении. С R2 (2026-12-09) действующую квоту дополнительно ограничивает население: один лесоруб или фермер на 4 взрослых, один работник остальных профессий на 6 взрослых, но не меньше одного ([профессии](PROFESSIONS.md#назначение-ролей-по-спросу)). Значения по умолчанию с R2: лесорубы и фермеры 4, строители, ремесленники и курьеры 2, плавильщики, каменотёсы и пастухи 1; уже созданный файл конфигурации сохраняет записанные в нём значения, а отсутствующий ключ получает новое значение по умолчанию. Лесорубы и фермеры назначаются по объёму заказов своей профессии, а пока план запросов поселению заказов не публиковал — до квоты (с 2026-12-09, задача A23; ключи и диапазоны не менялись). Строитель — только по спросу (открытая стройка или нехватка кроватей) и не больше `buildersPerVillage`; `0` запрещает автоматического строителя, и план развития дом не начнёт. Ремесленник — по одному на заказ изготовления на доске и не больше `craftersPerVillage` (ключ добавлен 2026-12-08). Курьеры назначаются для кормления, доставки материалов на стройки и сбора груза в пределах квоты `couriersPerVillage`. Ключ добавлен 2026-12-09 без смены `schemaVersion`; `0` запрещает автоматического курьера ([курьер и кормление](PROFESSIONS.md#курьер-и-кормление)). Плавильщик назначается при заказах печи на доске и не больше `smeltersPerVillage` (ключ добавлен 2026-12-09 без смены `schemaVersion`, по умолчанию 1; [плавильщик](PROFESSIONS.md#плавильщик-a27)). Каменотёс — при заказах карьера и не больше `quarrymenPerVillage` (ключ добавлен 2026-12-09, по умолчанию 1; [каменотёс](PROFESSIONS.md#каменотёс-a28)). Пастух — при заказах шерсти и не больше `shepherdsPerVillage` (ключ добавлен 2026-12-09, по умолчанию 1; [пастух](PROFESSIONS.md#пастух-a29)). Стражник — когда на территории есть тёмные места и факелы для них, не больше `guardsPerVillage` (ключ добавлен 2026-12-09, по умолчанию 1; [стражник](PROFESSIONS.md#стражник-и-освещение)). Торговец — когда излишек деревни нужен соседней деревне с изумрудами, не больше `merchantsPerVillage` (ключ добавлен 2026-12-09, по умолчанию 1; [торговля](PLAYER_PLAN.md#p9-торговля-между-деревнями)). Ключ `buildersPerVillage` добавлен 2026-12-08 без смены `schemaVersion`: в старом файле его нет, и действует значение по умолчанию. Правила назначения — в [реестре профессий](PROFESSIONS.md#назначение-ролей-по-спросу).

Секция `simulation` — удержание областей ACTIVE-поселений без игроков рядом, по умолчанию выключено. `maxLoadedVillages` 1–64, `tickingRadiusChunks` 0–4 (радиус тикающих сущностей вокруг центрального чанка; FULL-область тикета на 2 чанка шире), `maxLoadedChunks` 1–4096 (сумма FULL-чанков всех областей). Неверное значение `keepActiveVillagesLoaded` выключает опцию. На выделенном сервере пауза `pause-when-empty-seconds` (по умолчанию 60) останавливает весь тик; мод её не меняет. Подробности — [«Симуляция без игроков»](VILLAGE_CORE_RUNTIME_REPORT.md#симуляция-без-игроков).

Повреждённый JSON, корневой null/массив или неподдерживаемая схема не перезаписываются. Процесс использует безопасный конфиг с отключённой симуляцией и диагностикой. Defaults создаются через `CREATE_NEW`: уже появившийся файл нельзя заменить. В отличие от первоначального плана атомарный rename не используется, поскольку он может затереть одновременно созданную цель. При прерывании первоначальной записи возможен неполный новый файл; следующий запуск отключит симуляцию и сохранит его для исправления. Ошибка I/O не валит сервер: диагностический режим и явное предупреждение.

Reload отсутствует; после изменения конфига перезапустите процесс игры/сервера, а не только мир. Конфиг загружается один раз при onInitialize.

## Правило Git

Каждое законченное логическое изменение: проверка → `git diff --check` → просмотр diff → коммит сразу. Коммитить явные пути. Не выполнять автоматический push. Версия мода начинается с 1.0; изменение версии — отдельное осмысленное действие, не на каждый коммит.
