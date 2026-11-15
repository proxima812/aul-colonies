# Реализация Foundation — журнал

План: [FOUNDATION_PLAN.md](FOUNDATION_PLAN.md). Спецификация: [ARCHITECTURE.md](ARCHITECTURE.md) и исходный MASTER DEVELOPMENT PROMPT пользователя.

- 2026-11-15: пользователь запросил реализацию; работаем в ветке `foundation-1.0`, без push и без запуска игры.
- Задачи 1–2: добавлены Wrapper 9.9.1, фиксированные зависимости, Mojang Mappings, Java toolchain/release 21, метаданные 1.0 и минимальный entrypoint. SHA-256 wrapper JAR совпал с официальным: `621008afc4f5d59357fcf06ffa644dd5aade5e091bdc363742710445f73cdaf8`. Первая сборка загружает Gradle и зависимости; результат ещё не подтверждён.
- Ruling: локальный Gradle запускается имеющимся JDK 26.0.1, удовлетворяющим требованию Loom JVM >=25; игровой код и тесты остаются Java 21. Установки и глобальных изменений окружения нет. Для CI планируется JDK 25.
- Pre-flight: config → bootstrap использует неизменяемый AulConfig; village → серверная сессия использует VillageManager; команды читают сессию через bootstrap. Обнаружение и persistence отложены до Village Core, как в задании Foundation.
- Задача 3: тесты конфигурации подготовлены до реализации; проверяют реальные временные файлы, сохранение ошибочного оригинала, типы/границы и безопасное отключение при I/O.

- Задача 3: RED — javac теста сообщил отсутствующие AulConfig/ConfigLoader; GREEN — JUnit Console 6.1.3 на JDK 21 выполнил 10/10 тестов с Gson 2.11.0. Проверка Gradle с Minecraft-classpath ещё идёт. Конфигурация реализована без зависимости от Fabric API.
- Задача 4: RED — тесты до реализации не компилировались из-за отсутствия моделей; GREEN — весь доступный набор чистой логики через JUnit Console на Java 21: 17/17. Добавлены immutable Village/VillageLocation/VillageId, состояния, индексы ID/центра и контролируемая смена состояния; автоматических изменений мира нет.
