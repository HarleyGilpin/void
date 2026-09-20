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

## Essence miners

A made sort, not a rolled one: `bots.essence.count` (and `::essence_bots [n]`) spawn bots at
Varrock east bank with Mining 50 and Attack 40 (experience set, not just level), a rune pickaxe
wielded (the activity's setup is an `equipment` entry, so all 28 slots carry essence) and
`rune_mysteries = "completed"`, and `bot.archetype = "essence_miner"` before the manager sees them -
`WeightedActivitySelector.added` keeps a preset sort. `archetypes.toml` gives it `weight = 0` so no
ordinary bot rolls it. Its weights name *activities* rather than skills (`varrock_essence_mining`,
`sell_resources_at_grand_exchange`, everything else 0): `ArchetypeWeights.weight(activity, skill)`
lets an entry under an activity id outrank the skill entry. The activity
(`data/area/realm/rune_essence_mine/rune_essence_mine.bots.toml`) produces `pure_essence` - this
members world gives pure essence to anyone with Mining 30 - and the route
(`data/bot/rune_essence_mine.nav-edges.toml`) runs bank → Aubury's `Teleport` (edge gated on the
quest variable) → a ring of mine nodes → the exit portal → `aubury_return` → bank; banking is the
ordinary full-inventory resolver. Not pinned, so it still follows, trades and takes the exchange trip;
`bot.wanders = false` keeps the manager's fallback from sending it anywhere else when the mine trip
is retired - it idles instead. `BotInteractObject` audits `bot_object retry`/`no_target` every tenth
attempt (object, its tile, the bot's tile), which is where to look when a bot "stands there".

## Testing gotchas

- `GameLoop.tick` is global and WorldTest only ever advances it: restore it in `@AfterEach`.
- `Players`/`NPCs` registers are global: clear them after adding bare players.
- Never `Teleport.close()` or flip `Script.loading` in a unit test; take a seam parameter.
- Item fixtures: notes need `stackable = 1` and every definition a `stringId`; the test bank stacks
  nothing. Inside `x.transaction { }` a bare `inventory` is `x`, not the player's.
- `::bot_info <name>` prints a bot's frame stack to the in-game console (untruncated); `::bot_ai` the last decisions.
