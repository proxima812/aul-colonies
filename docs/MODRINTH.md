# Описание страницы на Modrinth (черновик)

Черновик текста для страницы мода, на английском. Не опубликован: публикация — отдельное решение. Источник фактов — [руководство игрока](PLAYER_GUIDE_EN.md) и [журнал 1.0](../CHANGELOG.md).

---

## AUL Colonies

**Vanilla villages come alive.** Villagers chop trees, farm, mine stone, shear sheep, craft with real recipes and build houses from materials in their village warehouse — and you can trade with them, earn your place in the village and buy a home of your own.

## Key features

- **Villages that run themselves.** Villages are found automatically by their bells, villagers and beds. Each village gets a name and a summary: population, needs, construction and level.
- **Real resources.** A chest renamed "Warehouse" on an anvil and placed in a village becomes its warehouse. Villagers take and store real items, use real tools (which wear out), and follow real crafting and smelting recipes.
- **Roles by demand.** Builders, crafters, couriers, smelters, lumberjacks, farmers, quarrymen, shepherds, guards and merchants are assigned where the village needs them. Each role has a colour tag over the villager's head.
- **Growth.** Houses are built from blueprints when beds run out, damaged houses are repaired, couriers feed villagers so the village grows, and homeless villagers move to places with free beds and food.
- **Roads.** Once a village has enough beds, its builder lays a dirt path to a neighbouring village with a real shovel, going around water, cliffs and buildings; a one-block hole is filled with real dirt from the warehouse. Finished roads are re-checked every three game days and worn tiles are made into path again. Progress is shown in the bell summary.
- **Trade and work with the village.** Shift + right-click an empty hand on a warehouse chest to trade with the village for emeralds. Help build a site and get paid. Build reputation with each village separately.
- **Mayor elections.** Every 7 game days villagers and players elect the village mayor. Stand with `/aul candidate` (reputation 20+), vote with `/aul vote <name>` on the last day of the term. A player who wins is the mayor and, without operator rights, sets the priorities of their own village with `/aul mayor priority`, reads its development plan with `/aul mayor plan` and admits or expels players with `/aul mayor members`; an NPC deputy's daily adjustments are added on top.
- **Homes for players.** Buy a house built by the mod with emeralds and keep it by paying the periodic tax.
- **Zone banners.** Name a banner "No cutting" or "No building" to protect an area from lumberjacks, quarries and new buildings.
- **Your language.** Messages are shown in the player's client language (Russian or English).

## Server-side

Server-side: players don't need to install anything. Install the mod on the server only; players connect with a vanilla client. Everything is shown with vanilla interfaces: the bell summary, the trade window, chat messages and the line above the hotbar.

## Requirements

- Minecraft 1.21.11
- Fabric Loader 0.20.1 or newer
- Fabric API 0.141.6+1.21.11 or newer
- Java 21 or newer

## Commands

- Players: `/aul house buy`, `/aul house info`, `/aul vote [name]`, `/aul candidate`, `/aul mayor [priority|plan|members]`, `/aul help`, `/aul version`.
- Server administrators: `/aul` (village, warehouse, blueprint and build management; see the [documentation](../README.md)).

## Not in 1.0

A player mayor's powers are limited to priorities and the plan. Child villages and roads are built only across loaded terrain; a child village asks the player for a bell (the warehouse market buys it) and a builder hangs it. Roads are one-block dirt paths without bridges over water or paving.

## About

AUL Colonies is an unofficial mod, not affiliated with Mojang or Microsoft. Authors: proxima812 and const_proxima. License: MIT.
