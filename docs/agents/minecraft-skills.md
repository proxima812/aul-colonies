# Навыки агентов для Minecraft/Fabric

Сторонние навыки (skills) с предметными правилами для Fabric-модов. Подключены для Claude Code (`.claude/skills/`) и Codex (`.agents/skills/`). Правила [AGENTS.md](../../AGENTS.md) важнее навыков: если навык требует сразу писать Game Tests, менять конфигурацию окружения или переносить код, действует AGENTS.md.

## Что установлено

Источник — [rfizzle/mercantile](https://github.com/rfizzle/mercantile), коммит `82cfa7c957fa2ed1eb4fd4886e15e04182b4f92d`, лицензия MIT. Это Fabric-мод на Minecraft 1.21.1 с Official Mojang Mappings, поэтому имена классов совпадают с нашими, а часть сигнатур устарела (см. поправки ниже).

| Навык | Когда применять |
|---|---|
| `mc-tick-work` | Обработчики событий и периодическая работа на тиках: сброс статических коллекций на `SERVER_STOPPED`, интервальные проходы, бюджет по игрокам и загруженным чанкам, без принудительной загрузки чанков. |
| `mc-shared-state` | Менеджеры и кэши с общим состоянием: снимок `volatile` в локальную переменную, атомарность инвариантов между картами, миграция формата, ограничение и детерминированный порядок сохраняемых коллекций. |
| `mc-persistence` | Выбор места хранения (тег, Attachment, SavedData, NBT блок-сущности), единая точка записи с пометкой dirty, совместимые кодеки с `optionalFieldOf`, `getGameTime()` для сохраняемого времени. |
| `mc-entity-ai` | Поведение мобов: `Goal` для классических мобов, `BehaviorBuilder` для мозга жителей, правка оценки узлов пути через mixin на RETURN. |
| `mc-mixin-craft` | Mixin, accessor, invoker и access widener: узкая цель внедрения, префикс `modid$`, `defaultRequire: 1`, клиентские mixin только в `client`. |

`mc-tick-work`, `mc-shared-state`, `mc-persistence` и `mc-mixin-craft` поставлены командой `npx skills add rfizzle/mercantile -s <навык> -a claude-code -a codex --copy` и записаны в `skills-lock.json`. Навык `mc-entity-ai` установщик отклоняет: в поле `description` есть `: `, и YAML не разбирается. Поэтому он скопирован вручную с одной правкой — описание взято в кавычки. В `skills-lock.json` его нет, и `npx skills update` его не обновит.

## Поправки под 1.21.11

Примеры в навыках написаны для 1.21.1. Правила переносимы, имена и сигнатуры сверять с нашим кодом и с исходниками 1.21.11:

- `ResourceLocation` в 1.21.11 называется `Identifier`.
- SavedData описывается через `SavedDataType(id, constructor, codec, dataFixType)` с кодеком, а не через `SavedData.Factory` и `save(CompoundTag, …)`. Образец — [VillageSavedData](../../src/main/java/net/aulcolonies/persistence/VillageSavedData.java).
- Предупреждение `mc-persistence` про `null` в `DataFixTypes` верно и для 1.21.11: `DimensionDataStorage.readTagFromDisk` вызывает `DataFixTypes.update` без проверки на `null` (проверено по байткоду 2026-12-09). `VillageSavedData` передаёт `null`, но читает файл сам и не использует `computeIfAbsent`/`get`. Новый SavedData с загрузкой через `computeIfAbsent` должен получать не-`null` `DataFixTypes` или читать файл так же явно.
- Жители: `net.minecraft.world.entity.npc.villager.Villager`; `VillagerGoalPackages.getCorePackage(Holder<VillagerProfession>, float)` принимает профессию как `Holder`.
- `WalkNodeEvaluator.getPathType(PathfindingContext, int, int, int)` совпадает с примером навыка.
- Attachments в проекте регистрируются через `AttachmentRegistry.create(…)`; образец — [ProtectedBlocks](../../src/main/java/net/aulcolonies/integration/fabric/ProtectedBlocks.java).
- Права команд: `source.permissions().hasPermission(Permissions.COMMANDS_MODERATOR)` вместо `hasPermission(2)`.
- Префикс для `@Unique`-полей, внедряемых методов и методов accessor/invoker — `aulColonies$` (camelCase id мода, как во всех mixin проекта, например [ServerExplosionMixin](../../src/main/java/net/aulcolonies/mixin/ServerExplosionMixin.java)); навык `mc-mixin-craft` пишет `modid$` — у нас это `aulColonies$`, не `aul_colonies$`.
- Взрыв на сервере — `net.minecraft.world.level.ServerExplosion` (интерфейс `Explosion`): `explode()` вызывает `calculateExplodedPositions()` → `hurtEntities()` → `interactWithBlocks(List)` → `createFire(List)`. Сигнатуры сверены `javap` по Mojang-маппингу 2026-12-12; образец — [ServerExplosionMixin](../../src/main/java/net/aulcolonies/mixin/ServerExplosionMixin.java). MixinExtras (`@WrapOperation`, `@ModifyExpressionValue`) поставляется с Fabric Loader 0.20.1 и доступен без отдельной зависимости.
- Ссылки на навыки, которые не установлены (`mc-config`, `mc-mod-testing`, `mc-registration`, `mc-testing-mock`), и на моды Concord (Tribulation, Prosperity, Meridian) пропускать.
- Требования навыков писать Game Tests сразу не действуют на этапе кода и архитектуры: проверки записываются в [план проверок](../TEST_PLAN.md) и выполняются по запросу.

## Что не установлено и почему

- Остальные навыки mercantile (`mc-mod-testing`, `mc-gradle-builds`, `mc-datagen`, `mc-commands` и другие) завязаны на общую сборку Concord, его сайт и HUD или не относятся к текущим задачам.
- [hairyf/skills](https://github.com/hairyf/skills) `minecraft-modding` — общий процесс без предметных правил, требует переводы `zh_cn`/`zh_tw`; его `fabric` описывает Minecraft 26.2, JDK 25 и API после переименований Fabric 26.1.
- `chapmanjw/minecraft-java-fabric-claude-plugin` — MCP-сервер для строительства в живом мире, не для разработки мода.
- `mojang/minecraft-creator-tools` — Bedrock.
- `psb1234/fabric-minecraft-skill-1.20.1` — Minecraft 1.20.1.

Кандидаты на будущее: `mc-networking` из mercantile — когда понадобятся свои пакеты; `headlessmc` — для игровых прогонов по запросу.
