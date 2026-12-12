# Player Guide

Version 1.0. The mod runs on the server: no client mod is needed, connect with a vanilla client. Messages are shown in your client's language (Russian or English); item names are translated by the client itself.

This guide describes only what works in version 1.0. What is not done yet is listed in the [section at the end](#not-in-10-yet).

## 1. Finding a village

- The mod finds villages automatically from the bell, villagers and beds. By default a village needs at least two beds.
- A village territory is a circle around it (by default a 64-block radius from the centre).
- When you enter the territory, a line appears above the hotbar with the village name, its villager count and its main need, plus the hint "Sneak + right-click the bell — summary".
- Villagers work while the territory is loaded, that is, while you are nearby. Keeping a village loaded without players is a server setting and is off by default.

## 2. Bell summary

Sneak + right-click a bell inside a village territory to see its summary. Any player can do this. A plain click rings the bell, as in vanilla.

The summary shows:
- the village name, its villagers and beds;
- the village level and what is needed for the next one: hamlet → village (6 villagers and 1 mod house) → large village (12 villagers and 3 houses) → town (25 villagers and 6 houses). The level does not unlock anything yet;
- for a settlement with 30 or more adult villagers, its districts: "City, 2 districts: №1 — 17 adults, №2 — 15 adults". The settlement is split into districts of 15–25 villagers by clusters of beds and buildings; the split is recalculated only when a growth threshold is crossed. Each district has its own mayor and elections ([section 10](#10-mayor-elections)): the line "District mayors: №1 — …, №2 — …";
- yesterday's deliveries: the three largest deliveries to the warehouse;
- the current construction with progress or the reason it is paused;
- the road to a neighbouring village with its progress (or "repair" while a finished road is re-checked), and roads already finished;
- the mayor and its main decision;
- scouting: how many chunks around the scout has surveyed and the best site for a new settlement;
- up to five items the village needs from you;
- your reputation with this village.

## 3. Warehouse

A warehouse is an ordinary chest.

1. Rename the chest on an anvil to "Warehouse" or "Village storage". Case does not matter. The Russian names "Склад" and "Склад деревни" also work.
2. Place the chest inside the village territory.

The chest is registered as a village warehouse and you get a message with the village name. If it is not registered, the message says why: the chest belongs to someone else, it is inside a glass warehouse, the village already has the maximum number of warehouse chests, or the chest is at the edge of the territory. Barrels do not become warehouses.

An ordinary chest placed next to a single warehouse chest is registered as a pair.

When fewer than 20% of storage slots are empty, the village can assign a warehouse keeper. The keeper combines partial stacks of identical ordinary items within one chest and leaves named items alone.

For a distant construction site, a courier can place a chest near a corner. You can also place a chest named "Warehouse" within eight blocks of the edge. The village keeps the chest after construction.

If space is still low after housing and repairs, the village can build a small warehouse with four chests. The builder registers each chest as it is placed. If storage is full and construction is waiting for supplies, add a chest named "Warehouse".

Villagers take materials from the warehouse and put harvested goods back into it. Taking items out without permission is theft (see [reputation](#5-reputation)).

## 4. Warehouse market — trading with the village

Sneak + right-click an empty hand on a warehouse chest to open the ordinary vanilla trade window "Склад". It works without a client mod.

- **The village buys** what it needs: a quarter stack for 1 emerald (for example 16 glass, 4 pearls or 1 tool). The emeralds come from this same chest, and the items you hand over go into it.
- **The village sells surplus**: an eighth of a stack for 1 emerald. Only what lies in this chest and is not needed by the village itself is offered.
- The market handles ordinary items only: named, enchanted and damaged stacks are not traded. Up to 12 offers at a time.
- After every trade the offers are recalculated from the chest contents. If the chest is full, the item drops at the market.
- The village pays only with free emeralds: it does not spend emeralds held in player accounts or in reserves.

The bell summary shows where to sell what the village needs.

## 5. Reputation

Each village has its own reputation with you, from −100 to 100.

**Levels:**
- **outcast** — −50 or lower. The market will not sell to you, but it still buys from you;
- **village friend** — 20 or higher: for an emerald the village sells 1.5 times as many items;
- **honoured guest** — 50 or higher: twice as many items per emerald;
- in between are "suspicious" and "neutral".

**How it grows:**
- selling the village what it needs: +2 per trade;
- killing a hostile mob in the territory: +1;
- gifting the warehouse — items put into the chest beyond what you took: +1 per emerald of value at market prices;
- delivering for a village order ([section 6](#6-construction-work-and-pay)): +1 per emerald of value delivered (a quarter stack is one emerald, counted cumulatively per order) and +3 for a completed order.

**How it drops:**
- hitting a villager or an iron golem in the territory: −10. The first hit per in-game day is forgiven with a warning;
- killing a villager: −50; killing a golem: −30;
- theft from a warehouse: −2 per emerald of value;
- time without contribution: for 3 game days after the last gain your reputation holds, then it moves 1 point towards zero each day — both positive and negative. Any gain (a delivery, a trade, a gift, construction help, defence) restarts the count; a loss does not stop it. It decays while you are offline too.

**Theft.** When you close a warehouse chest, the game compares what disappeared from the chest and what appeared in your inventory. You get a warning and 30 seconds to return what you took, or an item of equal value. If you do not, it counts as theft. Village workers and other players who changed the same chest at the same time are not counted.

**Effects.** Villagers gossip: their vanilla trade prices change. At a strong negative, iron golems may attack you.

The line above the hotbar appears on every change; the current total is shown in the bell summary.

There is no entry ban (expulsion) in 1.0.

## 6. Construction work and pay

When a village has an open construction site (it is shown in the summary), you can help: place a block exactly as the blueprint shows in a site cell.

- The block is credited to you. Each cell is paid once per site.
- Your earnings accumulate with you. Pay them out at the market: sneak + right-click an empty hand on a warehouse chest. 16 blocks = 1 emerald, taken from that chest. If the chest has no emeralds, the debt remains.
- Every 16 blocks give +1 reputation.

**Village membership and orders.** Stand on a village's territory and join it: `/aul village join` (outcasts are refused; you can belong to one village at a time; leave with `/aul village leave`, which works anywhere your village's center is loaded). If the player mayor switched the village to "by application", `join` files an application: the mayor accepts or rejects it, and an accepted application lets you join with your next `join` (an application lasts 7 game days). A player expelled by the mayor or an operator may rejoin only by application for 7 days.

- `/aul village order` — your contribution and the order the village needs right now (from the same board villagers take work from).
- `/aul village order take` — take the order (up to 64 items). While it is yours, other players cannot take it.
- `/aul village order deliver` — stand within 6 blocks of a village warehouse chest: matching items (no names, enchantments or wear) move from your inventory into storage. The village takes no more than is left on the order and than it still needs: if villagers got there first, the rest stays with you.
- A delivery gives +1 reputation per emerald of value, a completed order another +3; deliveries show up in the village statistics as player contribution. `/aul village order` also shows your current reputation.
- `/aul village order drop` — give up. Without deliveries the order is released after 2 game days; leaving the village releases it too.
- A village member pays a tax (see [section 7](#7-account-house-and-tax)): order deliveries pay off tax debt at market prices; `/aul village order` shows the tax with its breakdown, the debt and the deadline.

## 7. Account, house and tax

**Account.** Emeralds you put into a warehouse chest are credited to your account in that village when the chest is closed. When you take emeralds out, your account is charged first; anything beyond the account counts as theft.

**Buying a house.** Stand inside a house built by the mod (such houses are marked when built) and type `/aul house buy`.
- The price is 8 emeralds per bed, charged from your account. You are recorded as the owner.
- The village does not sell a house to an outcast.
- `/aul house info` shows your accounts and houses.

**Tax.** A village has one tax per term (7 in-game days), and it depends on your property here and on the settlement's status:

tax = (base + beds of your bought houses) × status multiplier × mayor's rate, rounded up.

- The base is 1 emerald, for village members only. Each bed of a bought house adds 1.
- Status multiplier: hamlet ×1, village ×2, large village ×3, town ×4; +1 more if the settlement has become a city of districts, and +1 if it is a state capital (up to ×6).
- The mayor's rate is 50–200%: set by the player mayor or an operator, otherwise the resident mayor's rule — 100% plus 25% for each village need (short of food, no free beds, construction short of logs).
- Examples at a 100% rate: a member in a hamlet without a house — 1 emerald; a member in a village with a 2-bed house — (1 + 2) × 2 = 6; a member in a city of districts that is a capital, with two 2-bed houses — (1 + 4) × 6 = 30.

A village member pays for houses as part of the member tax — the tax is never taken twice. If you bought a house but are not a member, every 7 in-game days you are charged a house tax by the same formula without the base. It is taken from your account when you are online and the house and the village center are loaded.
- If there is not enough money, you get a warning.
- If the tax is still unpaid one in-game day after the warning, the house returns to the village. After a long absence of the owner, one day remains.

Beds in a bought house do not count as village beds: the village does not build new houses based on them and does not repair your house. Villagers may take a bed in a bought house.

**Member tax.** A village member (`/aul village join`) pays a tax every 7 in-game days by the formula above — with the base and the beds of their bought houses. Terms are shared by the whole village; a term's tax is assessed at its start and is due before the next term starts. A new member pays from the first full term.
- The player mayor (`/aul mayor tax <50..200>`, in percent) or an operator sets the rate; otherwise the resident mayor's rule applies.
- The tax is charged from your account automatically. No emeralds — deliver what the village needs (`/aul village order deliver`): deliveries pay off the debt at market prices (a quarter stack = 1 emerald).
- Unpaid at the end of the term — a warning; one in-game day later — reputation −10, and your bought houses return to the village (their debt is forgiven, the tax without houses remains); still in debt at the end of the next term — expulsion from the village (like expulsion by the mayor: order, vote and candidacy are withdrawn, for 7 days you may rejoin only by application).
- The tax is checked while you are online and the village center is loaded; missed terms do not pile up. Paid tax becomes the village's free emeralds, which the market uses to pay players.
- The tax with its breakdown (base, beds, status, rate), the debt and the deadline are shown by `/aul village order` and in the bell summary.

**Credit in goods.** A village member can borrow from the warehouse what the village does not need right now.
- `/aul village credit` — your debt and deadline, your limit and what you can take. Only free surplus beyond the village's norms and reservations can be borrowed (no emeralds, no items with durability).
- `/aul village credit take <item> <count>` — stand within 6 blocks of a warehouse chest holding the item: it moves into your inventory (up to 64 at a time). This is not theft.
- Limit in emeralds: 4 for neutral, 8 for a friend of the village, 16 for an honored guest, plus 2 per week of membership (up to +8). Suspects and outcasts get no credit. Value is counted at the market price: an eighth of a stack per emerald.
- Every 7 in-game days the debt for each item grows by 10% (at least 1). The term is 14 days from the first loan.
- `/aul village credit repay` — repay: first the same items from your inventory into nearby warehouse chests, then emeralds from your account, then emeralds from your inventory (one emerald covers an eighth of a stack).
- Overdue: −10 reputation (when you are online) and no new credit. Not repaid 14 days later — the village takes your bought house for the debt, or expels you if you have none; the debt then remains.

## 8. Zone banners

A banner renamed on an anvil and placed in the world inside a village territory defines a zone: a 17×17 square around the banner, the full height of the world.

- **"Не рубить"** (Russian for "Do not cut"), "Заповедник", "No cutting" or "Reserve": lumberjacks do not cut trees whose base is inside the zone. Quarries and buildings do not affect it. Farmers do not till fields there.
- **"Не строить"** (Russian for "Do not build"), "Поле", "No building" or "Field": choosing plots for buildings and the quarry avoid the zone. Repairs of houses inside a banner zone are not done.

The zone is not stored by the mod separately: it exists while the banner stands. A quarry already in progress continues even if a banner is placed next to it later.

## 9. Villagers and roles

The village assigns roles according to its needs; a player cannot pick a role. The role tag is shown above the villager.

| Role | What it does | What it needs |
| --- | --- | --- |
| Builder | builds houses, sawmills and workshops from blueprints using warehouse materials; repairs damaged houses; lays roads to neighbouring villages | a shovel for roads |
| Crafter | makes orders with the real crafting-table recipes | materials from the warehouse |
| Courier | feeds villagers bread, carrots, potatoes and beetroot while a bed is free | food in the warehouse |
| Smelter | smelts orders in an ordinary furnace in the territory (glass, charcoal and more) | a furnace in the territory |
| Lumberjack | cuts trees for log orders and delivers them to the warehouse | an axe; without one it cuts at half speed |
| Farmer | harvests crops, plants seeds, tills new plots by water | a hoe; without one it harvests and replants existing plots but does not till new ones |
| Quarryman | digs the quarry: stone, sand, gravel, clay, dirt (for road holes) | a pickaxe; without one it does not dig |
| Shepherd | shears sheep for wool orders | shears; without them it does not shear |
| Guard | places torches in dark spots of the territory and builds iron golems | torches and iron in the warehouse |
| Warrior | patrols the village by day (on horseback if the village has a saddled horse) and fights hostile mobs on the territory (zombies, skeletons, spiders, pillagers) with a sword; when wounded retreats to the bell and eats | a sword and armour in the warehouse (the crafter makes them from warehouse materials); food for healing |
| Archer | shoots hostile mobs on the territory with a bow from 5–15 blocks and holds fire when a villager, player or golem is in the line of fire; when wounded retreats to the bell and eats | a bow and arrows in the warehouse; flint and feathers for arrows; food for healing |
| Mage | in combat throws splash potions: healing and strength at village fighters, harming at enemies, healing at the undead; never throws harming near villagers, players or animals; without potions waits at the bell | splash potions of healing, harming or strength in the warehouse (brewed by the alchemist) |
| Merchant | carries surplus to a neighbouring village with emeralds (within 160 blocks, in loaded terrain) and brings emeralds back | — |
| Miner | digs a horizontal tunnel up to 24 blocks long in the direction named on a banner, or its own spiral staircase down to y 16 with a branching gallery at the bottom | a pickaxe capable of mining iron ore and torches |
| Healer | helps injured adult villagers | golden apples or healing potions from storage |
| Alchemist | brews healing, strength, fire resistance and regeneration potions, and splash healing, harming and strength potions for the mage, on a brewing stand and stores them | a brewing stand in the village or in storage (it gets placed next to a workshop furnace), a water source near the stand; glass bottles, nether wart, blaze powder and ingredients — the village asks for what is missing |
| Herder | breeds cows, chickens and pigs and collects regular eggs; with a stable, tames, saddles and breeds the village horses | manual assignment by an operator or a stable; wheat, wheat seeds or carrots; for horses, saddles and golden carrots or golden apples |
| Scout | walks the surroundings up to 224 blocks from the centre and records forest, sand, stone, water and flat ground; the best sites for a new settlement appear in the bell summary | a village of 6 or more villagers; walks only where the terrain is already loaded |
| Unassigned | a villager with no work yet | — |

To start a tunnel, place a banner named “Mine East”, “Mine West”, “Mine North” or “Mine South” at foot level in front of a wall. Choose a clear route. A miner can remove player structures made from natural stone. Remove the banner to stop digging. Without a banner, an assigned miner digs its own spiral staircase down on flat ground between the village core and its edge, then a gallery with side branches at the bottom, lit with torches from storage. A branch stops before water or lava.

A village with 8 or more adults builds a stable on its own. The herder claims and tames free horses on the territory, saddles them from storage and breeds up to 4 horses per stable. The village crafts saddles and golden carrots or asks the player for them. Village horses stay near the stable.

A “Field” banner by water lets farmers start new farmland with a hoe and seeds. Completed sawmills provide additional jobs for lumberjacks. By default, children in an active village grow up in about 10 minutes at 20 TPS.

**Warriors.** To get a warrior, put a sword in a warehouse chest: the village keeps one warrior per 8 adults (at least one) and two more during a raid, but no more than it has swords and no more than the `citizens.warriorsPerVillage` quota (2 by default). The warrior takes the best sword, fights only hostile mobs on the territory and never players, villagers, golems or animals. The sword wears out; healing needs food in the warehouse. The sword is not shown in hand — it stays in the villager's inventory. If the village has saddled horses (a stable and a herder), a warrior patrols and chases enemies on horseback by day and dismounts at the bell in the evening or when wounded; the horse walks back to the stable on its own.

**Warrior gear.** While the village has fewer warriors than it wants, it orders a sword from the crafter on its own, and armour for its warriors at the best tier the warehouse has material for: diamonds, iron (ingots or raw — the smelter smelts it), copper or leather. A warrior wears the best armour (leather → copper → chainmail → iron → diamond → netherite), and the tier shows in the tag: "[Warrior · iron]", or "[Warrior · iron 3/4]" for an incomplete set. Armour protects and wears out as it does for a player; when a warrior dies it drops in full. By day a warrior takes removed armour and a worse sword back to the warehouse, takes better gear from it, and repairs a worn piece with material from the warehouse (leather, an ingot, a diamond). The village does not make chainmail or netherite — put finished pieces in a warehouse chest and a warrior will take them. Armour is not shown on the villager — only the tier in the tag.

**Archers.** To get an archer, put a bow in a warehouse chest: the village keeps one archer per 8 adults (at least one) and one more during a raid, but no more than it has bows and no more than the `citizens.archersPerVillage` quota (2 by default). The archer takes the bow and 16 arrows, shoots only hostile mobs on the territory and holds fire when a villager, player or golem stands between it and the target. Every shot spends an arrow and wears the bow. While the village has bows, it keeps 16 arrows per bow in the warehouse and orders them from the crafter; villagers do not gather flint and feathers — put them in the warehouse.

**Mage.** A mage appears when the warehouse holds splash potions of healing, harming or strength. The alchemist brews them from regular potions and gunpowder (harming also needs a fermented spider eye); the village asks the player for gunpowder. You can also put splash potions into a warehouse chest yourself. The mage stays back from melee, heals wounded fighters, gives them strength and throws potions at enemies, but never throws harming where villagers, players or animals are close. Without potions the mage waits at the bell.

A homeless villager, or a surplus villager from an overcrowded village, moves on their own to a place with free beds and food.

**Child villages.** A large village with no free beds founds a child village: the site is taken from the scout's map first, a settler carries a warehouse chest and places it at the centre of the new settlement, one or two villagers follow, and the scout walks ahead and waits at the site. If the expedition fails (no warehouse within two in-game days, or the settler died), everyone returns home and the chest goes back to the warehouse. A bell cannot be crafted in survival, so the new settlement asks you for one: sell it at the settlement's warehouse market (Sneak + right-click an empty hand on the chest, [section 4](#4-warehouse-market--trading-with-the-village)) or put the bell into the warehouse chest. A free builder takes the bell and hangs it at the centre; after that the bell summary and the villagers' meeting point work.

## 10. Mayor elections

A village is run by a mayor: the mayor adjusts the village priorities (food, housing, logs) and explains the decisions in the bell summary. A term lasts 7 game days.

- **The election** is held at dawn on the first day of a new term. Every adult villager votes; the choice is deterministic, not random, and is the same after a restart.
- **Candidates:** the current mayor, up to three adult villagers with the best rating, and players who declared themselves with `/aul candidate`. You can declare at any time during the term if you have been a village member for at least 1 game day ([section 6](#6-construction-work-and-pay)) and your reputation with the village is 20 or higher ("friend of the village", [section 5](#5-reputation)).
- **Player voting** is open for one game day — the last day of the term, until dawn. Village members on its territory can vote: `/aul vote` without a name lists the candidates, `/aul vote <name>` casts a vote; voting again changes your vote. One vote per player, worth one villager's vote.
- **If a player wins**, they become the village mayor: the bell summary and `/aul village mayor` show their name. They set the village priorities themselves (see below), and the daily adjustments on top are still made by an NPC deputy, the villager who came second in the vote.
- **Player mayor powers** (no operator rights needed, only on the territory of your own village — you cannot govern another one): `/aul mayor` — what you can do; `/aul mayor priority` — the village priorities (food, logs, construction and others); `/aul mayor priority <category> <0..1000>` — set a priority (higher goes first); `/aul mayor priority reset` — back to the defaults; `/aul mayor plan` — the latest development plan decision; `/aul mayor members` — village members, applications and recently expelled players; `/aul mayor members mode open|application` — open admission or by application; `/aul mayor members accept|reject <player>` — accept or reject an application (a player who is online joins at once); `/aul mayor members exclude <player>` — expel a member (like leaving: their order, vote and candidacy are withdrawn); `/aul mayor tax` — the tax formula with the settlement status and the rate, members' tax and debts; `/aul mayor tax <50..200>` — the rate in percent (from the next term); `/aul mayor tax reset` — back to the resident mayor's rule. Electing a new mayor takes the powers away at once. A player mayor who leaves the village hands the office to the NPC deputy.
- **Recall.** Once per game day the mayor's approval is measured: the share of adult villagers with at least 2 of 3 indicators in order — enough food in the warehouse, a bed of their own, and an order queue that is not piling up with no player request waiting longer than 3 days. If approval stays below 30% for three days in a row, the mayor (villager or player) is recalled: voting opens the same day and an early election is held at the next dawn under the usual rules. A recalled mayor may win again, but without the tenure bonus. `/aul village mayor` shows the reason for the recall.
- **If the player mayor is away.** If the elected player has not been on the server for more than 3 in-game days, the resident deputy becomes the acting mayor: it decides for the village, and the priorities the player set stay in force. The bell summary and `/aul village mayor` show the acting mayor and how many days the mayor has been away. When the player comes back to the server, they govern the village again (`/aul mayor`), and players on the territory get a message. Presence is noted while the village territory is loaded or when the mayor uses `/aul mayor`.
- Players on the village territory get the election result in chat; the bell summary shows when the election is (including an early one) and whether voting is open.
- **Cities and districts.** In a settlement with 30 or more adults every district has its own election, mayor and deputy under the same rules. The district's villagers (by their bed) and village members standing in the district vote: `/aul vote` and `/aul candidate` apply to the district you stand in. A player has one vote and one candidacy per city — voting in another district withdraws the earlier vote. Approval and recall are measured over the district's villagers. Priorities and members are still shared by the city: the mayor of the bell district manages them (for another district's mayor `/aul mayor` replies that they are a district mayor). When districts are redrawn (the city grew or shrank), elections of the districts without the bell start over.
- **City council of mayors.** When there are enough beds and the city can start a new building — a small warehouse, a workshop with furnaces or a sawmill — the district mayors choose it by majority. Each mayor votes by character: the steward for the workshop, the builder for the sawmill, the cautious one for the warehouse, the trader for whatever comes first in the plan. A tie is decided by the mayor of the bell district. The votes and the outcome are shown (in Russian) by `/aul village plan` and `/aul mayor plan`. A player mayor's NPC deputy votes for them. A village has no council: buildings follow the plan order as before.
- **State and rais.** A daughter village joins its founder's state (a lone founder gets a state this way); settlements can also make an alliance. The bell summary shows the state, its rais (president), when the rais election is, and open rais transports. The state's mayors' council elects the rais every 28 in-game days: the candidates are the settlement mayors; an NPC mayor votes for the settlement with the best indicators (food, villagers' housing, mayor approval; the one its character cares about counts double), a player mayor votes themselves: `/aul state vote <village>` on any day of the term. The capital is the rais's settlement; a resident rais wears the "[Rais]" tag. Every 7 in-game days the rais balances the loaded settlements and tells merchants to carry surplus where it is short: the merchant takes goods from its own warehouse and delivers them to another settlement of the state for free. `/aul state` on a village's territory shows the settlements, their indicators, the rais election result and the transports.
- **Alliance.** Made by a side's head — a player rais or the player mayor of a lone village: `/aul state ally <village>` on your own village's territory (the other settlement within 256 blocks). If the other side has a player head, the alliance is made when they answer the same way (`/aul state ally <your village>`) within 7 days; an NPC head agrees if your reputation with the named village is at least 20. Two states merge into one.
- **Factions.** Every state and every lone village is a faction with its own color. The last line of a villager's tag is their faction's name in its color, so neighbours' villagers are easy to tell apart. The color is fixed at the first villager census and avoids the colors of already colored neighbours within 512 blocks; a daughter village and an alliance of two lone villages keep the founder's color and name. The bell summary names the faction and its color, and so does the line shown when you enter the territory (a lone village without its own name shows the village name in the faction color). Without its own name a faction is called after the state's capital or the village. The player rais of a state or the player mayor of a lone village can rename it: `/aul faction name <name>` on the village's territory (up to 24 characters; `/aul faction name` with no name restores the default). `/aul faction` shows the faction, its color and settlements.
- **Diplomacy.** Factions have relations: alliance, peace (the default), tension or hostility, and a score from −100 to 100. The score grows with merchant deals between factions (+2 per deal), gifts to the warehouse (+) and raid aid (+2 per enemy killed on a raided territory by a member player or fighter of another faction) and falls with theft (−), hits (−3), killing residents (−15) and golems (−10) and border violations (−2 when a faction member enters the territory of a faction in tension or hostility with theirs). A player's deeds count for their faction — the village they are a member of. Per day one cause changes the score by at most 10 (trade, gifts), 20 (raids), 30 (theft), 6 (borders); without events the score returns to zero by 1 a day. Effects: alliance — merchants a quarter cheaper, and half of the fighters go to help an ally in a raid (within 256 blocks; settlements of one state help each other the same way); tension — merchants one and a half times dearer; hostility — no trade or migration between the factions and no union into a state. The head decides: an NPC head once a day by the score (tension at −20 or lower, hostility at −50, alliance of two NPC heads from 50, alliance broken below 20, peace after hostility from −20); a player head (player rais of a state or player mayor of a lone village) on their village's territory: `/aul faction hostile <village>` (hostility at once, score −10), `/aul faction peace <village>` (breaks an alliance at once; peace after hostility needs consent), `/aul faction ally <village>` (alliance by consent). A player head on the other side agrees by answering in kind within 7 days, an NPC head if the score is at least 30 for an alliance and −30 for peace. `/aul faction relations` shows relations, the score, recent events and what would change the status; the bell summary shows alliances and hostility, the entry line your faction's relation to that village. There are no wars between factions yet.

## 11. Roads

When a village has enough beds and nothing to build, its builder lays a road to the nearest neighbouring village within 208 blocks (for example a child village or the neighbour its merchant visits), if there is no road between them yet.

- A road is a one-block-wide vanilla dirt path from the edge of the village territory to the edge of the neighbour's. The builder makes it with a real shovel from the warehouse: grass and dirt become path and the shovel wears out. Sand, gravel and stone are left as they are.
- The builder first looks for a dry route around cliffs, buildings, farmland and banner zones. If that fails, a bridge can cross open water at a cost of one cobblestone per block. During repairs, villages with at least 64 cobblestone in storage can pave paths using unreserved stock.
- A hole one block deep can be crossed when going around is longer: the builder fills it with a real block of dirt from the warehouse and turns it into path at once. Holes deeper than one block are avoided.
- Without a shovel the road waits: the village orders one from its crafter or asks you for one through the warehouse market. The road also waits at a hole when the warehouse has no dirt: the village asks its quarryman (from the quarry) or you (through the warehouse market) for dirt.
- The village re-checks a finished road every three game days (72,000 ticks; never more often than once per 24,000 ticks per road): if a tile turned back into grass or dirt, or you broke it, the builder makes it a path again. Tiles with your building, protected blocks or inside zone banners are skipped and the route is not changed; only loaded tiles are checked.
- Roads are laid only through loaded terrain: stay between the villages for the road to grow.
- Progress is shown in the bell summary: "Road to "Name" — 40%"; a finished road is shown as "done".

## 12. Explosion protection

Explosions do not damage a village's territory: creepers, TNT and TNT minecarts, ghast fireballs, wither skulls, end crystals, beds and respawn anchors neither break nor set fire to blocks there, knock down item frames and paintings, break armor stands or hurt villagers. An explosion outside the edge only breaks blocks outside; the border is the territory circle, block by block.

- Only a loaded village protects (its center is near players or kept loaded by the server). A distant unloaded village protects nothing.
- Players, other mobs and animals take explosion damage as usual; wind charges work as in vanilla.
- A server administrator can turn the protection off with the `protection.explosions` setting.

Mobs and fire do not damage a loaded village's territory either: endermen neither pick up nor place blocks, zombies and vindicators do not break doors, ravagers do not break leaves, the wither does not break blocks, and mobs (villagers included) do not trample farmland and crops. Lightning and blaze fireballs do not set blocks on fire, and fire neither spreads to buildings nor burns them: a fire already burning dies out on its own, and a fire outside does not cross the border.

- The mod does not change the vanilla `mobGriefing` game rule: outside villages everything is vanilla, and villager work (logging, building, tilling) goes on as before.
- Players trample farmland and set blocks on fire as usual; lava may ignite an adjacent block, but the fire does not spread further.
- A server administrator can turn this protection off with the `protection.mobGriefing` setting.

## 13. Town hall

The town hall is the largest public building of a village: a 13×7 hall with a stone plinth, a log frame, light walls, a tall spruce roof and a pediment over the door. Inside are an aisle to the lectern, benches along the walls and torches.

- The village orders the town hall itself when it has a mayor and at least 10 adult villagers, there are enough beds and nothing more urgent is waiting (repair, warehouse, workshop, sawmill, stable, road). One town hall per village, built as close to the centre as possible.
- **Villagers cannot make a lectern** (a bookshelf needs leather and paper). Until there is a free lectern in the warehouse, the town hall does not start: the village asks you for one lectern through the warehouse market, and the development plan (`/aul mayor plan` for a player mayor, `/aul village plan` for admins) says the town hall needs a lectern. The other materials (logs, planks, cobblestone, glass panes, torches) the village gathers and makes itself; the wood species follows its stock.
- Once built, the town hall replaces the bell as the mayor's residence (admins see it in `/aul village mayor`). The meeting place is the hall in front of the lectern.
- The town hall has no bell. If you hang one yourself, it belongs to this village and does not create a new one.
- **The "Village plans" book** lies on the town hall lectern. Right-click the lectern to read it; any player can, with no commands or operator rights: the development plan and its reason, villagers and tier, construction and roads, the mayor and the next election, what the village needs from you, the mayor's adjustments and priorities, requests and the work order board. The book is in your client's language (Russian for `ru_*`, English otherwise) and refreshes at most once a minute (1200 ticks), when opened. It cannot be taken from the lectern. If someone else's book is on the lectern, the plans book appears once it is removed.

**Villager assembly.** Once per in-game day, at a daytime moment of its own for each village, the adult villagers gather in the town hall (the mayor at the lectern, the rest in the hall in front of it), or at the bell if there is no town hall. An assembly lasts 30 to 60 seconds; then everyone goes back to work right where they stopped. A villager carrying goods to the warehouse or a construction site, busy at a furnace or crafting table, or away in another village finishes that first. If you stand on the village territory you get a message about the assembly, and once the villagers have gathered, the mayor announces the top item of the village plan — the same as the first line of the plans book. There are no assemblies at night, during a raid or while the village is unloaded.

## 14. Commands

For players:
- `/aul help` — command list;
- `/aul version` — mod version;
- `/aul house buy` and `/aul house info` — house and account (see [section 7](#7-account-house-and-tax));
- `/aul village join` and `/aul village leave` — join and leave a village; `/aul village order [take|deliver|drop]` — village orders (see [section 6](#6-construction-work-and-pay));
- `/aul village credit [take <item> <count>|repay]` — credit in goods from the warehouse (see [section 7](#7-account-house-and-tax));
- `/aul vote [name]` and `/aul candidate` — mayor elections (see [section 10](#10-mayor-elections));
- `/aul mayor [priority|plan|members|tax]` — the powers of an elected player mayor on their own village's territory (members — admitting and expelling players, tax — member tax);
- `/aul state [vote|ally <village>]` — the village's state, a player mayor's rais vote and alliances (see [section 10](#10-mayor-elections)).
- `/aul faction [name [name]]` — the village's faction, its color and name; renamed by the player rais or the player mayor of a lone village.
- `/aul faction relations` and `/aul faction ally|peace|hostile <village>` — faction relations and a player head's diplomacy.

The other `/aul` commands are for server administrators.

## Not in 1.0 yet

- Player mayor powers beyond priorities, the plan, admitting members and the tax rate.
- Expelling a player from a village (entry ban).
- Trading with a player through merchant caravans.
- Barrels as warehouses.
- New features unlocked by village level: the level is only displayed for now.
