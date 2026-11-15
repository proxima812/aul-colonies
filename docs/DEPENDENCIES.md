# Зависимости и совместимость

Проверено по официальным публикациям 2026-11-15. Это фиксация кандидатов для будущей реализации; разрешение зависимостей и сборка проекта ещё не выполнены. Наличие артефакта и совместимость всей комбинации — разные проверки.

| Компонент | Выбор | Основание |
| --- | --- | --- |
| Minecraft | 1.21.11 строго | требование пользователя, есть в Fabric Meta |
| Java игрового кода и игры | 21 | требование; `options.release=21` и toolchain 21 |
| Fabric Loader | 0.20.1 | stable в Meta для 1.21.11 |
| Fabric API | 0.141.6+1.21.11 | последняя опубликованная версия именно с суффиксом +1.21.11; POM доступен |
| Fabric Loom | 1.19.4 | последняя числовая стабильная версия в Maven; remap plugin |
| Gradle Wrapper | 9.9.1 | текущий стабильный Gradle из официального versions API |
| JVM Gradle | JDK 25 | metadata Loom требует JVM 25, Gradle plugin API 9.8.0 |
| Mappings | Official Mojang, для 1.21.11 | `loom.officialMojangMappings()` |
| JUnit Jupiter | 6.1.3 | последняя числовая стабильная версия Maven Central; только для тестов |

## Важное различие Java

Loom 1.19.4 требует JVM 25 для процесса Gradle. Это не меняет целевую Java 21 мода: компиляция через toolchain 21 и `--release 21`, unit-тесты на 21, Minecraft на 21. Нельзя запускать Gradle с этим Loom на JDK 21. Если позже потребуется весь build исключительно на JDK 21, необходимо отдельно проверить и согласовать более ранний стабильный Loom, а не молча понижать версии.

Выбран plugin ID `net.fabricmc.fabric-loom-remap`. Для обфусцированного Minecraft 1.21.11 обычный `net.fabricmc.fabric-loom` не подходит: он предназначен для 26.1+. Официальная ветка example-mod 1.21.11 подтверждает remap plugin, Mojang Mappings и release 21, но использует SNAPSHOT Loom; его не копируем.

Планируемая фиксация в `gradle.properties`:

```properties
minecraft_version=1.21.11
loader_version=0.20.1
fabric_api_version=0.141.6+1.21.11
loom_version=1.19.4
mod_version=1.0
maven_group=net.aulcolonies
archives_base_name=aul_colonies
junit_version=6.1.3
```

Wrapper должен закреплять Gradle 9.9.1 и `distributionSha256Sum=d8a18a7a841dd5df825d35a685fad6f2d7f12ac0c280e57b67c27b4a520ba228`. Это контрольная сумма ZIP из официального endpoint; wrapper пока не создан. Перед коммитом wrapper проверить и его JAR.

## Источники

- [Fabric Develop](https://fabricmc.net/develop/).
- [Loader для 1.21.11](https://meta.fabricmc.net/v2/versions/loader/1.21.11).
- [Maven Fabric API](https://maven.fabricmc.net/net/fabricmc/fabric-api/fabric-api/maven-metadata.xml).
- [Maven Loom](https://maven.fabricmc.net/net/fabricmc/fabric-loom/maven-metadata.xml), [metadata Loom 1.19.4](https://maven.fabricmc.net/net/fabricmc/fabric-loom/1.19.4/fabric-loom-1.19.4.module).
- [Loom для Minecraft 1.21.11](https://docs.fabricmc.net/1.21.11/develop/loom/).
- [Example mod: ветка 1.21.11](https://github.com/FabricMC/fabric-example-mod/tree/1.21.11).
- [Gradle current](https://services.gradle.org/versions/current), [SHA-256 ZIP](https://services.gradle.org/distributions/gradle-9.9.1-bin.zip.sha256).
- [JUnit Maven metadata](https://repo.maven.apache.org/maven2/org/junit/jupiter/junit-jupiter/maven-metadata.xml). `release` сейчас указывает на 6.2.0-M1, поэтому выбираем стабильную 6.1.3, а не milestone.

## Сторонние компоненты

Fabric Loader/API/Loom — Apache-2.0; Gradle — Apache-2.0; JUnit — EPL-2.0. Minecraft и Mojang Mappings распространяются на условиях Mojang; MIT проекта на них не распространяется. Перед упаковкой проверить лицензии фактически разрешённых зависимостей; Minecraft, mappings и тестовые библиотеки не включать в мод. JSON обрабатывать Gson из окружения Minecraft после проверки доступности в compile/runtime classpath; отдельную JSON-библиотеку пока не добавлять.
