# Bots

Player bots are real `Player`s driven by `content/bot/`. Each has a `Bot` holding a stack of
`BehaviourFrame`s; `BotManager` ticks the top frame, assigns an activity when the stack is empty,
and runs the root activity's `reactive` actions (eat, pray, retreat) every tick.

## Behaviours

- **Activity** (`*.bots.toml`, templates in `*.templates.toml`): what a bot does for a while. Has
  `requires` (re-checked on every pick), `setup` (resolved once by a `Resolver`), `actions` run in
  order, `reactive` run every tick, and `produces` (`item:`/`skill:`/`variable:`/`location:`).
- **Resolver** (`*.setups.toml` and `DynamicResolvers`): how to meet a `setup` condition - bank trips,
  shop runs, equipping. Pushed on top of the activity, popped when done.
- **Interruption** (`Interruption.kt`): something a player made the bot do - following, trading.
  Exclusive: holds the activity's reactives (except `survival` ones), extends rather than stacks,
  releases what it took over (`Takeover`) however it ends, and restarts the step underneath. See the
  invariants listed in its KDoc; every one of them was once a bug.
- **Selection** is a weight table (`data/bot/ai/activity_weights.toml`, keyed by archetype and
  skill) with a boredom clock, via `WeightedActivitySelector`. Blocked activities wear off after
  `bots.blockedMinutes`.

Actions live in `content/bot/behaviour/action/` and are parsed by `ActionParser`; conditions in
`condition/` by `Condition.parse`. Both are sealed, so a test fake is impossible; use mockk.

## Talking to bots

`BotChatReplies` hears nearby chat and asks a TypeSafe AI "Jev" model (yes/no + choice questions
only, quick-chat phrase replies only) what a message *means*: `ChatIntent` holds each question and
its threshold. What a bot then *does* is decided in code on the game thread (`BotOrders`): follow,
stop, do an activity, sell something, take a gift. A busy bot is told what it is doing, which
skill that trains (`you_are_training`) and where (`where_you_are`), and the "I'm training X" phrases
naming another skill are not offered to it. Numbers never reach the model - it cannot
count - so the bot's stock reaches it as names - and, only when a message names an item, what the bot
wears, carries and banks, as names too, and the last `bots.ai.chat.history` lines said near it
within `historySeconds` as `recent_conversation` - and prices/quantities are settled by `BotHoldings`,
`BotPrices` and `BotTradePolicy`. Stock is named to the model with the item table's `aka` names and
`data/bot/ai/item_aliases.toml` (what players ask for when they mean it: "rune essence" for pure
essence). An order is read in two steps - which *kind* (a skill, or a
skill-less task like the exchange trip) against "none of these", then which activity of that kind -
because over sixty look-alike activities the way out won by default. An order is acknowledged on being heard and worked out after; a
*purchase* is not - nothing is said until the second question settles which thing was meant, then
yes or no, because "yes" to something the bot does not sell is a lie.

`IntentEvalTest` replays a recording of the model's answers (`data/bot/ai/intent_eval*.toml`) and
fails when a question's wording or a case is not covered. After rewording or adding a case:
`BOT_AI_EVAL=record ./gradlew :game:test --tests "content.bot.ai.IntentEvalTest"`. The margins go
to `game/build/reports/bot-ai/intent-margins.txt`. `respond` has no measurable margin on purpose.

Chat needs an api key (`TYPESAFE_API_KEY` or `bots.ai.keyFile`) and `bots.ai.chat.enabled`;
without one everything else still runs.

## Trading and the exchange

A *resource* is anything an activity `produces` as an item (`BotResources`). Each archetype in
`archetypes.toml` names at most six of them under `sells` - one per offer slot - and that is all a
bot of that sort takes to the exchange; a sort with no list never goes. Bots with enough of theirs
banked run `sell_resources_at_grand_exchange`: notes out of the bank, `teleport` (no runes, all
take-off restrictions kept), the walk to the clerks, real offers at `bots.trade.markupPercent`
over guide. `BotSellResources` and `GrandExchange.offerSell/collect` are the shared path with the
interface. Player trades go through the real trade screen (`BotTradePlayer`), one click a tick, and a buyer
is offered only what the bot's sort sells; a gift the other way is not bounded but must be a better
tool, or gear the bot can wear that beats what it owns (`BotGear.worth`: attack bonuses for a weapon,
defence for the rest); gear is put on when the trade closes. Combat setups list a weapon tier with
`or_better = true` so a gifted upgrade is kept on. The bot sends the trade request itself in both
directions, again every 15 ticks until answered.

## Bot roles

Sorts made rather than rolled - essence miners, flax pickers - live in `data/bot/roles.toml`
(`BotRoles`): where each appears, its skills (experience set too), worn kit, carried items and
variables (quest state). `bots.roles.<sort>.count` overrides a sort's `count`; `::role_bots <sort> [n]`
spawns more. `BotRole.prepare` sets `bot.archetype` before the manager sees the bot
(`WeightedActivitySelector.added` keeps a preset sort) and `bot.wanders = false`, so the manager's
fallback idles it rather than sending it anywhere. The sort is an archetype with `weight = 0`
(never rolled) whose weights name *activities* rather than skills (`ArchetypeWeights.weight`):
everything else 0. Essence: `varrock_essence_mining` (produces pure essence on this members world;
route `data/bot/rune_essence_mine.nav-edges.toml` bank → Aubury's Teleport, gated on the quest
variable → corridor nodes → an exit portal → `aubury_return`). Flax: `seers_flax_picking`
(`data/area/kandarin/seers_village/seers_village.bots.toml`; route in
`seers_village.nav-edges.toml`, bank area `seers_village_bank`; the runeless `teleport_camelot`
shortcut brings a bot back from the exchange). Banking is the ordinary full-inventory resolver.
`BotInteractObject` audits `bot_object retry`/`no_target` every tenth attempt (object, its tile,
the bot's tile), which is where to look when a bot "stands there".

Green dragon farmers: twelve roles (`green_dragons_<west|east>_<tier>_<row>`) with the flat levels
and cheap kit of a 2011 farm account and a `bank` of food, tablets or glories and spares; one
activity per row (`data/area/wilderness/green_dragons.bots.toml`, templates in
`data/bot/green_dragons.templates.toml`, `attack` bands so a row only qualifies for its own),
`npc … loot = "dragon_bones,green_dragonhide"` so the rest of the drop stays on the ground. West
rows bank at Edgeville and rub a glory to leave; east rows walk south to the level-20 band and
break a Varrock tablet. Routes in `data/bot/wilderness.nav-edges.toml`; the `teleport_edgeville_glory`
shortcut brings a glory bot home from the exchange. Wilderness teleport limits
(`wilderness.teleportLimit`, `.jewellery`) apply to bots and players alike. Set upon by a player,
`BotFlight` sets `fleeing` after the bot's rolled `flee_delay`; the templates' flee reactives
(`all`/`wilderness_level`/`tele_blocked`/`pker_near` conditions) run for the level-20 band and
break a tablet or rub the glory, or run for `ditch_south` when Tele Blocked and not a `tb_spam`
roll. A role bot that dies is retired: it drops to its killer, stands where it respawns for
`bots.roles.deathIdleMinutes`, logs out, and the role timer replaces it. Farm roles carry
`names = "farm"` (`BotNames`: consonant mashes, word+digits, keyboard walks) and the fresh rows
`appearance = "default"`. `::role_nuke <role|prefix|all> [minutes]` despawns a role's bots and
holds their count at zero for the period.

## Testing gotchas

- `GameLoop.tick` is global and WorldTest only ever advances it: restore it in `@AfterEach`.
- `Players`/`NPCs` registers are global: clear them after adding bare players.
- Never `Teleport.close()` or flip `Script.loading` in a unit test; take a seam parameter.
- Item fixtures: notes need `stackable = 1` and every definition a `stringId`; the test bank stacks
  nothing. Inside `x.transaction { }` a bare `inventory` is `x`, not the player's.
- `::bot_info <name>` prints a bot's frame stack to the in-game console (untruncated); `::bot_ai` the last decisions.
