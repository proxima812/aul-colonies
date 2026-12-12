# Изученные решения сторонних проектов

## Смена профессии и груз прежней работы (A23) — 2026-12-09

Изучен MineColonies `version/main`, коммит `d31c34dce1a7d7397db862f407ac0ac6681cc99d`. Общая схема найма описана ниже, в разделе «Назначение жителей на работу»; здесь — то, что важно для смены роли:

- [WorkerBuildingModule.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/buildings/modules/WorkerBuildingModule.java): `onColonyTick` (~стр. 170) — автонайм одного безработного за проход; `onRemoval` (~224) — при снятии с работы отменяются все заявки жителя (`cancelAllRequestsOfCitizenOrBuilding`);
- [AbstractJob.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/jobs/AbstractJob.java): `onRemoval` (~426) — сброс работы, связи со зданием и снаряжения в инвентарь; инвентарь не трогается;
- [CitizenJobHandler.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/entity/citizen/citizenhandlers/CitizenJobHandler.java): `onJobChanged` (~98) — новая работа создаёт свой AI, инвентарь остаётся прежним;
- [AbstractEntityAIBasic.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/entity/ai/workers/AbstractEntityAIBasic.java): `inventoryNeedsDump` (~409) — сброс инвентаря, когда он полон, после `ACTIONS_UNTIL_DUMP` действий или по желанию работы; `dumpInventory` (~1158) и `dumpOneMoreSlot` (~1230) — обход по слотам, здание оставляет работнику нужное ему (`buildingRequiresCertainAmountOfItem`); полное здание — жалоба жителя и заявка курьеру на вывоз;
- [CitizenConstants.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/api/util/constant/CitizenConstants.java): `ACTIONS_UNTIL_DUMP = 32` (~166);
- [CitizenManager.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/managers/CitizenManager.java): `getJoblessCitizen` (~410); [BuildingUtils.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/util/BuildingUtils.java): `canAutoHire` (~109); [HiringMode.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/api/colony/buildings/HiringMode.java);
- [JobDeliveryman.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/jobs/JobDeliveryman.java): `onRemoval` (~437) и `triggerActivityChangeAction` (~168) — уволенный или неактивный курьер переводит все свои заявки доставки в `FAILED` (`cancelAssignedRequests`, ~419), и система запросов переразрешает их; груз в его инвентаре специально не возвращается.

Как это устроено в MineColonies:

- Автоматической смены профессии нет. Автонайм берёт только безработных; работник остаётся в здании, пока игрок его не уволит или здание не исчезнет. Поэтому защиты от частой смены там не нужно.
- При смене работы груз прежней специально не сдаётся. Новая работа сбрасывает в своё здание весь инвентарь, кроме того, что здание оставляет работнику. Это происходит при первом сбросе: инвентарь полон, прошло 32 действия или работа сама просит. У каждой работы своё здание со своим складом, а дальше предметы развозит курьер.
- Заявки уволенного работника отменяются сразу, при снятии с работы.
- Курьер при увольнении бросает свои доставки: заявки переразрешаются, а то, что он нёс, сбросит в своё здание следующая работа.

Что взяли:

- Отмену своего при снятии с работы. У нас ремесленник в `release` снимает резерв `task:craft:*` и захват заказа.
- Различие «своё работы — оставить себе»: аналог нашего `keep` (саженцы лесоруба, семена фермера). При смене роли мы сдаём и это: новой роли оно не нужно.
- Полный склад не теряет предметы: у MineColonies жалоба и заявка курьеру, у нас ожидание с причиной в этапе работы и повтор раз в 100 тиков. Заявку на вывоз можно добавить, когда курьер начнёт возить не только еду: курьер A20 пока только кормит.
- Курьер, снятый с работы, бросает поездку: `CourierWork.release` снимает резерв `task:feed:*`, и план запросов снова видит эту еду свободной.

Что сделали иначе и почему:

- **Смена роли по объёму заказов.** В маленькой деревне жителей меньше, чем профессий, которым они нужны, а зданий-ёмкостей у нас нет. Поэтому работник профессии без заказов переходит к открытым заказам: одна смена за проход, не чаще 1200 тиков на поселение.
- **Отдельный шаг сдачи до новой работы**, а не сброс всего в новом здании. Склад у поселения общий, и каждая работа сдаёт только свой груз. Без отдельного шага брёвна бывшего лесоруба навсегда остались бы у фермера: фермер сдаёт только урожай. Шаг идёт раньше новой работы: иначе она начинала бы с чужим инвентарём, а чужой груз, который ремесленник сдал бы как свой, записался бы в статистику на него. Незавершённая сдача отмечена тегом сущности и переживает рестарт.
- **Груз определяется правилом роли, а не списком из памяти работы.** Тег хранит только роль, поэтому после рестарта груз узнаётся так: всё, что ванильный житель не подбирает сам (`#villager_picks_up`), а у фермера ещё его урожай и семена, у курьера — еда размножения. Своя еда жителя остаётся у него.
- **Еда размножения — груз курьера**, хотя ванильный житель подбирает её сам (добавлено при слиянии с A20). Своей еды у курьера нет: его работа сдаёт на склад любую такую еду, а перепись его не кормит. Без этого хлеб недоставленной поездки остался бы у бывшего курьера: его могли бы съесть при ванильном размножении, а статистика записала бы его в расход на кормление. В MineColonies тот же груз ушёл бы в здание новой работы при первом сбросе.

Код MineColonies (GPL-3.0) не копировался.

## Курьер, кормление и рост населения (A20) — 2026-12-09

Изучен MineColonies `version/main`, коммит [`d31c34d`](https://github.com/ldtteam/minecolonies/tree/d31c34dce1a7d7397db862f407ac0ac6681cc99d). Снимок собран под Forge 1.20.1 ([gradle.properties](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/gradle.properties)). Ниже — только идеи и константы; код (GPL-3.0) не переносился. Всё прочитано по исходникам, в игре не проверялось.

Курьер:

- **Выбор задачи** — [JobDeliveryman](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/jobs/JobDeliveryman.java). Сначала личная очередь курьера. Иначе каждый запрос склада получает оценку `1 + приоритет + (размер очереди − индекс) − √(манхэттенское расстояние)`; цель в незагруженном чанке — штраф −1000. Пропущенные запросы получают +1 до потолка 14.
- **Шкала приоритетов** — [AbstractDeliverymanRequestable](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/api/colony/requestsystem/requestable/deliveryman/AbstractDeliverymanRequestable.java): здание до 10, доставки со склада 13, потолок старения 14, срочное действие игрока 15.
- **Склад для запроса** — [DeliverymenRequestResolver](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/requestsystem/resolvers/DeliverymenRequestResolver.java): `max(расстояние / 10, 1) + длина очереди`.
- **Пакет** — к выбранному запросу добавляются запросы с той же целью, до `1 + Adaptability / 5` (JobDeliveryman).
- **Погрузка и выгрузка** — [EntityAIWorkDeliveryman](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/entity/ai/workers/service/EntityAIWorkDeliveryman.java). Перед рейсом инвентарь курьера должен быть пуст, иначе он сначала сдаёт всё на склад; со склада берёт ровно нужное. Если у цели нет места, остаток остаётся у курьера и едет обратно на склад.
- **Курьер не ест свой груз** — [BuildingDeliveryman](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/buildings/workerbuildings/BuildingDeliveryman.java): проверка `canEat` отвергает еду текущей доставки.

Кормление:

- Своя шкала сытости 0–60, она падает со временем; житель идёт есть при сытости 2,5 и ниже. Флаг `justAte` после еды — защита от перекорма ([CitizenData](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/CitizenData.java), [CitizenAI](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/entity/ai/workers/CitizenAI.java)).
- Повар кладёт еду прямо в инвентарь жителя — столько, сколько закрывает недостаток сытости ([EntityAIWorkCook](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/entity/ai/workers/service/EntityAIWorkCook.java)). Ресторан держит запас блюд и отменяет заказ, когда запас набран ([RestaurantMenuModule](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/buildings/modules/RestaurantMenuModule.java)).

Рост населения:

- Ёмкость колонии — кровати жилых зданий ([CitizenManager](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/managers/CitizenManager.java), `calculateMaxCitizens`). CitizenManager создаёт только стартовых жителей.
- Детей создаёт [ReproductionManager](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/managers/ReproductionManager.java) (`trySpawnChild`): жителей меньше ёмкости, есть свободная кровать, есть мужчина и женщина. Еда и счастье не проверяются.

Что взято как идея:

- Перед поездкой курьер сдаёт прежний груз — у нас еду размножения в инвентаре.
- Неотданный груз возвращается на склад, ничего не теряется.
- Защита от перекорма. Курьер кладёт ровно недостаток до порога и не кормит тех, кому еда не нужна. План запросов вычитает хлеб, который курьеры уже несут или зарезервировали.
- Курьер не тратит груз на себя: перепись исключает курьеров, правило их не кормит.

Что сделано иначе и почему:

- **Рост — только ванильным размножением.** Нужны 12 очков еды и свободная кровать, жители не появляются из воздуха. Поэтому без свободной кровати курьер не раздаёт еду: при рождении родители съедают её раньше, чем ищется кровать ([PROFESSIONS_PLAN.md](PROFESSIONS_PLAN.md#циклы-роста)).
- **Сытость — ванильная:** `Villager.foodLevel` плюс еда в инвентаре; своей шкалы нет. Повара и ресторана нет — еду несёт курьер.
- **Нет очереди доставок, оценки задач и пакетов разных целей.** Поездка — одна пара жителей по `FeedingRule`, по умолчанию один курьер на поселение. Старение приоритетов — у плана запросов (A22).
- **Груз не защищён от ванильных правил.** Груз курьера от 12 очков делает его самого готовым к размножению: `Villager.canBreed` считает еду в инвентаре. Защитить груз, как `canEat` в MineColonies, можно только меняя ванильную логику. Груз на поездку маленький и держится недолго, а учёт остаётся точным (см. ограничения в [PROFESSIONS.md](PROFESSIONS.md#курьер-и-кормление)).

Неточность в наших документах исправлена: рост населения MineColonies раньше приписывался `CitizenManager` ([PROFESSIONS_PLAN.md](PROFESSIONS_PLAN.md#изученные-решения-minecolonies)).

## Груз в пути — 2026-12-09

Изучен MineColonies `version/main`, коммит `d31c34dce1a7d7397db862f407ac0ac6681cc99d`: [RequestState.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/api/colony/requestsystem/request/RequestState.java) — состояния `CREATED`, `REPORTED`, `ASSIGNING`, `ASSIGNED`, `IN_PROGRESS`, `RESOLVED`, `FOLLOWUP_IN_PROGRESS`, `COMPLETED`, `OVERRULED`, `CANCELLED`, `RECEIVED`, `FINALIZING`, `FAILED`.

Как это устроено: запрос — долгоживущий объект. Пока он `IN_PROGRESS`, исполнитель держит его за собой, и где сейчас предметы — на складе, в руках курьера или у ремесленника — запрос не пересчитывается. Повторного заказа «потерявшихся» предметов не бывает, потому что нужду не пересчитывают по складу.

Что сделали иначе (A25): наш план пересчитывает нужду по фактическим остаткам раз в 100 тиков, поэтому предметы в пути надо добавить к остаткам явно — груз ремесленника считается запасом. А чтобы пересчитанный посреди партии заказ не повторял уже сделанное, вместо состояния запроса у заявления есть номер публикации, с которой оно действует, и ремесленник засчитывает ему только сделанное после неё. Код MineColonies (GPL-3.0) не копировался.

## Старение запросов — 2026-12-09

Изучен MineColonies `version/main`, коммит `d31c34dce1a7d7397db862f407ac0ac6681cc99d`:

- [AbstractDeliverymanRequestable.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/api/colony/requestsystem/requestable/deliveryman/AbstractDeliverymanRequestable.java): константы `MAX_BUILDING_PRIORITY = 10`, `DEFAULT_DELIVERY_PRIORITY = 13`, `MAX_AGING_PRIORITY = 14`, `PLAYER_ACTION_PRIORITY = 15`; метод `incrementPriorityDueToAging` (~стр. 96) — `priority + 1`, не выше `MAX_AGING_PRIORITY`; `scaledPriority` (~37) — задел под нелинейную шкалу, сейчас тождество.
- [JobDeliveryman.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/jobs/JobDeliveryman.java) (~стр. 225–300): курьер берёт из очереди склада заявку с наибольшим приоритетом; каждая заявка, стоявшая в очереди раньше выбранной (то есть пропущенная), получает +1. Попутные заявки к той же цели добавляются в маршрут.

Как это устроено: старение привязано не ко времени, а к событию «заявку обошли». Предел 14 выше любого приоритета, который игрок задаёт зданию (10), и выше доставок ремесленникам (13), но ниже действия игрока (15). В комментарии авторы признают: очень старые заявки превращают очередь в FIFO, и новым заявкам высшего приоритета приходится ждать.

Что взяли: надбавку за ожидание с пределом, чтобы низкоприоритетный запрос не ждал вечно, и предел, оставляющий решения игрока сильнее старения.

Что сделали иначе и почему:

- **Время, а не пропуски.** Наш план пересчитывается целиком раз в 100 тиков, и «пропуск» в нём не событие: заявки не стоят в очереди к одному исполнителю. Надбавка — +25 за каждый полный игровой день, пока склад не закрывает запрос полностью (`RequestAging`); время — `gameTime`, поэтому сон и `/time set` его не меняют.
- **Предел +100** — один шаг между категориями по умолчанию: старый запрос догоняет следующую категорию, но не перепрыгивает через две. Итог не выше 1000.
- **Возраст не сохраняется.** Запросы у нас производные: после рестарта возраст считается заново, закрытый или исчезнувший запрос забывается. В MineColonies приоритет — поле долгоживущего объекта заявки.
- **ID заказа без приоритета.** У MineColonies заявка — объект с токеном, и приоритет меняется внутри него. У нас заказы пересчитываются, поэтому ID должен не зависеть от приоритета, иначе каждое старение отрывало бы резерв начатого изготовления от его заказа (A22).

Код MineColonies (GPL-3.0) не копировался.

## Фермер: выбор культуры — 2026-12-08

Изучен MineColonies `version/main`, коммит `d31c34dce1a7d7397db862f407ac0ac6681cc99d`, только `src/main/java`:

- [EntityAIWorkFarmer.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/entity/ai/workers/production/agriculture/EntityAIWorkFarmer.java): `prepareForFarming` (~стр. 209), `canGoPlanting` (~337), `workAtField` (~517), `plantCrop` (~747), `findHarvestableSurface` (~782), константа `MAX_BLOCKS_MINED`;
- [FarmField.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/buildingextensions/FarmField.java): поле `seed`, `getSeed`/`setSeed`, стадии `EMPTY → HOED → PLANTED`;
- [FarmFieldUpdateSeedMessage.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/network/messages/server/colony/building/fields/FarmFieldUpdateSeedMessage.java) и окно поля [WindowField.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/client/gui/containers/WindowField.java) (`setSeed`, ~210);
- [BuildingFarmer.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/buildings/workerbuildings/BuildingFarmer.java): `getRequiredItemsAndAmount` (~127), `canEat` (~144), `FarmerFieldsModule.canAssignExtensionOverride` (~299), `CraftingModule.getAdditionalRecipesForDisplayPurposesOnly` (~379);
- выбор поля — [BuildingExtensionsModule.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/buildings/modules/BuildingExtensionsModule.java) (`getExtensionToWorkOn`, ~136).

Как это устроено в MineColonies:

- **Культуру задаёт игрок.** У каждого поля (пугала) одно семя `FarmField.seed`. Меняет его только окно поля: `WindowField.setSeed` отправляет `FarmFieldUpdateSeedMessage`. Поле без семени нельзя назначить фермеру (`canAssignExtensionOverride`).
- **Запросы колонии на выбор не влияют.** Других вызовов `setSeed`, кроме окна и чтения NBT, в коде нет. В `core/colony/requestsystem` нет ни упоминаний полей и фермера, ни резолвера «вырастить культуру».
- **Поле обрабатывается целиком, по стадиям:** вспахать (`FARMER_HOE`) → посадить семя поля (`FARMER_PLANT`) → собрать созревшее (`FARMER_HARVEST`). Клетки обходятся кольцами от пугала (`nextValidCell`). Поля фермера перебираются по очереди: сначала непроверенные, затем давно проверенные (`getExtensionToWorkOn`).
- **Семена.** Если семени поля нет в инвентаре, фермер идёт в хижину и создаёт запрос на стопку семян: `checkIfRequestForItemExistOrCreateAsync(seeds, 64, 1)`. Закрывает его склад, курьер или игрок. Хижина держит по стопке семени каждого поля (`getRequiredItemsAndAmount`). Семена полей и пшеницу фермер не ест (`canEat`).
- **Сдача и удобрения.** Урожай сдаётся после 64 действий (`MAX_BLOCKS_MINED`) или в конце прохода поля. Компост и костная мука доращивают незрелые культуры (`findHarvestableSurface`).
- «Рецепты» фермера из таблиц добычи культур (`getAdditionalRecipesForDisplayPurposesOnly`) нужны только для показа в JEI.

Что взяли:

- Сажается определённая культура, а не первое семя из инвентаря. У нас это культура заказа, а без него — та же культура, что собрана на этой грядке.
- Фермер держит запас семян (у нас прежние 16 каждого вида).

Что сделали иначе и почему:

- **Культуру выбирает план поселения** через заказы `FARMER`, а не игрок. Цель волны 4 — сажать то, что нужно поселению. Полей с пугалом и интерфейса у нас нет.
- **Решение принимается на каждой освободившейся грядке.** Поле перестраивается под спрос постепенно, созревшее не срезается раньше времени.
- **Поле не переключается целиком.** Растущие культуры и груз в руках засчитываются заказу. Новых грядок под культуру сажается не больше, чем не хватает до количества заказа. Без заказов на месте собранного сажается та же культура — как у поля с постоянным семенем.
- **За семенами фермер не ходит и запросов на них не создаёт.** Наши запросы пересчитываются из остатков, а семена — продукция самого фермера (`ProducerCatalog`), поэтому план не просит их у игрока. Нехватка семян видна в этапе работы: «нет семян для заказа …». Забор семян со склада — предложение на будущее ([ограничения A21](VILLAGE_CORE_RUNTIME_REPORT.md#фермер-по-заказам-работ-a21)).
- **Удобрений нет:** костной муки поселение пока не добывает.

Код MineColonies (GPL-3.0) не копировался.

## Лесоруб: выбор породы — 2026-12-08

Изучен MineColonies `version/main`, коммит `d31c34dce1a7d7397db862f407ac0ac6681cc99d`: [EntityAIWorkLumberjack.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/entity/ai/workers/production/EntityAIWorkLumberjack.java) (`decide`, `findTrees`, `findTree`, `setNewTree`, `plantSapling`, `isCorrectSapling`, константы `SEARCH_RANGE`, `MAX_BLOCKS_MINED`, `WAIT_BEFORE_SEARCH`), [BuildingLumberjack.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/buildings/workerbuildings/BuildingLumberjack.java) (настройки `REPLANT`, `RESTRICT`, `DEFOLIATE`, `getRequiredItemsAndAmount`), модуль `ITEMLIST_SAPLING` в [BuildingModules.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/buildings/modules/BuildingModules.java), [PathJobFindTree.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/entity/pathfinding/pathjobs/PathJobFindTree.java) и [Tree.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/entity/ai/workers/util/Tree.java) (`checkTree`, `supposedToCut`, `calcSapling`, `getSaplingsForLeaf`).

Как это устроено в MineColonies:

- Породы задаёт игрок в хижине: `ITEMLIST_SAPLING` — список саженцев, деревья которых рубить **нельзя** (в коде `excludedTrees`, `treesToNotCut`). Дерево ищет путевая задача `PathJobFindTree` от жителя с эвристикой к хижине или к центру области `RESTRICT`. Дерево подходит, если саженец его листвы не исключён (`Tree.supposedToCut`). Порода определяется по листве через кэш «листва → саженец». Комментарий в коде признаёт: порода, которую колония встретила впервые, рубится без учёта настроек, пока её саженец не попал в кэш.
- В изученных файлах выбор дерева не зависит от запросов колонии. `hasWorkToDo()` всегда `true`. В `decide()` и `findTrees()` лесоруб сначала выполняет задания изготовления (он ещё и ремесленник), а без них рубит любое разрешённое дерево. Если исключены все породы, он только изготавливает. Поиск `Lumberjack` в `core/colony/requestsystem` ничего не нашёл: связи запросов брёвен с рубкой там нет.
- Радиус поиска 50 блоков. Если дерева нет, радиус растёт на 5 до 150, затем ожидание 400 тиков. Сдача — после 32 действий (`MAX_BLOCKS_MINED`, «полстопки»).
- Пересадка: саженец дерева вычисляется из drops листвы. `getSaplingsForLeaf` до 99 раз бросает лут с деревянным топором и удачей 100, для мангровых деревьев сразу берётся пропагула. Сажается только этот саженец (`isCorrectSapling`), за недостающим лесоруб идёт в хижину. Хижина держит до стопки каждого разрешённого саженца (`getRequiredItemsAndAmount`).

Что взяли:

- Фильтр породы проверяется при поиске, до рубки, а не после.
- Цель «сажать саженец своей породы». В AUL Colonies прежний код сажал первый подходящий саженец из инвентаря; теперь он предпочитает саженец породы срубленного бревна.

Что сделали иначе и почему:

- Породу выбирает план поселения через заказы `LUMBERJACK`, а не список игрока. Цель волны 3 — рубить то, что нужно поселению. Ручного списка пород и области рубки нет, потому что нет интерфейса хижины.
- Порода определяется по предмету нижнего бревна, через `ItemSpec` заказа: точный ID, тег или `@wood`. Заказы — на брёвна, а бревно однозначно даёт свой предмет без вероятностного лута. Поэтому не нужен кэш и не бывает первой «неопознанной» породы.
- Саженец для пересадки выводится из имени бревна: `<порода>_log` → `<порода>_sapling` или `_propagule`. Это детерминированно, лут не бросается. Если такого саженца нет, остаётся прежнее поведение — первый подходящий. За саженцем лесоруб не ходит: склада саженцев у нас нет.
- Радиус 20 и пауза поиска 60 тиков не менялись. Простой без подходящих деревьев виден в этапе работы с причиной.
- Сдача: у MineColonies порог — число действий. У нас прежний порог 48 брёвен, плюс досрочная сдача, когда груза хватает на заказ: план видит только склад.

Код MineColonies (GPL-3.0) не копировался.
## Суточная статистика колонии — 2026-12-08

Изучен MineColonies `version/main`, коммит `d31c34dce1a7d7397db862f407ac0ac6681cc99d`: [StatisticsManager.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/managers/StatisticsManager.java) (`incrementBy`, `getStatsInPeriod`, `writeToNBT`/`readFromNBT`, `clear`), [IStatisticsManager.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/api/colony/managers/interfaces/IStatisticsManager.java), счётчик дней в [Colony.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/Colony.java) (`checkDayTime`, `getDay`), вызовы `increment`/`incrementBy` в работах ([EntityAIWorkLumberjack.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/entity/ai/workers/production/EntityAIWorkLumberjack.java) — `TREE_CUT`, [EntityAIWorkDeliveryman.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/entity/ai/workers/service/EntityAIWorkDeliveryman.java) — `ITEMS_DELIVERED`), [StatsUtil.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/api/util/StatsUtil.java), окно ратуши [WindowStatsPage.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/client/gui/townhall/WindowStatsPage.java) и [CommandColonyResetStats.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/commands/colonycommands/CommandColonyResetStats.java).

Как это устроено в MineColonies:

- Статистика колонии — карта «ID события → (номер дня → количество)» (`Map<String, Int2IntLinkedOpenHashMap>`). Номер дня — собственный счётчик колонии: растёт на переходе ночь → день (`checkDayTime`) и хранится в NBT колонии.
- Вызов — одна строка в месте события: `getStatisticsManager().incrementBy(ID, qty, colony.getDay())`.
- Размер истории не ограничен: дни копятся с основания колонии, очищает их только команда `resetStats` (`clear`). Окно ратуши показывает «вчера», «неделю», «100 дней» (`getStatsInPeriod`) и «всё время» (`getStatTotal`).
- В NBT пишется список `{id, stat: [{time, quantity}]}` в порядке обхода `HashMap`, то есть недетерминированно. Счётчики — `int` без защиты от переполнения. Статистика зданий (`StatsUtil.trackStatByName`) строит ключ `событие;отображаемое имя` из `getHoverName()`, поэтому переименованный предмет даёт отдельный ключ.

Что взято: счётчики по номеру дня, запрос итога за период и однострочные вызовы в месте события (`EconomyStatistics.delivered`/`withdrawn` в доставке и заборе).

Что сделано иначе и почему:

- История ограничена 7 днями (`EconomyStatistics.DAYS`). Файл переписывается целиком при автосохранении, а неограниченная история растёт вечно.
- Номер дня — `gameTime / 24000` (требование волны 3). Он общий для всех поселений и измерений, отдельный счётчик дней поселения не нужен. Цена: граница дня не совпадает с рассветом, если игроки спят или меняют время.
- Ключи — ID профессии и namespaced ID предмета, а не отображаемые имена: не зависят от языка сервера и переименования.
- Детерминированный порядок записи, `long` с насыщением и строгая проверка при чтении (защитный режим вместо молчаливой подстановки).
- Синхронизации с клиентом нет: команда читает данные на сервере.

Код MineColonies не копировался (GPL-3.0, у нас MIT).
## План запросов: разрешение, изготовление, отмена — 2026-12-08

Изучен MineColonies `version/main`, коммит [`d31c34d`](https://github.com/ldtteam/minecolonies/tree/d31c34dce1a7d7397db862f407ac0ac6681cc99d), только `src/main/java`:

- [RequestHandler](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/requestsystem/management/handlers/RequestHandler.java): `assignRequestDefault` (~стр. 123), `onRequestOverruled` (~405), `onRequestCancelled` (~439), `onChildRequestCancelled` (~461), `onRequestCancelledDirectly` (~471), `processDirectCancellationOf` (~492);
- [AbstractWarehouseRequestResolver](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/requestsystem/resolvers/core/AbstractWarehouseRequestResolver.java): `canResolveRequest`, `attemptResolveRequest`;
- [PublicWorkerCraftingRequestResolver](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/requestsystem/resolvers/PublicWorkerCraftingRequestResolver.java) и его база [AbstractCraftingRequestResolver](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/requestsystem/resolvers/core/AbstractCraftingRequestResolver.java): `createsCraftingCycle` (~208–251), `createRequestsForRecipe` (~315);
- [StandardPlayerRequestResolver](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/requestsystem/resolvers/StandardPlayerRequestResolver.java): `getPriority` (~151);
- [Stack](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/api/colony/requestsystem/requestable/Stack.java), [MinimumStack](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/api/colony/requestsystem/requestable/MinimumStack.java) и [MinimumStockModule](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/buildings/modules/MinimumStockModule.java) (`onColonyTick`, ~108).

Как устроено в MineColonies:

- **Выбор исполнителя.** Резолверы сортируются по приоритету: здание 200, склад 150, изготовление 125, повтор 50, игрок 0. При равном приоритете выбирается лучший по `getSuitabilityMetric`. Если позже находится лучший резолвер, дочерние запросы предыдущего отменяются.
- **Изготовление.** Число изготовлений — `ceil(количество / выход рецепта)`. Изготовления делятся на партии, которые помещаются в инвентарь работника. На каждый вход создаётся дочерний `Stack` на «вход × изготовления». Цикл ищется проходом по предкам, до 20 уровней (`MAX_CRAFTING_CYCLE_DEPTH`); предметы сравниваются без учёта количества.
- **Склад.** Резолвер считает то, что лежит на стеллажах, без резервов. Два запроса могут посчитать одни и те же предметы; разводит их только метрика (расстояние и очередь склада).
- **Отмена.** Отмена корня рекурсивно отменяет дочерние запросы (`onRequestCancelledDirectly`), вызывает обработчики резолверов и удаляет запрос. Отмена дочернего запроса сбрасывает доставки родителя, отменяет всех его детей и переназначает родителя. Уже доставленные предметы не возвращаются.
- **Игрок.** Резолвер игрока (приоритет 0) принимает всё. Предмет, положенный на стеллаж, переназначает подходящие запросы мимо игрока.
- **Минимальный запас.** `MinimumStack` — запрос «держать N на складе». `MinimumStockModule` открывает запрос на недостачу и отменяет его, когда недостачи нет.

Что взято (только идеи):

- Порядок источников: склад → изготовление → добыча → игрок. Он повторяет порядок приоритетов резолверов.
- Число изготовлений `ceil(нужно / выход)` и дочерний запрос «вход × изготовления» на каждый вход.
- Защита от циклов и предел глубины.
- Норма запаса как аналог `MinimumStack`: она даёт запрос только на недостачу и пропадает, когда недостачи нет.

Что сделано иначе и почему:

- **Нет токенов, 13 состояний и сохранения запросов.** План пересчитывается раз в 100 тиков по фактическим остаткам. Личность запроса — детерминированный ID из владельца и ключа предмета.
- **Каскадная отмена не нужна.** Если исчез родитель (стройка завершена или отменена), при следующем пересчёте не появляются ни его дочерние запросы, ни его заказы: публикация `plan` заменяет весь список. Явно снимать нужно только работу, уже взятую работником (резервы `task:*`). Это делает владелец задачи: `BuildSite.close` снимает `task:build:<id>`, ремесленник A17 — `task:craft:<заказ>`.
- **Общий остаток.** Проход вычитает уже выделенное, поэтому один предмет не засчитывается двум запросам. У склада MineColonies такое возможно.
- **Циклы.** Вместо прохода по предкам до 20 уровней — множество предметов цепочки и глубина ≤ 3. Добавлено своё правило, которого у MineColonies нет: обратимые рецепты (блок хранения ↔ предметы, перекраска) применяются только при входах на складе. Причина — ванильная книга рецептов подключается целиком, а ремесленнику MineColonies рецепты задаёт игрок.
- **Не взяты:** метрика пригодности (склад у поселения один); резолвер повтора (каждый пересчёт и есть повтор); `minCount` частичной выдачи; деление на партии по инвентарю — это дело ремесленника (A17). Заказ изготовления публикуется только на изготовления, входы которых уже есть на складе (`ready`).

Код MineColonies не копировался: у них GPL-3.0, у AUL Colonies — MIT.
## Назначение жителей на работу — 2026-12-08

Изучен MineColonies `version/main`, коммит `d31c34dce1a7d7397db862f407ac0ac6681cc99d`:

- [CitizenManager.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/managers/CitizenManager.java) — `getJoblessCitizen`;
- [WorkerBuildingModule.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/buildings/modules/WorkerBuildingModule.java) — `onColonyTick`, `assignCitizen`, `getModuleMax`;
- [AbstractAssignedCitizenModule.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/buildings/modules/AbstractAssignedCitizenModule.java) — `isFull`, `assignCitizen`, `removeCitizen`, режим найма модуля;
- [BuildingUtils.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/util/BuildingUtils.java) — `canAutoHire`; [HiringMode.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/api/colony/buildings/HiringMode.java);
- [Colony.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/Colony.java) — `worldTickSlow`, раз в `MAX_TICKRATE` = 500 тиков;
- [AbstractJob.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/jobs/AbstractJob.java) — `onRemoval`; [AbstractEntityAIBasic.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/entity/ai/workers/AbstractEntityAIBasic.java) — `dumpInventory`.

Как это устроено в MineColonies:

- Работа привязана к зданию. Ёмкость рабочего модуля — `getModuleMax()`, обычно по уровню здания.
- Автонайм идёт раз в 500 тиков: `Colony.worldTickSlow` → здания → `WorkerBuildingModule.onColonyTick`. Неполный модуль, которому разрешён автонайм, берёт `CitizenManager.getJoblessCitizen()` и нанимает его. Автонайм разрешён `BuildingUtils.canAutoHire`: режим здания `DEFAULT` при включённой настройке ратуши `autohiring` или режим `AUTO`, и профессия разрешена. `getJoblessCitizen()` возвращает первого жителя без рабочего здания и не ребёнка в порядке обхода `HashMap` жителей. За проход модуль нанимает одного жителя.
- Приоритета между зданиями нет: безработного получает здание, которое раньше в порядке обхода карты зданий.
- При нехватке жителей ничего не перераспределяется: нанимаются только безработные. Работник остаётся в здании, пока игрок его не уволит или здание не исчезнет. Режимы `MANUAL` и `LOCKED` отдают решение игроку на уровне здания.
- Снятие с работы (`AbstractJob.onRemoval`) очищает работу и связь со зданием, отменяет заявки жителя и перекладывает снаряжение в инвентарь. Предметы остаются у жителя, а новая работа сдаёт весь инвентарь в своё здание (`dumpInventory`).

Что взято:

- Периодический проход вместо реакции на каждое событие: у нас обход жителей раз в 40 тиков.
- Роли получают сначала безработные (`UNASSIGNED`). Ёмкость профессии — квота конфигурации, аналог `getModuleMax`.
- Ручное решение сильнее автоматики, как режимы `MANUAL` и `LOCKED`, но на уровне жителя: роль из команды закреплена тегом, `auto` возвращает жителя автоматике.

Что сделано иначе и почему:

- Порядок детерминирован: приоритет профессий, затем UUID, а не порядок `HashMap`. Поведение и тесты воспроизводимы.
- Есть спрос и приоритет профессий. Строитель нанимается только при нехватке кроватей или открытой стройке и раньше лесоруба и фермера. В MineColonies спрос задаёт игрок, когда строит здание.
- Ограниченное переназначение: если безработных нет, за проход переводится один работник профессии с избытком, и не чаще раза в 1200 тиков на поселение. В MineColonies автоматического переназначения нет. У нас без него поселение, где все жители уже заняты лесом и полем, никогда не получило бы строителя.
- Работник без спроса не увольняется. Причина — инвентарь: у нас каждая работа сдаёт на склад только свой груз (`WarehouseDelivery` с фильтром), и груз прежней роли застрял бы у жителя. В MineColonies новая работа сдаёт всё.
- Зданий и режимов найма нет: закрепление хранится тегом сущности, квоты — в конфигурации.

Код MineColonies не копировался (GPL-3.0, у AUL Colonies — MIT).
## Ремесленник и рецепты (A17) — 2026-12-08

Изучен MineColonies `version/main`, коммит [`d31c34d`](https://github.com/ldtteam/minecolonies/tree/d31c34dce1a7d7397db862f407ac0ac6681cc99d). Снимок собран под Minecraft 1.20.1 и Forge 47 (`gradle.properties`), поэтому в нём NBT и `IItemHandler`, а не компоненты и `CraftingInput`. Файлы и методы:

- [AbstractCraftingRequestResolver](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/requestsystem/resolvers/core/AbstractCraftingRequestResolver.java), `createRequestsForRecipe`. Число изготовлений — `ceil(количество / выход рецепта)`. Запрос делится на партии, чтобы входы и результат поместились в инвентарь (`stacksNeeded`). `canResolveForBuilding` через `createsCraftingCycle` отсекает циклы изготовления по цепочке родительских запросов.
- [AbstractCraftingProductionResolver](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/requestsystem/resolvers/core/AbstractCraftingProductionResolver.java). Рецепт выбирается вызовом `getFirstFulfillableRecipe(…, count, true)`: первый рецепт здания, входы которого есть. На каждый недостающий вход создаётся запрос `Stack`, и курьеры везут входы в здание ремесленника.
- [PublicWorkerCraftingProductionResolver](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/requestsystem/resolvers/PublicWorkerCraftingProductionResolver.java): задача уходит наименее загруженному ремесленнику. [PrivateWorkerCraftingRequestResolver](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/requestsystem/resolvers/PrivateWorkerCraftingRequestResolver.java), `canBuildingCraftRecipe`: только рецепты без промежуточного блока, то есть без печи.
- [AbstractCraftingBuildingModule](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/buildings/modules/AbstractCraftingBuildingModule.java).
  - `getFirstRecipe` берёт первый рецепт в порядке, заданном игроком; есть ещё режим `MAX_STOCK`.
  - `reservedStacksExcluding` — резерв входов как учёт по очереди задач, а не блокировка.
- [RecipeStorage](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/api/crafting/RecipeStorage.java).
  - `cleanedInput`: входы без позиций в сетке, количества сложены.
  - `fullfillRecipeAndCopy` и `insertCraftedItems`: при изготовлении снимаются входы и добавляется результат, сохранённый заранее.
  - `secondaryOutputs`: остатки рецепта.
- [ContainerCrafting](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/api/inventory/container/ContainerCrafting.java): результат и `getRemainingItems` вычисляются ванильным рецептом один раз — когда игрок обучает здание рецепту.
- [RecipeCraftingType](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/api/crafting/RecipeCraftingType.java), `tryAddingVanillaRecipe`: при автоматическом наборе рецептов пропускаются `isSpecial()` и пустой результат.
- [AbstractJobCrafter](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/jobs/AbstractJobCrafter.java): очередь задач ремесленника.
- [AbstractEntityAICrafting](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/entity/ai/workers/crafting/AbstractEntityAICrafting.java).
  - Состояния: `IDLE` → `START_WORKING` → `QUERY_ITEMS`/`GET_RECIPE` → `CRAFT`.
  - Шаг изготовления — раз в `HIT_DELAY = 10` тиков, число ударов на изготовление зависит от навыка.
  - Перед изготовлением рецепт выбирается заново по наличию входов: `getFirstFulfillableRecipe(…, 1, false)`.

Что взято как идея:

- число изготовлений `ceil(нужно / выход)` и партии по вместимости инвентаря;
- если рецепт не задан — первый выполнимый рецепт; входы перепроверяются перед изготовлением;
- пропуск особых рецептов (`isSpecial`) и пустых результатов;
- остатки рецепта — отдельные выходы, которые уходят на склад;
- шаг изготовления раз в 10 тиков.

Что сделано иначе и почему:

- **Рецепт вызывается на каждом изготовлении.** Вход собирается в форме рецепта (`CraftingInput`), затем вызываются `matches`, `assemble` и `getRemainingItems`. В MineColonies результат запоминается при обучении и потом просто добавляется. Нам нужно, чтобы предметы не появлялись из воздуха и рецепты оставались честными после обновления data-паков.
- **Рецепты не обучаются игроком.** Книга строится из рецептов сервера. Пробное изготовление отсекает то, что нельзя честно планировать по ID предметов: `TransmuteRecipe`, результат с компонентами, ингредиенты Fabric с `requiresTesting`.
- **Позиции входов не выбрасываются.** Для формованного рецепта сохраняется сетка, а раскладка по клеткам — паросочетание по `Ingredient#test`.
- **Входы ремесленник забирает со склада сам**, курьера пока нет (волна 4). Резерв `task:craft:<id заказа>` в общем журнале — настоящая защита: забор ограничен `остаток − чужие резервы`, а не учётом для курьеров.
- **Нет «инструментов» и «вторичных выходов».** Ванильные рецепты верстака не возвращают вход остатком, а остатки приходят из самого рецепта.
- **Нет хижины, навыков, очередей по зданиям и токенов запросов.** Заказы — производные данные плана (A15). Захват и счёт изготовленного живут в памяти сессии.

Код MineColonies (GPL-3.0) не копировался. Как это используется у нас — [CRAFTING.md](CRAFTING.md).

## Сохранение резервов между перезапусками — 2026-12-07

Изучены [StandardRequestManager](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/colony/requestsystem/management/manager/StandardRequestManager.java) (`serializeNBT`/`deserializeNBT`, `executeDeserializationStepOrMarkForUpdate`, `updateIfRequired`, `reset`) и [UpdateHandler](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/colony/requestsystem/management/handlers/UpdateHandler.java) (`UPDATE_STEPS`, `getCurrentVersion`, `handleUpdate`) ветки `version/main`.

Как это устроено в MineColonies. Система запросов сохраняется целиком внутри данных колонии: номер версии, хранилища запросов и резолверов, назначения. Если какой-то ключ не читается, менеджер помечает себя к обновлению (`version = -1`). Если версия ниже текущей, `reset` пересоздаёт хранилища с нуля и прогоняет шаги `UpdateHandler` — на практике данные запросов теряются. После чтения удаляются запросы без назначенного резолвера.

Что взяли:

- Резервы хранятся вместе с остальными данными поселения, а не в отдельном файле.
- После загрузки — обязательная очистка и перепроверка. У нас это сверка с фактическими остатками.
- Версия формата и последовательные шаги обновления.

Что сделали иначе:

- Нет молчаливого сброса: ошибочные и будущие схемы переводят сохранения в защитный режим, исходный файл и копия не меняются (принято в проекте с первой схемы).
- Миграция 3→4 сохраняет все данные.
- Сохраняются только резервы задач. Резервы потребностей пересчитываются детерминированным планировщиком, поэтому не нужна сериализация резолверов и их назначений.
- ID — монотонный счётчик в файле, а не токены-UUID. Счётчик задаёт порядок создания и детерминированный порядок урезания.

Реализацию токенов (`StandardToken`) по ожидаемому пути найти не удалось: в `core/colony/requestsystem` нет каталога `token`, поэтому способ генерации токенов не подтверждён. Код MineColonies не копировался (GPL-3.0, у нас MIT).

## Строитель: порядок установки и материалы — 2026-12-07

Изучен MineColonies `version/main`, коммит `d31c34dce1a7d7397db862f407ac0ac6681cc99d`: [AbstractEntityAIStructure.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/entity/ai/workers/AbstractEntityAIStructure.java) (`loadStructure`, `structureStep`, `skipClearing`, `skipBuilding`, `pickUpMaterial`, `BUILD_BLOCK_DELAY`), [AbstractEntityAIStructureWithWorkOrder.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/entity/ai/workers/AbstractEntityAIStructureWithWorkOrder.java) (`requestMaterials`, `RequestStage`), [EntityAIStructureBuilder.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/entity/ai/workers/builder/EntityAIStructureBuilder.java) (`walkToConstructionSite`), [BuildingStructureHandler.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/entity/ai/workers/util/BuildingStructureHandler.java) и [AbstractBuildingStructureBuilder.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/buildings/AbstractBuildingStructureBuilder.java) (`setProgressPos`, `buildingRequiresCertainAmountOfItem`).

Что взято как идея:
- Этапы: расчистка, каркас и твёрдые блоки, затем «слабые» и декоративные блоки. У нас то же разделение уже задаёт `BuildOrder` (`CLEAR` → `STRUCTURE` → `DEPENDENT`).
- Ведомость материалов считается сухим проходом по чертежу, а при нехватке строитель ждёт и создаёт запрос, а не ставит блок бесплатно. У нас ведомость — `BuildProgress.remaining` по незавершённым клеткам, ожидание — пауза стройки с причиной и повторной проверкой раз в 100 тиков.
- Строитель работает с расстояния и не стоит в клетке, которую заполняет (`walkToConstructionSite` с дальностью 4). У нас точка стояния выбирается на кольце в двух блоках от площадки, дальность установки — 7 блоков.
- Темп ограничен задержкой на блок (`BUILD_BLOCK_DELAY = 15`, делится на навык). У нас фиксированно 1 блок за 4 тика.
- Снег и заменяемые блоки не расчищаются, поверх них строят (`skipClearing` с тегом `builderCanReplace`, добавлен в `d31c34d`). У нас заменяемые блоки в клетке с блоком перезаписываются установкой, а в воздушной клетке ломаются с drops; жидкость в воздушной клетке остаётся.
- Остаток: при сбросе инвентаря MineColonies оставляет строителю нужные стройке предметы и инструменты (`buildingRequiresCertainAmountOfItem`); куда уходит прочее, решает базовый класс, который не изучался. У нас строитель держит нужное стройке, а по завершении всё, кроме еды и семян ванильного жителя, относит на склад.

Что не перенесено: сохранение позиции прогресса (`TAG_PROGRESS_POS`, `TAG_PROGRESS_STAGE`) — наш прогресс каждый раз читается из мира, а схема сохранений в этой волне не меняется; система запросов с резолверами — у нас резерв задачи в общем журнале и запрос через `submitConstruction`; инструменты, навыки, исследования, сущности чертежа, ломание блоков с анимацией. Код MineColonies (GPL-3.0) не копировался.

## Выбор места для постройки — 2026-12-07

В MineColonies (ветка `version/main`) автоматический выбор места на местности есть у событий набегов, а не у построек жителей: место хижины выбирает игрок.

- [RaidManager.java](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/colony/events/raid/RaidManager.java), `calculateSpawnLocation` и `findSpawnPointInDirections`. Опорная точка — центр построек в загруженных чанках (`WorldUtil.isEntityBlockLoaded`). От неё идёт луч в случайном направлении на 500 блоков, затем до 8 попыток шагами по 16 блоков. Шаги останавливаются на первом незагруженном чанке. Точка отклоняется, если лежит ближе 35 + k·уровень блоков к любой постройке (`isValidSpawnPoint`) или в чужой колонии. Дальше идёт `BlockPosUtil.findAround` с ограниченным радиусом. Случайность не зафиксирована (`world.random`, `ColonyConstants.rand`).
- [ShipBasedRaiderUtils.java](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/colony/events/raid/pirateEvent/ShipBasedRaiderUtils.java) и [AbstractShipRaidEvent.java](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/colony/events/raid/AbstractShipRaidEvent.java). Контур корабля строится по размерам чертежа и смещению опорного блока. Не меньше 85 % поверхности под контуром должно быть жидкостью, над каждой клеткой нужно 5 свободных блоков, под точкой — 3 блока жидкости. Все проверки ограничены загруженными блоками (`WorldUtil.isBlockLoaded`).
- [DirectPlaceMessage.java](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/network/messages/server/DirectPlaceMessage.java). Проверяются только права игрока, расстояние, пустота целевого блока и тип хижины. Пересечения с другими постройками и границы колонии в этом сообщении не проверяются. Проверки инструмента строительства (build tool) не найдены по ожидаемому пути и не изучались.

Для AUL Colonies взяты принципы, а не реализация:

- работать только с загруженными чанками и не продолжать поиск за незагруженным;
- проверять контур чертежа по его размерам с учётом поворота;
- отклонять кандидатов по расстоянию до занятых объёмов.

В отличие от MineColonies, выбор у нас детерминирован: кольца от центра поселения, без случайности. Перебор ограничен бюджетами кандидатов, колонн и окончательных проверок. Отказы считаются по причинам для объяснения игроку. Пересечение проверяется по рамкам ванильных кусков деревни, складов и зарегистрированных контейнеров. Окончательная проверка — собственный `SiteCheck`. Код MineColonies (GPL-3.0) не копировался.

## Подписи жителей и смена языка клиента — 2026-12-07

В MineColonies подпись жителя рисует [RenderBipedCitizen.java](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/client/render/RenderBipedCitizen.java), ветка `version/main`, SHA на странице не указан. Метод `renderNameTag` передаёт ванильному пути имени готовый `Component` и поверх рисует значок статуса из данных жителя. Сущности-подписи (`TextDisplay`, стойки для брони) не используются, текст строится заново при каждом рендере. Поэтому кэша строк нет, и обработчик перезагрузки языка для подписей не нужен. В каталоге клиентского рендера нет `ResourceManagerReloadListener`, связанного с подписями. Поиск по всему репозиторию не выполнялся: для поиска кода на GitHub нужен вход.

Вывод для AUL Colonies: у мода нет собственного рендерера, тег роли — ванильный `TextDisplay`-пассажир. Ваниль кэширует уже переведённые и разбитые шрифтом строки (`Display.TextDisplay#clientDisplayCache`) и сбрасывает их только при новых данных сущности. Мы не переходим на собственный рендерер, а точечно исправляем клиент: mixin в секции `client` сбрасывает этот кэш после `LanguageManager#onResourceManagerReload`. Код MineColonies не переносился.

## Потребности и резервирование — 2026-12-07

Изучены [RequestState](https://github.com/ldtteam/minecolonies/blob/3438c06fc92947b28bbd2fda29f00e207b967a22/src/main/java/com/minecolonies/api/colony/requestsystem/request/RequestState.java), [IRequestResolver](https://github.com/ldtteam/minecolonies/blob/3438c06fc92947b28bbd2fda29f00e207b967a22/src/main/java/com/minecolonies/api/colony/requestsystem/resolver/IRequestResolver.java) (`getPriority`, `getSuitabilityMetric`, `canResolveRequest`), запросы [Food](https://github.com/ldtteam/minecolonies/blob/3438c06fc92947b28bbd2fda29f00e207b967a22/src/main/java/com/minecolonies/api/colony/requestsystem/requestable/Food.java)/[Stack](https://github.com/ldtteam/minecolonies/blob/3438c06fc92947b28bbd2fda29f00e207b967a22/src/main/java/com/minecolonies/api/colony/requestsystem/requestable/Stack.java)/[Burnable](https://github.com/ldtteam/minecolonies/blob/3438c06fc92947b28bbd2fda29f00e207b967a22/src/main/java/com/minecolonies/api/colony/requestsystem/requestable/Burnable.java) и [AbstractWarehouseRequestResolver](https://github.com/ldtteam/minecolonies/blob/3438c06fc92947b28bbd2fda29f00e207b967a22/src/main/java/com/minecolonies/core/colony/requestsystem/resolvers/core/AbstractWarehouseRequestResolver.java). Оттуда взяты идеи: запрос — это вид предмета, количество и минимум; исполнитель выбирается по приоритету; склад суммирует остатки всех складов колонии. Не перенесены 13 состояний жизненного цикла, токены, цепочки последующих запросов и резолверы-объекты: у нас один журнал резервов поверх фактических остатков и детерминированный планировщик. Код MineColonies не копировался.

## Удержание чанков колонии без игроков — 2026-12-07

В MineColonies ([Colony.java](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/colony/Colony.java), методы `updateChunkLoadTimer`, `checkChunkAndRegisterTicket`, `addLoadedChunk`) тикет `minecolonies:initial_chunkload` ([ColonyConstants.java](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/api/util/constant/ColonyConstants.java)) ставится радиусом 2 только на чанки, которые уже загрузились, и держится таймером `loadtime` (минуты, по умолчанию 20) после ухода управляющего игрока; ключи `forceloadcolony`, `colonyloadstrictness` в [ServerConfiguration.java](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/api/configuration/ServerConfiguration.java). Явного бюджета числа тикетов не найдено. AUL Colonies переняла идею «держать только уже загруженное» и добавила свой бюджет поселений/чанков; таймера пока нет. Код не копировался.

Перепроверено 2026-12-12 на `version/main` [`d31c34d`](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/colony/Colony.java): `updateState` даёт колонии ACTIVE/UNLOADED/INACTIVE по подписчикам и «важным» игрокам; таймер `forceLoadTimer` взводится только визитом управляющего и убывает втрое быстрее, когда важных игроков нет в сети. Значит, удержание MineColonies рассчитано на «игрок недавно был», а не на долгую работу пустого сервера; глобального бюджета, очереди между колониями и обработки паузы пустого сервера там нет. Для AUL Colonies из этого взято только «тикет лишь на уже существующие чанки» и снятие собственных тикетов по таймеру/состоянию. Политика `activation`, очередь по времени симуляции, проверка сохранённых чанков по NBT и отмена паузы — свои решения.

## Принадлежность складов и контейнеров — 2026-12-05

В [MineColonies BuildingWareHouse.java](https://github.com/ldtteam/minecolonies/blob/3438c06fc92947b28bbd2fda29f00e207b967a22/src/main/java/com/minecolonies/core/colony/buildings/workerbuildings/BuildingWareHouse.java) склад создаётся для конкретной колонии, а позиции контейнеров сверяются с перечнем здания. В AUL Colonies принадлежность определяется UUID из журнала складов. Следующий шаг учёта использует фактические позиции пар сундуков из геометрии склада и явную регистрацию дополнительных контейнеров.

## Проверка дерева перед рубкой — 2026-12-05

В [MineColonies Tree.java](https://github.com/ldtteam/minecolonies/blob/3438c06fc92947b28bbd2fda29f00e207b967a22/src/main/java/com/minecolonies/core/entity/ai/workers/util/Tree.java#L3186) проверка естественной листвы и поиск связанных брёвен выполняются отдельно. Поэтому признак естественного дерева проверяется независимо от разрешения на удаление всех найденных брёвен. В AUL Colonies добавлена собственная проверка связанных брёвен перед изменением блока, в том числе на соприкосновение с материалами построек из расширяемого тега. Определение тега сверено с [Fabric Wiki для 1.21.11](https://wiki.fabricmc.net/tutorial:tags).

## Застревание в пути и недостижимые цели — 2026-12-07

В [MineColonies PathingStuckHandler.java](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/entity/pathfinding/navigation/PathingStuckHandler.java) застревание определяется по отсутствию продвижения по узлам пути, а общий срок растёт с расстоянием до цели. Дальше идёт эскалация: пропуск узла, перерасчёт, отход в сторону, телепорт, лестницы и мосты из листвы, ломание блоков. Лесоруб из [EntityAIWorkLumberjack.java](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/entity/ai/workers/production/EntityAIWorkLumberjack.java) считает листву проходимой и срубает её на пути. Явного списка недостижимых деревьев в просмотренной части файла нет. Для AUL Colonies взята только идея признака «нет продвижения»: собственный `WalkProgress` прекращает переход, если житель не приблизился к цели на блок, после чего цель временно исключается. Телепорт, установка и ломание блоков не переносились: житель не меняет чужие блоки. Ванильная память `CANT_REACH_WALK_TARGET_SINCE` не подходит, потому что путь к твёрдой цели (бревно, сундук) никогда не достигает самого блока. Код MineColonies не копировался.

## Идентичность поселения и доступность — 2026-11-16

В том же закреплённом MineColonies `3438c06fc92947b28bbd2fda29f00e207b967a22` изучен
[ColonyManager.getClosestColony](https://github.com/ldtteam/minecolonies/blob/3438c06fc92947b28bbd2fda29f00e207b967a22/src/main/java/com/minecolonies/core/colony/ColonyManager.java#L481):
сначала связь чанка с колонией, затем ближайший центр в соответствующем измерении.
Для AUL Colonies применяется принцип переиспользования идентичности, но реализация другая:
чистый пространственный индекс, точный круг территории и стабильный tie-break по UUID.
Из MineColonies не переносится вызов getChunkAt: наш адаптер не должен создавать/подгружать отсутствующие чанки.
Их колонии и наша автоматическая регистрация ванильных деревень имеют разные критерии основания.
Обнаружение и обработка доступности реализованы независимо через Fabric Events и POI Minecraft.

Исходники используются для исследования подходов; перенос чужого кода/ресурсов в MIT-проект не выполнялся.
Каждая ссылка закрепляется на изученном коммите, потому что ветка `version/main` меняется.

## Сохранения и жизненный цикл — 2026-11-16

Изучен MineColonies, коммит `3438c06fc92947b28bbd2fda29f00e207b967a22`:
[ColonyManager.java](https://github.com/ldtteam/minecolonies/blob/3438c06fc92947b28bbd2fda29f00e207b967a22/src/main/java/com/minecolonies/core/colony/ColonyManager.java#L652).
В `onWorldLoad` организовано восстановление менеджера/поселений до дальнейшего использования,
а `onWorldUnload` вызывает сохранение резервных данных для существующих поселений.
Полезный принцип — связать восстановление и сохранение с жизненным циклом мира, а не с командами игрока.

Для AUL Colonies выбрана самостоятельная реализация: один SavedData-реестр overworld для всех измерений,
загрузка после готовности миров и до будущего обнаружения, контроль dirty в менеджере,
отказ от записи при повреждённом оригинале. Capability/event bus и резервный формат MineColonies не переносились.
Автоматическое восстановление из резервной копии пока не добавляется: первая схема не имеет старых форматов,
а ошибочный файл сохраняется для явного исправления. При появлении миграций нужна копия перед преобразованием.

API проверен по [Fabric Saved Data 1.21.11](https://docs.fabricmc.net/1.21.11/develop/saved-data)
и локальным сигнатурам/bytecode `DimensionDataStorage` Minecraft 1.21.11.
Стандартный `computeIfAbsent` может создать новый объект после ошибки чтения;
наш загрузчик сначала строго проверяет NBT и codec и только после успеха регистрирует SavedData через `set`.
Запись остаётся штатной через DimensionDataStorage. Сама загрузка снимает dirty, изменение реестра устанавливает его.

Корневая лицензия исследованного MineColonies — [GPL-3.0](https://github.com/ldtteam/minecolonies/blob/3438c06fc92947b28bbd2fda29f00e207b967a22/LICENSE).
Исследование не меняет лицензию AUL Colonies и не означает перенос его реализаций.

## Чертежи и порядок установки — 2026-12-07

Изучены [AbstractEntityAIStructure.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/entity/ai/workers/AbstractEntityAIStructure.java) и [BuildingProgressStage.java](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/entity/ai/workers/util/BuildingProgressStage.java): строитель идёт по этапам — расчистка итератором в обратном порядке, затем каркас и «твёрдые» блоки, вода, «слабо твёрдые», декор и сущности. В Structurize [BlockUtils.java](https://github.com/ldtteam/structurize/blob/3721f2fd77661c9e68f35c1aae6c8eea0b4a8fcb/src/main/java/com/ldtteam/structurize/util/BlockUtils.java) делит блоки на способные висеть в воздухе и зависимые, а [PlacementHandlers.java](https://github.com/ldtteam/structurize/blob/3721f2fd77661c9e68f35c1aae6c8eea0b4a8fcb/src/main/java/com/ldtteam/structurize/placement/handlers/placement/PlacementHandlers.java) требует предмет только за нижнюю половину двери и изножье кровати. В AUL Colonies взяты только идеи: три этапа `CLEAR` → `STRUCTURE` → `DEPENDENT`, расчистка сверху вниз и бесплатные вторые половины. Формат чертежа, классификация блоков и код написаны заново; повороты состояний делегированы ванильным `BlockState.rotate/mirror`. Код MineColonies/Structurize (GPL-3.0) не копировался.

### Лесоруб и постройки игрока (MineColonies)

В `src/main/java/com/minecolonies/core/entity/ai/workers/util/Tree.java` ([version/main](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/entity/ai/workers/util/Tree.java)) дерево определяется по листве. `hasEnoughLeavesAndIsSupposedToCut` требует минимум три непостоянных листа у основания, а `supposedToCut` и `checkTree` игнорируют `LeavesBlock.PERSISTENT`. Кроме того, брёвна внутри зданий колонии отсекает `addAndSearch` через `building.isInBuilding`, а `maxTreeSize` ограничивает размер ствола. Координаты брёвен, поставленных игроком, не учитываются. Поэтому столб из брёвен с естественной листвой вне зданий колонии MineColonies тоже примет за дерево. AUL Colonies дополнительно хранит такие координаты во вложении чанка Fabric (см. [отчёт](VILLAGE_CORE_RUNTIME_REPORT.md#защищённые-координаты-построек)). Код MineColonies не переносился.

## Регистрация контейнеров склада — 2026-12-07

В MineColonies ([AbstractBuildingContainer.java](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/colony/buildings/AbstractBuildingContainer.java)) контейнеры здания — простое множество позиций `containerList` с `addContainerPosition`/`removeContainerPosition`, сохраняемое списком BlockPos в NBT здания. Регистрация идёт через `registerBlockPosition` при установке блока в здании; явной проверки, что позиция уже принадлежит другой колонии, там не найдено. [BlockMinecoloniesRack.java](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/blocks/BlockMinecoloniesRack.java) связывает соседние стеллажи одной высоты в двойной и возвращает половину в одиночное состояние при исчезновении соседа; `onRemove` выбрасывает содержимое, но не снимает позицию — недоступность, по-видимому, обнаруживается при обращении. В [EventHandler.java](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/event/EventHandler.java) регистрации ванильных сундуков не найдено.

Применено в AUL Colonies (собственная реализация): реестр позиций с индексом «блок → контейнер», запрещающим второго владельца; двойной сундук хранится одной записью из двух соседних блоков одной высоты; разрушение игроком снимает блок сразу, остальные случаи — ленивой проверкой при каждом обращении, как у пар сгенерированных складов.

### Взросление жителей (R7, 2026-12-12)

В MineColonies [CitizenData](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/colony/CitizenData.java) передаёт признак детства сущности [EntityCitizen](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/entity/citizen/EntityCitizen.java), а [CitizenManager](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/colony/managers/CitizenManager.java) исключает детей при поиске свободных работников. В AUL Colonies достаточно ванильного возраста жителя. Ограничиваем прибавку нулём, чтобы не затронуть ожидание родителей, и сохраняем отбор взрослых для профессий. Код не переносился.

### Рабочие места R8

В MineColonies [WorkerBuildingModule](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/colony/buildings/modules/WorkerBuildingModule.java) проверяет занятость и повторное назначение, [BuildingFarmer](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/colony/buildings/workerbuildings/BuildingFarmer.java) связывает предел участков с уровнем здания. Для AUL Colonies используем вместимость как дополнительную границу квоты, уже существующие метки и фактическую площадь посевов. Исходники и ресурсы не переносились.

R10 (2026-12-12). В MineColonies каменотёс ([EntityAIQuarrier](https://github.com/ldtteam/minecolonies/blob/d31c34dce1a7d7397db862f407ac0ac6681cc99d/src/main/java/com/minecolonies/core/entity/ai/workers/production/EntityAIQuarrier.java)) работает от здания карьера, и рабочее место — это само здание. Отсюда идея «одно место на карьер». В AUL Colonies карьер — метка в мире без здания, поэтому места считаются по меткам, а новый карьер открывает план развития без стройки. Исходники не переносились.

### Дорожное покрытие и мосты

В [AbstractEntityAIStructure](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/entity/ai/workers/AbstractEntityAIStructure.java) изучено поэтапное размещение блоков с запросами материалов. Для узкой дороги AUL Colonies достаточно курсора, повторной проверки поверхности и выдачи партии через склад. Используем собственный A* и последовательное строительство от берега.

### Лекарь

В локальном байткоде 1.21.11 `Villager` после обновления торговли есть регенерация I на 200 тиков. Не заменяем действующий эффект. В [EntityAIWorkHealer](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/entity/ai/workers/service/EntityAIWorkHealer.java) выбор пациента учитывает здоровье и расположение. В собственной реализации ограничили помощь территорией и фактическим наличием золотого яблока. Моделируем лечебный эффект без поглощения урона.

### Алхимик (M6, 2026-12-12)

Изучены [EntityAIWorkAlchemist](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/entity/ai/workers/crafting/EntityAIWorkAlchemist.java) и [BuildingAlchemist](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/colony/buildings/workerbuildings/BuildingAlchemist.java) ветки `version/main` (коммит не сверялся). В MineColonies стойки регистрируются из блоков здания, а число одновременно используемых стоек растёт с навыком. Рабочий закладывает бутылки в клетки 0–2, затем ингредиент — только при топливе и без идущей варки. Огненный порошок запрашивается отдельно и докладывается в клетку топлива. Готовность: время варки вышло, ингредиент израсходован, в бутылочных клетках есть результат. Рецепты идут через общую систему рецептов колонии; бутылки рабочий сам не набирает.

Взято как идея: закладка «бутылки → ингредиент», готовность по пустой клетке ингредиента, порошок только в пустую клетку топлива, отказ от сломанной стойки. Отличия AUL Colonies: стойка — любая на территории (и ставится со склада у печи мастерской), рецепты проверяются по `PotionBrewing` сервера, бутылки алхимик наполняет у источника воды, а время варки не читается из стойки (поле закрыто) — его заменяют сверка зелий в бутылках и срок этапа. Ускорения варки навыком нет. Код не переносился.

### Животновод

В [EntityAIWorkChickenHerder](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/entity/ai/workers/production/herders/EntityAIWorkChickenHerder.java) специализация кур отделена от общего поведения животновода. Для трёх видов AUL Colonies использует единую задачу с выбором корма по типу сущности. Склад и движение остаются общими с другими профессиями.

### Шахтёр

В [EntityAIStructureMiner](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/entity/ai/workers/production/EntityAIStructureMiner.java) рассмотрены ограничение объёма выемки и отдельная выдача дополнительной руды. В AUL Colonies длина ограничена 24 блоками, добыча определяется исключительно реальными блоками на пути и инструментом. Прогресс читается по состоянию штольни.

**Спуск (J1, 2026-12-12).** В MineColonies место шахты не выбирается динамически. [BuildingMiner](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/colony/buildings/workerbuildings/BuildingMiner.java) берёт позицию лестницы и булыжника из тегов схематики здания. Направление задаёт разность этих позиций, глубину — уровень здания (`MINING_LEVELS`) и настройка `MAX_DEPTH`. Шахтёр спускается по вертикальному колодцу с лестницей (`advanceLadder`, состояния `MINER_MINING_SHAFT` и `MINER_BUILDING_SHAFT`). Следующий блок колодца берётся из мира: `getNextBlockInShaftToMine` проходит квадрат 7×7 на уровне последней лестницы. Хранится только управление уровнями и узлами. Жидкости у колодца заменяются блоком-заполнителем. AUL Colonies тоже читает прогресс из мира, но иначе выбирает место и спуск. Чистый `MinePlanner` выбирает вход на территории без здания. Спуск идёт по винтовой лестнице 3×3 без лестничных блоков и заполнителя: ванильный житель ходит по ступеням высотой в блок, а мир не меняется сверх выемки. Жидкость рядом останавливает спуск, а не засыпается. Код MineColonies не переносился.

**Галерея и ветки (J2, 2026-12-12).** В [EntityAIStructureMiner](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/entity/ai/workers/production/EntityAIStructureMiner.java) уровень шахты — сеть узлов, которые проходятся по схематикам туннелей и перекрёстков; жидкости у выемки заменяются блоком-заполнителем. AUL Colonies не хранит узлы: чистый `MinePlanner.Shaft.tunnels()` даёт фиксированную галерею с ветками через 4 блока (три блока породы между ветками, как при обычной ветвистой добыче), а прогресс читается по блокам. Жидкость не засыпается: туннель останавливается, если рядом с вырезаемым блоком вода или лава, поэтому мир не меняется сверх выемки и факелов. Код MineColonies не переносился.

## Кладовщик и вместимость

В [BuildingWareHouse.java](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/colony/buildings/workerbuildings/BuildingWareHouse.java) MineColonies проверка позиции контейнера, разрешение сортировки (`canSort`) и расширение стеллажей (`upgradeContainers`) разделены. В AUL Colonies адреса и доступ проверяет `WarehouseContainers`, ёмкость определяется ванильными ячейками, а кладовщик меняет только две стопки одного доступного контейнера. Порог 20% задан планом AUL Colonies. Код и ресурсы MineColonies не переносились.

## Рейсы курьера

В [JobDeliveryman](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/colony/jobs/JobDeliveryman.java) выбор учитывает приоритет и расстояние, ожидание повышает приоритет пропущенной заявки, а задачи с одинаковыми точками объединяются. В AUL Colonies рейс объединяет несколько видов материалов из одного сундука, между стройками учитывается время ожидания. Все перемещения проходят через собственные складские операции. Исходники и ресурсы не переносились.

## Ратуша (B3) — 2026-12-12

Изучены [BuildingTownHall.java](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/colony/buildings/workerbuildings/BuildingTownHall.java) и [RegisteredStructureManager.java](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/colony/managers/RegisteredStructureManager.java) (`version/main`). В MineColonies ратуша — обычная постройка (`AbstractBuilding`, схема `townhall`, до 5 уровней); её данные — журнал событий прав (`permissionEvents`, с пределом и вытеснением старых), настройки колонии (вселение детей, сообщения о входе, автонайм, автозаселение, лента стройки) и карты в инвентаре для окна. Менеджер построек держит ссылку `townHall` в поле: `addBuilding` запоминает только первую ратушу (комментарий «Limit 1 town hall»), `removeBuilding` её сбрасывает, при загрузке ссылка восстанавливается тем же `addBuilding`. Радиус притязаний на чанки растёт с уровнем ратуши (`getClaimRadius`). Как место сбора ратуша используется в `getRandomLeisureSite`: с уровня 3 она — одно из мест досуга, а в дождь — запасное место.

Применено в AUL Colonies (собственная реализация, код не переносился): одна ратуша на деревню — по метке здания, а не по сохранённому полю (`TownHall.built`), после рестарта ратуша находится по метке так же, как MineColonies восстанавливает ссылку из списка построек; место сбора в зале — основа для схода B5. Уровни ратуши, притязания на чанки и настройки колонии в ратуше не переносим: у AUL Colonies территория задаётся поселением, а настройки — командами и мэром.

## Бой жителей (M3) — 2026-12-12

**Ванильный мозг 1.21.11** (`javap` по JAR Loom с официальными маппингами):

- У `Villager.MEMORY_TYPES` нет `ATTACK_TARGET` и `ATTACK_COOLING_DOWN`, а `Brain#setMemory` молча игнорирует незарегистрированную память. Поэтому без регистрации цель жителю не записать. Память берётся из `Villager#brainProvider` → `Brain.provider(memories, sensors)`; мы дополняем первый аргумент (`@ModifyArg`). У обеих памятей нет кодека, и в NBT жителя они не попадают.
- Ванильные `MeleeAttack` и `Mob#doHurtTarget` читают атрибут `ATTACK_DAMAGE`, которого у жителя нет (`Villager.createAttributes`): `getAttributeValue` для отсутствующего атрибута бросает исключение. Поэтому урон считается по атрибутам самого меча (`ItemAttributeModifiers#compute(ATTACK_DAMAGE, …, MAINHAND)`), чарам (`EnchantmentHelper.modifyDamage`/`modifyKnockback`/`doPostAttackEffectsWithItemSource`) и с износом (`ItemStack#hurtAndBreak(int, ServerLevel, ServerPlayer, Consumer)` с `null` вместо игрока). `Mob#isWithinMeleeAttackRange` атрибутов не читает и годится для жителя.
- `ShowTradesToPlayer` пишет в `MAINHAND` показываемый товар и при остановке ставит пустой стек — меч в руке жителя был бы уничтожен. Меч остаётся в инвентаре.
- Паника — core-поведение `VillagerPanicTrigger`: `start` вызывается каждый тик, пока поведение не запущено, и при `HURT_BY` или `NEAREST_HOSTILE` стирает `WALK_TARGET`/`LOOK_TARGET` и включает `PANIC`; `tick` раз в 100 тиков зовёт `spawnGolemIfNeeded`. Для вооружённого жителя боевой роли перехватываются оба метода (HEAD, cancel); сначала проверяется память, потом роль.
- `Brain#tick`: сенсоры → запуск незапущенных поведений по возрастанию приоритета → тики запущенных по возрастанию приоритета. Прогулки и укрытия, которые пишут `WALK_TARGET` при запуске, работают только без цели ходьбы, а `MoveToTargetSink` читает её в фазе тиков. Поэтому поведение боя с приоритетом 0 в основном пакете пишет цель ходьбы в фазе тиков раньше `MoveToTargetSink`. Основной пакет работает в любой активности (`IDLE`, `WORK`, `REST`, `RAID`, `HIDE`).
- Образцы. У пиглина (`PiglinAi.initFightActivity`) отдельная активность `FIGHT` из `StopAttackingIfTargetInvalid`, `SetWalkTargetFromAttackTargetIfTargetOutOfReach` и `MeleeAttack`, а цель ставит `StartAttacking` из памяти сенсора. У железного голема — goal selector (`MeleeAttackGoal`, `NearestAttackableTargetGoal`) и атрибут урона. Расписание жителя не даёт добавить активность `FIGHT`, не меняя логику переключения активностей. Поэтому бой сделан одним поведением основного пакета с той же раскладкой «проверка цели → подход → удар с паузой-памятью», а выбор цели вынесен в работу роли.

**MineColonies** (ветка `version/main`, последний коммит в папке стражи — `b5acb952bf3c8f1c6e013873525a9791c4e76d9c`; лицензия GPL-3.0, код не переносился):

- Слои: [TargetAI](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/entity/ai/combat/TargetAI.java) ищет цели, [AttackMoveAI](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/entity/ai/combat/AttackMoveAI.java) двигается и атакует через переопределяемые `getAttackDistance`, `getAttackDelay`, `canAttack`, `doAttack` и `moveInAttackPosition`. Рыцарь [MeleeCombatAI](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/entity/ai/workers/guard/MeleeCombatAI.java) и лучник `RangeCombatAI` отличаются только этими методами. Состояния стражи (патруль, охрана, сопровождение, бегство, восстановление) — в [AbstractEntityAIGuard](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/entity/ai/workers/guard/AbstractEntityAIGuard.java). У нас то же разделение: `CombatStyle` соответствует `AttackMoveAI`, а `CombatWork` — состояниям стражи.
- Поиск цели раз в 80 тиков в радиусе 16 с проверкой видимости. Цель — монстры из списка колонии, враждебные игроки и стражи враждебных колоний; жители не цель. Таблица угрозы ([ThreatTable](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/api/entity/ai/combat/threat/ThreatTable.java)) держит несколько целей с гистерезисом смены. У нас поиск идёт раз в 20 тиков в радиусе 16 с видимостью, цель одна, первым идёт ударивший. Игроки не цель вовсе (требование M3), таблица угрозы — кандидат для M5/M7.
- Бегство при здоровье ниже 20% к своему зданию, затем регенерация до 75%. У нас бегство с 40% к колоколу (своих зданий у воинов нет), лечение настоящей едой до 90%, без эффекта регенерации из воздуха.
- Пауза рыцаря — 32 тика минус навык (не меньше 16). Урон — оружие плюс 3, плюс чары, плюс исследования, двойной при низком здоровье. У нас пауза зависит от скорости атаки меча (30 / скорость: 19 тиков для меча), урон — атрибуты меча и чары, без навыков: прокачка — M4.
- Преследование ограничено дистанцией от поста (охрана 10–30, патруль 80). У нас цель бросается в 8 блоках за краем территории.

## Лучник (M5) — 2026-12-12

**Ванильный скелет 1.21.11** (`javap -c` по JAR Loom с официальными маппингами): `AbstractSkeleton#performRangedAttack(LivingEntity, float)` берёт лук из руки (`ProjectileUtil.getWeaponHoldingHand`), стрелу — `getProjectile`, создаёт её через `ProjectileUtil.getMobArrow(mob, стрела, сила, лук)` (там же `setBaseDamageFromMob`), целится в `target.getY(1/3)` с поправкой `+ горизонталь × 0.2` на дугу и запускает `Projectile.spawnProjectileUsingShoot(стрела, level, предмет, dx, dy, dz, 1.6, 14 − сложность × 4)`, звук `SKELETON_SHOOT`. `RangedBowAttackGoal` держит дистанцию 15 блоков, натягивает лук 20 тиков и стреляет раз в 20–40 тиков. Стрела моба не подбирается (`pickup` разрешён только у игрока-владельца). Чары лука работают через оружие выстрела в конструкторе стрелы. У жителя нет руки с луком в смысле скелета (показ товаров перезаписывает `MAINHAND`), поэтому лук и стрелы берутся из инвентаря, а выстрел повторён теми же вызовами.

**MineColonies** (ветка `version/main`; лицензия GPL-3.0, код не переносился): лучник — [RangeCombatAI](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/entity/ai/workers/guard/RangeCombatAI.java), константы — [GuardConstants](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/api/util/constant/GuardConstants.java), выстрел — [CombatUtils](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/entity/ai/combat/CombatUtils.java).

- Дистанция атаки от 10 блоков растёт с уровнем здания и навыком до 24 (плюс разница высот и бонус охраны поста). У нас — фиксированные 15, как у скелета: прокачки пока нет.
- Отход: при квадрате дистанции меньше 7 — с шансом 1 из 3 уходит на половину дистанции атаки; при ≤ 4 — путь «прочь от точки» радиусом 7. Без стрейфа. У нас — отход ближе 5 блоков к случайной точке прочь от цели (`LandRandomPos.getPosAway`), тоже без стрейфа.
- Пауза — 60 тиков (40 у меткого стрелка), натяжение начинается за 40 тиков. У нас — 30 тиков без натяжения.
- Стрелы по умолчанию не тратятся; расход только с исследованием `ARCHER_USE_ARROWS` (+2 урона). У нас стрела тратится всегда: правило «без спавна из воздуха».
- Урон — `2 + ловкость/5 + чары + сила` с множителями; скорость стрелы `1.4 + дистанция/35`, разброс `15 / (навык + 1)`. У нас урон и скорость — ванильные (стрела от `getMobArrow`, скорость 1.6).
- Проверки линии огня по своим в `RangeCombatAI` нет (только видимость цели). У нас она есть: отрезок от глаз до цели с запасом 0.6 блока, жители, игроки и големы блокируют выстрел.

## Конница (M9) — 2026-12-12

**Ванильный «моб-всадник» 1.21.11** (`javap -c` по JAR Loom с официальными маппингами, `minecraft-merged-1.21.11-loom.mappings…layered+hash.2198`):

- `Mob#getControllingPassenger`: первый пассажир, если ИИ моба-транспорта включён (`!isNoAi()`), пассажир — `Mob` и `Entity#canControlVehicle()` (не в теге `minecraft:non_controlling_rider`: только слизень и магмовый куб). `AbstractHorse#getControllingPassenger` сначала отдаёт игрока, если лошадь осёдлана, иначе — то же правило `Mob`. Значит, житель в седле правит и осёдланной, и неосёдланной лошадью; игрок в седле главнее.
- `Mob#getNavigation` и `Mob#getMoveControl` возвращают навигацию и управление движением транспорта, которым моб правит (`getControlledVehicle()`), а `getLookControl` и `getJumpControl` — свои. Ванильный `MoveToTargetSink` мозга жителя семь раз зовёт `mob.getNavigation()` и ни разу не проверяет `isPassenger()`: путь строится навигацией лошади (её размер 1,4 блока, шаг, прыжок), а скорость — `MoveControl` лошади: `setSpeed(множитель × MOVEMENT_SPEED лошади)`. `Mob#setSpeed` пишет то же число в `zza`, а `LivingEntity#travel` умножает вход на скорость, поэтому пройденное за тик растёт примерно как квадрат скорости.
- `Mob#updateControlFlags`: у моба, которым правит другой моб, цели с флагами `MOVE`, `LOOK` и `JUMP` выключены — прогулка и паника лошади не мешают всаднику.
- `LivingEntity` (ветка `travel`): `travelRidden` — только для игрока-всадника; при всаднике-мобе лошадь движется обычным `travel` своего ИИ (`isEffectiveAi`). `AbstractHorse#isImmobile` — только смерть, поедание травы и вставание на дыбы.
- `PathNavigation`: число узлов поиска задаётся при создании по базовой `FOLLOW_RANGE` × 16 и обновляется только `updatePathfinderMaxVisitedNodes()`, а область поиска читает текущее значение атрибута. У лошади `FOLLOW_RANGE` 16 (у жителя 48), поэтому под всадником мы добавляем временный модификатор до 32 и зовём `updatePathfinderMaxVisitedNodes()`.
- `Mob#isWithinMeleeAttackRange` → `getAttackBoundingBox`: у пассажира область удара по горизонтали объединяется с транспортом, по вертикали — своя. Всадник бьёт пеших мобов с седла без правок.
- Образец — `SkeletonTrapGoal`: лошадь-скелет приручена (`setTamed`), но не осёдлана, скелет садится `startRiding(horse)`, а его цели (`RangedBowAttackGoal` с множителем 1.0) двигают лошадь через ту же навигацию. Своих правил езды у скелета нет.
- `SleepInBed` проверяет `isPassenger()`: житель в седле не ляжет спать, поэтому вечером всадник спешивается.
- Ванильный житель сам верхом не садится: в `Villager` и `VillagerGoalPackages` нет вызова `startRiding`. Игрок может посадить жителя в лодку или вагонетку, но править ими житель не может — это не `Mob`. Мозг всадника работает как обычно (`Entity#rideTick` → `tick`), поэтому любая цель ходьбы жителя ведёт лошадь.

**MineColonies** (ветка `version/main`; лицензия GPL-3.0, код не переносился; сводка по страницам GitHub, не построчное чтение): конница в MineColonies — своя сущность [CavalryHorseEntity](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/entity/other/cavalry/CavalryHorseEntity.java) (`extends Horse`). Ванильная лошадь превращается в неё (`createFromVanilla`): прирученность, хозяин и окрас переносятся, скорость и здоровье умножаются на 1,25. Движение ведёт навигация самой лошади (без дверей, калиток и лестниц; перед лестницей всадник спешивается), всадник лишь поворачивается по ней. Возврат в конюшню и прогулка — цели лошади (`ReturnToStableGoal`, `CavalryStrollGoal`). [ICitizenJobMount](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/entity/other/ICitizenJobMount.java) настраивает путь работы всадника. Сидение жителей — невидимая [SittingEntity](https://github.com/ldtteam/minecolonies/blob/version/main/src/main/java/com/minecolonies/core/entity/other/SittingEntity.java), на которую житель садится `startRiding`.

Применено в AUL Colonies (собственная реализация): своя сущность лошади нам не подходит — мод серверный, без клиентской части и новых типов сущностей, а лошади деревни (M8) остаются ванильными. Поэтому лошадью правит сам мозг жителя через ванильное управление «моб-всадник», а усиление скорости — пересчёт множителя цели ходьбы (`Cavalry.speed`), а не атрибуты лошади: лошадь, отпущенная из седла, остаётся обычной. Возврат в конюшню — «дом» лошади M8 и обход конюха, как у MineColonies — цель возврата.
