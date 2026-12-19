# NPC Market System

Minecraft 1.20.1 / Forge 47.4.29 / Java 17
CustomNPCs-Unofficial (Goodbird) 1.20.1 integration.

## Commands (operator permission required)

- `/시세 등록`: Look at a CustomNPCs trader NPC and register it. A sales copy is created two blocks beside the original.
- `/시세 변동 <최소%> <최대%>`: Set the random emerald-price range. Default is 80–120%.
- `/시세 변경`: Immediately reroll prices for registered traders. This does not move the next scheduled hourly update.
- `/시세 목록`: Show registered NPCs, their locations, ranges, and loaded copies' current trade prices.
- `/시세 해제`: Look at a registered original NPC to unregister it and remove its sales copy.

## Behavior

- The original NPC remains the template; the sales copy is refreshed from it during price updates so appearance, name, dialogue, and trade definitions follow the template.
- Only emerald payment stacks are randomized. Other payment items and the second payment slot are preserved.
- Price updates are synchronized to real-world clock-hour boundaries and shared by all players.
- The configured percentage is applied to each original emerald stack, rounded to the nearest whole item. A resulting stack is clamped to the item's maximum stack size.
- Registration and schedule settings are saved in the world's SavedData.

## Build

Run `gradle --no-daemon build` with Java 17. The output JAR is in `build/libs/`.

## Notes

This is an early integration build. Test on a backup world first. NPC cloning and trader updates depend on the exact CustomNPCs API in the installed Goodbird build. A successful compile does not replace an in-game test.
