package content.bot.ai

import com.github.michaelbull.logging.InlineLogger
import content.bot.bot
import content.bot.isBot
import content.bot.trade.BotHoldings
import content.bot.trade.BotResources
import content.entity.player.bank.bank
import world.gregs.voidps.cache.definition.data.QuickChatPhraseDefinition
import world.gregs.voidps.engine.GameLoop
import world.gregs.voidps.engine.client.update.view.Viewport.Companion.VIEW_RADIUS
import world.gregs.voidps.engine.data.definition.ItemDefinitions
import world.gregs.voidps.engine.entity.World
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.entity.character.player.Players
import world.gregs.voidps.engine.entity.character.player.combatLevel
import world.gregs.voidps.engine.entity.character.player.name
import world.gregs.voidps.engine.entity.character.player.skill.Skill
import world.gregs.voidps.engine.entity.item.Item
import world.gregs.voidps.engine.inv.equipment
import world.gregs.voidps.engine.inv.inventory
import world.gregs.voidps.network.client.instruction.QuickChatPublic
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Lets bots answer nearby players with a quick chat phrase.
 *
 * The model only ever picks from a set of phrase ids the game already ships, so a bot cannot be made
 * to say anything that isn't already in the cache. That bound is what makes it safe to show it a
 * player's typed message at all.
 *
 * Staying quiet is a first class outcome: most of what a bot overhears isn't meant for it, and a bot
 * that answers everything is more obviously a bot than one that says nothing.
 */
class BotChatReplies(
    private val client: JevClient,
    private val pool: ReplyPool,
    private val categories: ChatCategories,
    private val descriptions: ActivityDescriptions,
    private val settings: JevSettings,
    private val orders: BotOrders,
    private val tick: () -> Int = { GameLoop.tick },
    /** Resolving a name to a player, so a later voice can be set up without a world. */
    private val find: (String) -> Player? = { Players.findByAccount(it) },
    /** Handing work back to the game loop, where live player state may be read again. */
    private val queue: (String, () -> Unit) -> Unit = { name, block -> World.queue(name, 0, block) },
    /** What players call the things bots sell, beside the item table's own names. */
    private val aliases: ItemAliases = ItemAliases(),
) {
    private val logger = InlineLogger("BotChatReplies")

    private val speakerCooldown = HashMap<String, Int>()
    private val truncated = HashSet<Int>()

    /**
     * Bots with a reply in flight or waiting to be said, and which message holds each one.
     *
     * This is what bounds how much work a talkative player can cause, in place of a timer that
     * threw messages away. A bot already answering someone is simply busy, which is also how a
     * person behaves. Touched from the game thread and from [sender], hence the concurrent map.
     *
     * Whose it is matters as much as that it is held: releasing by name alone meant a late failure
     * for one message handed the bot back while another message still had it, and the two answers
     * overlapped - which is the one thing being busy exists to prevent.
     */
    private val pending = ConcurrentHashMap<String, Lease>()

    /** Which message is holding a bot, so only that message can hand it back. */
    private class Lease(val id: Int, val tick: Int)

    /** What an order was last taken to mean, so saying it again costs nothing. */
    private val orderCache = OrderCache(settings.chatOrderCacheTicks)

    /**
     * What each bot has heard and said lately, by account name.
     *
     * Everything said near a bot goes in whether it answered or not, otherwise it only remembers
     * the conversations it was part of; its own replies go in as "You". Read on the game thread
     * and written from the sender as well, hence the lock on each ring. Bounded by lines per bot
     * and by age, so it is what is happening rather than what happened an hour ago.
     */
    private val history = ConcurrentHashMap<String, ArrayDeque<Line>>()

    private class Line(val tick: Int, val text: String)

    /** Rotates through the ways of saying yes, so a group of bots does not answer in chorus. */
    private val agreements = AtomicInteger()

    /** One daemon thread, only ever used to hand a finished reply to a thread safe channel. */
    private val sender = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "Bot chat reply").apply { isDaemon = true }
    }

    /**
     * A player said [heard] near [nearby].
     *
     * @param responses phrase ids the cache says may follow, when the player used quick chat.
     * Null for a typed message, where the curated pool is offered instead.
     */
    fun heard(speaker: Player, heard: String, nearby: List<Player>, responses: IntArray? = null) {
        // Called inline from the chat handlers, so anything thrown here would stop the player's own
        // message reaching the people around them. Replies are a nicety; delivery is not.
        try {
            consider(speaker, heard, nearby, responses)
        } catch (exception: Exception) {
            logger.warn(exception) { "Unable to consider a reply for '${speaker.accountName}'." }
        }
    }

    private fun consider(speaker: Player, heard: String, nearby: List<Player>, responses: IntArray?) {
        if (!settings.chatEnabled || speaker.isBot) {
            // Bots never answer bots; two of them would talk until the rate limiter stopped them.
            return
        }
        val text = clean(heard)
        if (text.isEmpty()) {
            return
        }
        val now = tick()
        if (onCooldown(speakerCooldown, speaker.accountName, now, settings.chatSpeakerCooldownTicks)) {
            BotAiLog.chatSkipped(speaker.accountName, text, "speaker_throttled")
            return
        }
        val named = named(text, nearby, speaker)
        val bot = named ?: nearest(speaker, nearby)
        // What came before this message, taken before it is written down for everybody nearby.
        val before = if (bot != null) recent(bot.accountName, now) else emptyList()
        for (listener in nearby) {
            if (listener.isBot && listener != speaker) {
                remember(listener.accountName, "${speaker.name}: $text", now)
            }
        }
        if (bot == null) {
            val bots = nearby.count { it.isBot && it != speaker }
            BotAiLog.chatSkipped(speaker.accountName, text, if (bots == 0) "no_bot_nearby" else "all_bots_busy")
            return
        }
        // Somebody called by name is asked even while it is in the middle of answering somebody
        // else, because a message addressed to a bot may be an instruction and refusing to hear it
        // is worse than a late reply. It stays quiet in that case rather than talking over itself.
        val speak = available(bot)
        if (named == null && !speak) {
            BotAiLog.chatSkipped(speaker.accountName, text, "all_bots_busy")
            return
        }
        val candidates = candidates(responses, bot)
        if (candidates.isEmpty()) {
            BotAiLog.chatSkipped(speaker.accountName, text, "no_candidates")
            return
        }
        cooldown(speaker.accountName, now)
        val ask = Ask(
            bot = bot,
            heard = text,
            state = state(speaker.name, bot, text, responses != null, stock(bot), belongings(bot, text), before),
            addressed = addressed(bot, nearby, speaker),
            leader = speaker.accountName,
            speakerName = speaker.name,
            target = speaker.index,
            named = named != null,
            speak = speak,
            quickChat = responses != null,
            responses = responses,
            heardBy = setOf(bot.accountName),
            stock = stock(bot),
            history = before,
        )
        // Marked with this message's own id, so only this message's answer gives the bot back.
        if (speak) {
            busy(bot.accountName, ask.id)
        }
        request(ask, candidates)
    }

    /**
     * One message, as everything after it needs to see it.
     *
     * Built on the game thread and carried through the answer, so nothing derived from a player
     * crosses a thread boundary and a second message to the same bot cannot overwrite the first
     * one's idea of who was talking.
     */
    private class Ask(
        val bot: Player,
        val heard: String,
        val state: Map<String, Any>,
        /** Every bot that could be meant by "everyone". */
        val addressed: List<String>,
        val leader: String,
        val speakerName: String,
        val target: Int,
        /** The message called this bot by name. */
        val named: Boolean,
        /** Whether this answer may be said aloud, or is only acted on. */
        val speak: Boolean,
        val quickChat: Boolean,
        /** Phrase ids the cache says may follow, for a quick chat message. */
        val responses: IntArray?,
        /**
         * What this bot has to sell, id to what a player would call it.
         *
         * Counted on the game thread and carried as names, so the model is told what the bot
         * has - never how much, since it cannot count - and the thing a buyer meant is chosen
         * from a list the bot can actually deliver on.
         */
        val stock: Map<String, String> = emptyMap(),
        /**
         * What was said nearby before this message, oldest first.
         *
         * Taken once, from the bot that answers first, and carried: the crowd heard the same
         * conversation, and by the third voice this message would be in the ring as well.
         */
        val history: List<String> = emptyList(),
        /** Which answer to this message this is: the first, or somebody chiming in after. */
        val voice: Int = 1,
        /** What has already been said about this message, so nobody repeats it. */
        val spoken: Set<Int> = emptySet(),
        /** Bots already asked, so nobody is asked twice. */
        val heardBy: Set<String> = emptySet(),
        /**
         * Whether the message was aimed at the room.
         *
         * Carried rather than re-read: only the first voice is asked, so later ones have no answer
         * of their own and the chain would stop at the second bot.
         */
        val crowd: Boolean = false,
        /**
         * What the first voice did about this message, for the voices after it.
         *
         * Acting is settled once, by the bot that answered first, and the rest say so if it did.
         * Reading the message again for themselves meant the second bot re-applied the order to
         * itself, which tore down the frames the first order had just started.
         */
        val acted: Action = Action.None,
        /**
         * What this voice did about it, kept because [reply] runs twice over one ask.
         *
         * The cascade reads the answer, finds no phrase, asks again within a menu category, and
         * comes back through here - by which time the message has already been acted on. Without
         * remembering it, the bot obeys and then answers as though it had not.
         */
        val decided: AtomicReference<Action> = AtomicReference(Action.None),
        /** One message, one chain: [reply] runs twice over this when the cascade escalates. */
        val passedOn: AtomicBoolean = AtomicBoolean(),
    ) {
        /** Distinguishes two people talking at once, whose chains would otherwise share a key. */
        val id: Int = ids.incrementAndGet()

        private companion object {
            val ids = AtomicInteger()
        }
    }

    /**
     * What [bot] has to sell, carried or banked, id to what a player would call it.
     *
     * The same six things its sort takes to the exchange, and only those: a buyer is offered what
     * the bot sells, not everything it happens to have gathered. Being *given* something is the
     * other way round and is not bounded by this.
     */
    private fun stock(bot: Player): Map<String, String> {
        val stock = LinkedHashMap<String, String>()
        for (id in BotResources.sellable(bot.bot)) {
            if (BotHoldings.count(bot, id) > 0) {
                stock[id] = named(id)
            }
        }
        return stock
    }

    /**
     * An item as the model should know it: its name, and the other names players use for it.
     *
     * "Can I buy your rune essence?" to a bot holding pure essence read as none of these - the
     * model matched the words and the words did not match. The item table's `aka` list is what
     * players call the same thing, and [ItemAliases] what they ask for when they mean it; both
     * go in beside the name.
     */
    private fun named(id: String): String {
        val definition = ItemDefinitions.getOrNull(id) ?: return id.replace('_', ' ')
        val name = definition.name.lowercase()
        val aka = definition.getOrNull<List<String>>(AKA)?.map { it.replace('_', ' ').lowercase() }.orEmpty()
        val others = (aka + aliases.names(id)).map { it.lowercase() }.filter { it != name }.distinct()
        return if (others.isEmpty()) name else "$name, also called ${others.joinToString(", ")}"
    }

    /**
     * Every bot that could be meant by "everyone", as account names.
     *
     * Taken here on the game thread and carried as strings: one order reaches all of them off a
     * single answer, and nothing derived from a player crosses a thread boundary.
     */
    private fun addressed(bot: Player, nearby: List<Player>, speaker: Player): List<String> {
        // Two different caps over one list: how many bots an instruction may reach, and how many
        // may answer it. Whichever is larger bounds the list, so neither silently disables the
        // other.
        val limit = maxOf(settings.chatOrderMaxBots, settings.chatCrowd)
        val names = ArrayList<String>(limit)
        names.add(bot.accountName)
        // Nearest first: the bots that chime in are the ones standing with them, and an instruction
        // that hits the cap reaches those rather than whoever happened to be listed first.
        for (player in nearby.sortedBy { it.tile.distanceTo(speaker.tile) }) {
            if (names.size >= limit) {
                break
            }
            if (player.isBot && player != speaker && player.accountName != bot.accountName) {
                names.add(player.accountName)
            }
        }
        return names
    }

    private fun candidates(responses: IntArray?, bot: Player, exclude: Set<Int> = emptySet()): Map<Int, ReplyOption> {
        val ids = if (responses != null && responses.isNotEmpty()) responses.toList() else pool.ids.toList()
        if (ids.size > settings.chatMaxCandidates && truncated.add(ids.size)) {
            // Silent truncation would quietly remove whole groups of replies from the end of the
            // pool, which looks like the model refusing to use them.
            logger.warn { "Offering only ${settings.chatMaxCandidates} of ${ids.size} replies; raise bots.ai.chat.maxCandidates." }
        }
        val produces = produces(bot)
        val training = descriptions.skill(activity(bot))
        val candidates = LinkedHashMap<Int, ReplyOption>()
        for (id in ids.take(settings.chatMaxCandidates)) {
            // What somebody else has already said to this message is not offered again, so a room
            // answering together does not answer in chorus.
            if (id in exclude) {
                continue
            }
            val definition = phrase(id)
            // A phrase whose blank cannot be filled is not offered at all, so the model never picks
            // something the bot is unable to say.
            val option = if (definition == null) pool.text(id)?.let { ReplyOption(id, it) } else ReplyOption.of(definition, produces)
            if (option == null || option.text.isBlank()) {
                continue
            }
            // "I'm training Constitution" from a bot netting shrimp: the training phrases name a
            // skill each, and the one that names another skill than the bot's is not a reply it
            // can truthfully give, so it is not offered. A bot doing nothing may say any of them.
            if (training.isNotEmpty() && id in pool.group(TRAINING) && namesAnotherSkill(option.text, training)) {
                continue
            }
            candidates[id] = option
        }
        return candidates
    }

    /** Whether [text] names a skill, and it is not [training]. */
    private fun namesAnotherSkill(text: String, training: String): Boolean {
        val named = Skill.all.firstOrNull { text.contains(it.name, ignoreCase = true) } ?: return false
        return !named.name.equals(training, ignoreCase = true)
    }

    /** What the bot's current activity yields, e.g. "item:raw_shrimp", used to fill in a phrase. */
    private fun produces(bot: Player): Set<String> = bot.bot.frames.firstOrNull()?.behaviour?.produces
        ?: bot.bot.previous?.produces
        ?: emptySet()

    private var phrases: ((Int) -> QuickChatPhraseDefinition?)? = null

    /** Set once at startup so the pool can render cache phrases that aren't in the curated list. */
    fun phrases(lookup: (Int) -> QuickChatPhraseDefinition?): BotChatReplies {
        phrases = lookup
        return this
    }

    private fun phrase(id: Int): QuickChatPhraseDefinition? = phrases?.invoke(id)

    private fun nearest(speaker: Player, nearby: List<Player>): Player? = nearby
        .asSequence()
        .filter { it.isBot && it != speaker }
        .filter { available(it) }
        .minByOrNull { it.tile.distanceTo(speaker.tile) }

    /**
     * Answering is only a chat packet and interrupts nothing, so a bot in a fight or holding a
     * fixed role can still talk. Restricting it to idle bots meant that standing in a crowd of
     * bots training combat, every one of them was ruled out and nobody answered.
     *
     * Walking off after somebody is a different matter, and is decided by [BotOrders] on the game
     * thread at the point the following would start.
     */
    private fun available(bot: Player): Boolean = available(bot.accountName)

    /**
     * Marks are dropped after [STALE] ticks as well as when the answer arrives.
     *
     * Nothing else evicts them, so a mark left behind by a path that never reports back used to
     * silence that bot for the rest of the session rather than for half a minute.
     */
    private fun available(name: String): Boolean {
        val lease = pending[name] ?: return true
        if (tick() - lease.tick <= STALE) {
            return false
        }
        pending.remove(name, lease)
        return true
    }

    private fun busy(name: String, id: Int) {
        pending[name] = Lease(id, tick())
    }

    /** Hand the bot back, if this message is the one holding it. */
    private fun free(name: String, id: Int) {
        pending.computeIfPresent(name) { _, lease -> if (lease.id == id) null else lease }
    }

    /**
     * The bot a message names, if any.
     *
     * Knowing its own name is not enough by itself: the nearest bot would still be the one asked,
     * would correctly decide the message was not for it, and the bot actually addressed would never
     * get a turn.
     *
     * Players shorten names. "Zephyr can i buy copper ore?" was said to ZephyrZack and answered by
     * the nearest bot, which read it as not much of a purchase and said nothing; only the first
     * bot to answer is asked what a message wants, so the one it was for could never have acted
     * on it. A whole name still wins, spaces and all, but failing that a word of four letters or
     * more that begins a part of a name - "Zephyr" for ZephyrZack, "Tuesday" for Tuesday2, "Star"
     * for Star Gazer, "Pete" for the nearest of the Petes - is taken as that bot. Four, so that
     * "yes" said in passing is not YesNo99 being addressed.
     */
    private fun named(heard: String, nearby: List<Player>, speaker: Player): Player? {
        val words = heard.split(*SEPARATORS).filter { it.isNotEmpty() }.map { it.lowercase() }
        if (words.isEmpty()) {
            return null
        }
        val bots = nearby.filter { it.isBot && it != speaker }
        val whole = bots.firstOrNull { bot ->
            val name = bot.name.lowercase()
            words.windowed(name.count { it == ' ' } + 1).any { it.joinToString(" ") == name }
        }
        if (whole != null) {
            return whole
        }
        val shortened = words.filter { it.length >= NAME_PREFIX }
        if (shortened.isEmpty()) {
            return null
        }
        return bots.firstOrNull { bot -> nameParts(bot.name).any { part -> shortened.any { part.startsWith(it) } } }
    }

    /**
     * The pieces a player might use for a name: "PeakPete" is Peak and Pete, "Star Gazer" is Star
     * and Gazer, and the digits on "Tuesday2" are nobody's idea of a name.
     */
    private fun nameParts(name: String): List<String> {
        val parts = mutableListOf<String>()
        val current = StringBuilder()
        for (char in name) {
            if (char == ' ' || char.isDigit() || (char.isUpperCase() && current.isNotEmpty())) {
                if (current.isNotEmpty()) {
                    parts.add(current.toString())
                    current.clear()
                }
                if (char == ' ' || char.isDigit()) {
                    continue
                }
            }
            current.append(char.lowercaseChar())
        }
        if (current.isNotEmpty()) {
            parts.add(current.toString())
        }
        return parts
    }

    /**
     * Remember that [key] has just spoken, and forget whoever has not spoken for a while.
     *
     * Nothing else ever took a name out, so a busy world's worth of them sat here for the life of
     * the process to bound one message a second each.
     */
    private fun cooldown(key: String, now: Int) {
        speakerCooldown[key] = now
        if (speakerCooldown.size <= COOLDOWNS) {
            return
        }
        speakerCooldown.entries.removeIf { now - it.value >= settings.chatSpeakerCooldownTicks }
    }

    private fun onCooldown(cooldowns: MutableMap<String, Int>, key: String, now: Int, ticks: Int): Boolean {
        if (ticks <= 0) {
            return false
        }
        val last = cooldowns[key] ?: return false
        return now - last < ticks
    }

    private fun request(ask: Ask, candidates: Map<Int, ReplyOption>) {
        val request = JevRequest(ask.bot.accountName, settings.model, ask.state, questions(choices(candidates), ask.voice))
        client.request(
            request,
            { response -> reply(ask, response, candidates) },
            { dropped(ask) },
        )
    }

    /**
     * A request that never came back.
     *
     * The bot is marked busy while it waits, and requests are dropped rather than queued whenever
     * the limiter or the in-flight cap says no, so without this a single drop would leave a bot
     * silent for the rest of the session and swallow anything later said to it.
     */
    private fun dropped(ask: Ask) {
        // An answer that was never going to be spoken does not own the busy mark; the reply it was
        // asked alongside does.
        if (ask.speak) {
            free(ask.bot.accountName, ask.id)
        }
        BotAiLog.chatSkipped(ask.bot.accountName, ask.heard, "request_dropped")
    }

    private fun choices(candidates: Map<Int, ReplyOption>): Map<String, String> {
        val criteria = LinkedHashMap<String, String>(candidates.size + 1)
        criteria[SILENCE] = "stay quiet and carry on with what they were doing"
        for ((id, option) in candidates) {
            criteria[id.toString()] = option.text
        }
        return criteria
    }

    /**
     * Nothing in the curated pool fitted, so ask which part of the quick chat menu would, and then
     * ask again within it.
     *
     * Only worth doing when the message deserved an answer at all, which is what keeps passing
     * chatter down to a single request.
     */
    private fun escalate(ask: Ask) {
        if (categories.isEmpty) {
            done(ask)
            return
        }
        val criteria = LinkedHashMap<String, String>(categories.labels.size + 1)
        criteria[NONE] = "nothing in the quick chat menu fits this"
        for (label in categories.labels) {
            criteria[label] = label
        }
        val request = JevRequest(ask.bot.accountName, settings.model, ask.state, mapOf("category" to Question.Choice(CATEGORY, criteria)))
        client.request(
            request,
            { response -> category(ask, response) },
            { dropped(ask) },
        )
    }

    /** Nothing more will be said for this message. */
    private fun done(ask: Ask) {
        if (ask.speak) {
            free(ask.bot.accountName, ask.id)
        }
    }

    private fun category(ask: Ask, response: JevResponse) {
        val bot = ask.bot
        val label = response.answers["category"]?.choice
        if (label == null || label == NONE || !categories.labels.contains(label)) {
            BotAiLog.chatStage(bot.accountName, ask.heard, "category", label ?: "", 0, response)
            done(ask)
            return
        }
        val produces = produces(bot)
        val candidates = LinkedHashMap<Int, ReplyOption>()
        for (id in categories.ids(label).take(settings.chatMaxCandidates)) {
            val definition = phrase(id) ?: continue
            val option = ReplyOption.of(definition, produces) ?: continue
            if (option.text.isNotBlank()) {
                candidates[id] = option
            }
        }
        BotAiLog.chatStage(bot.accountName, ask.heard, "category", label, candidates.size, response)
        if (candidates.isEmpty()) {
            done(ask)
            return
        }
        val request = JevRequest(bot.accountName, settings.model, ask.state, questions(choices(candidates)))
        client.request(
            request,
            { second -> reply(ask, second, candidates, escalated = true) },
            { dropped(ask) },
        )
    }

    /**
     * The player's words sit in one clearly labelled field and nothing else in the request comes
     * from them. The model can only answer with a phrase id that was offered, so the worst an
     * awkwardly worded message can achieve is an odd canned reply.
     */
    private fun state(
        speakerName: String,
        bot: Player,
        heard: String,
        quickChat: Boolean,
        stock: Map<String, String> = emptyMap(),
        belongings: Map<String, String> = emptyMap(),
        history: List<String> = emptyList(),
    ): Map<String, Any> {
        val activity = activity(bot)
        val fields = LinkedHashMap<String, Any>()
        // Second person throughout. Describing the bot as a third party made the model judge
        // whether someone else should answer, and it consistently decided they should not.
        fields["situation"] = "You are playing RuneScape. Another player is standing right next to you and said this where you could hear it."
        fields["your_name"] = bot.name
        fields["said_by"] = speakerName
        fields["heard"] = heard
        fields["how_they_said_it"] = if (quickChat) "picked it from the quick chat menu" else "typed it out"
        if (activity.isNotEmpty()) {
            fields["you_are_busy_with"] = descriptions.text(activity)
            // Said outright as well as described. Asked "what are you all training?", a bot
            // netting shrimp answered "I'm training Constitution" and one mining tin asked back
            // "what are you fishing?": the description alone left the skill to be inferred.
            val skill = descriptions.skill(activity)
            if (skill.isNotEmpty()) {
                fields["you_are_training"] = skill
            }
            val area = descriptions.area(activity)
            if (area.isNotEmpty() && area != "any") {
                fields["where_you_are"] = area.replace('_', ' ')
            }
        }
        fields["your_combat_level"] = BotStateSnapshot.combat(bot.combatLevel)
        val levels = levels(bot, activity)
        if (levels.isNotEmpty()) {
            fields["your_levels"] = levels
        }
        // Names only, and only a few: enough that "can I buy some ore" reads as a real request
        // and the reply fits, never a count the model would have to reason about.
        if (stock.isNotEmpty()) {
            fields["you_have_to_sell"] = stock.values.take(STOCK_NAMED).joinToString(", ")
        }
        fields.putAll(belongings)
        // Before the question, so "the same again" and "actually make it 100" are read against
        // what came before. Reading is all it changes: what the bot then does is still bounded
        // to phrase ids, sellable items and prices worked out in code, so a player who types a
        // line in the bot's voice puts words in its memory and nothing in the trade.
        if (history.isNotEmpty()) {
            fields["recent_conversation"] = history
        }
        return fields
    }

    private fun remember(name: String, line: String, now: Int) {
        if (settings.chatHistory <= 0) {
            return
        }
        val ring = history.getOrPut(name) { ArrayDeque() }
        synchronized(ring) {
            ring.addLast(Line(now, line))
            while (ring.size > settings.chatHistory) {
                ring.removeFirst()
            }
        }
        if (history.size > HISTORY_BOTS) {
            // Bots come and go; a ring nobody has spoken near for a while is a bot that has left.
            history.entries.removeIf { entry -> synchronized(entry.value) { entry.value.lastOrNull()?.let { now - it.tick > settings.chatHistoryTicks } ?: true } }
        }
    }

    /** What [name] has heard and said within the window, oldest first. */
    private fun recent(name: String, now: Int): List<String> {
        val ring = history[name] ?: return emptyList()
        return synchronized(ring) { ring.filter { now - it.tick <= settings.chatHistoryTicks }.map { it.text } }
    }

    /**
     * What the bot wears, carries and has banked - only when the message names an item.
     *
     * "Do you have a dragon chainbody?" cannot be answered without knowing, and "hi" does not
     * need a bank statement attached. Whether an item is named is settled here on the game
     * thread, cheaply: each word and each pair of neighbouring words is tried as an item id.
     * Names only, a handful of each, never a count - the model cannot count, and a bank of
     * forty kinds would be forty lines on every request.
     */
    private fun belongings(bot: Player, heard: String): Map<String, String> {
        if (!mentionsItem(heard)) {
            return emptyMap()
        }
        val fields = LinkedHashMap<String, String>()
        val wearing = names(bot.equipment.items, BELONGINGS_NAMED)
        if (wearing.isNotEmpty()) {
            fields["you_are_wearing"] = wearing
        }
        val carrying = names(bot.inventory.items, BELONGINGS_NAMED)
        if (carrying.isNotEmpty()) {
            fields["you_are_carrying"] = carrying
        }
        val banked = names(bot.bank.items, BELONGINGS_NAMED)
        if (banked.isNotEmpty()) {
            fields["you_have_in_the_bank"] = banked
        }
        return fields
    }

    /** Distinct item names in the order held, at most [limit], with a note when there are more. */
    private fun names(items: Array<Item>, limit: Int): String {
        val names = LinkedHashSet<String>()
        for (item in items) {
            if (item.isEmpty()) {
                continue
            }
            val definition = ItemDefinitions.getOrNull(item.id) ?: continue
            // A note is its item to anyone asking.
            val id = if (definition.notedTemplateId != -1) ItemDefinitions.get(definition.noteId).stringId else item.id
            names.add(ItemDefinitions.getOrNull(id)?.name?.lowercase() ?: id.replace('_', ' '))
        }
        if (names.isEmpty()) {
            return ""
        }
        val listed = names.take(limit).joinToString(", ")
        return if (names.size > limit) "$listed and ${names.size - limit} other things" else listed
    }

    private fun mentionsItem(heard: String): Boolean {
        val words = heard.lowercase().split(*SEPARATORS).filter { it.isNotEmpty() }
        for (i in words.indices) {
            // The word as typed first - "logs" is an item - then without a plural ending, so
            // "shrimps" and "pickaxes" find raw shrimp and pickaxes.
            for (word in forms(words[i])) {
                if (ItemDefinitions.getOrNull(word) != null) {
                    return true
                }
                if (i + 1 < words.size && forms(words[i + 1]).any { next -> ItemDefinitions.getOrNull("${word}_$next") != null }) {
                    return true
                }
            }
        }
        return false
    }

    private fun forms(word: String): List<String> = buildList {
        add(word)
        if (word.endsWith("es") && word.length > 4) {
            add(word.dropLast(2))
        }
        if (word.endsWith("s") && word.length > 3) {
            add(word.dropLast(1))
        }
    }

    /**
     * What the bot is doing now.
     *
     * The root frame rather than [content.bot.Bot.previous], which is the last activity it was
     * *assigned* and outlives the activity itself. Asked what it is training, a bot should answer
     * from what it is actually doing.
     */
    private fun activity(bot: Player): String {
        val memory = bot.bot
        return memory.frames.firstOrNull()?.behaviour?.id ?: memory.previous?.id ?: ""
    }

    /**
     * Levels as words.
     *
     * The model is documented as unreliable with numbers and never needs one here: a reply like
     * "My Attack level is <" has its value filled in by generateData at the moment it is said.
     */
    private fun levels(bot: Player, activity: String): Map<String, String> {
        val skills = when (settings.chatLevels) {
            "combat" -> return emptyMap()
            "relevant" -> Skill.all.filter { it.name.equals(descriptions.skill(activity), ignoreCase = true) }
            else -> Skill.all.toList()
        }
        return skills.associate { it.name.lowercase() to BotStateSnapshot.level(bot.levels.getMax(it)) }
    }

    /**
     * Two questions over one state.
     *
     * Staying quiet is an option inside the choice rather than a separate veto, because that is
     * what actually separates chatter from something worth answering. The yes/no answer is a soft
     * floor for the rest.
     */
    /**
     * What to say, and what was meant by it.
     *
     * The intents are asked alongside the reply rather than in their own request: extra questions
     * over the same state are answered in parallel and cost only their own words.
     */
    private fun questions(criteria: Map<String, String>, voice: Int = 1): Map<String, Question> {
        val questions = linkedMapOf<String, Question>("reply" to Question.Choice(REPLY, criteria))
        for (intent in ChatIntent.asked(voice)) {
            questions[intent.key] = Question.Noul(intent.question)
        }
        return questions
    }

    /**
     * Runs on an IO thread. Only [Player.instructions] is touched, which is a coroutine channel and
     * safe from any thread; the game thread drains it next tick and fills the phrase's parameters
     * from the bot's stats at that point.
     */
    private fun reply(
        ask: Ask,
        response: JevResponse,
        candidates: Map<Int, ReplyOption>,
        escalated: Boolean = false,
    ) {
        val bot = ask.bot
        val heard = ask.heard
        val answers = response.answers
        val reply = answers["reply"]
        val respond = ChatIntent.Respond.read(answers)
        val choice = reply?.choice
        val probability = reply?.probabilities?.get(choice) ?: 0.0
        // The chosen option's own probability is deliberately not a gate. Several replies being
        // equally good spreads the distribution, which is not the same as no reply fitting.
        val silent = when {
            choice == null || choice == SILENCE -> "chose_silence"
            respond < ChatIntent.Respond.threshold(settings) -> "would_not_respond"
            choice.toIntOrNull()?.let { candidates.containsKey(it) } != true -> "not_offered"
            else -> null
        }
        val id = if (silent == null) choice?.toIntOrNull() else null
        val chosen = if (id == null) null else candidates[id]
        // Decided before the early returns below: being told to stop has to be acted on even when
        // the bot decides it has nothing to say back, and agreeing to come decides what it says.
        val acted = when {
            // Settled once, by the bot that answered first. The ones chiming in after it say the
            // same thing without doing it again.
            ask.voice > 1 -> ask.acted
            // The second pass of a cascade. Already acted on; only the phrasing is being looked
            // for now.
            escalated -> ask.decided.get()
            else -> act(ask, answers).also { ask.decided.set(it) }
        }
        if (acted == Action.Pending) {
            // The busy mark is kept: the answer comes back with the second question, in [bought].
            BotAiLog.chatSkipped(bot.accountName, heard, "awaiting_item", ChatIntent.entries.associate { it.key to it.read(answers) })
            return
        }
        // A bot doing as it was told says so, and one that will not says no, whatever the open
        // choice picked out of everything it could have said.
        val option = when (acted) {
            Action.Acknowledge -> agreement(heard, chosen) ?: chosen
            Action.Refuse -> refusal() ?: chosen
            Action.NotForSale -> notForSale() ?: chosen
            else -> chosen
        }
        val spoke = if (option == null) silent ?: "no_phrase" else null
        val delay = if (option == null) 0 else delay(option.text, response.latencyMs)
        BotAiLog.chat(
            bot.accountName,
            heard,
            choice ?: "",
            probability,
            respond,
            candidates.size,
            spoke,
            delay,
            response,
            option?.id?.toString() ?: "",
            ask.voice,
            option?.text ?: "",
            chosen?.text ?: "",
            ChatIntent.entries.associate { it.key to it.read(answers) },
        )
        if (option == null) {
            // The pool had nothing, but the message still deserved an answer, so look further
            // rather than staying quiet for want of a phrase.
            val worthAnswering = silent != "would_not_respond" && respond >= ChatIntent.Respond.threshold(settings)
            // A later voice does not go looking further: the message has been answered once
            // already, and three bots each taking three requests to find a phrase is a lot of
            // budget for a second opinion.
            if (settings.chatCascade && !escalated && worthAnswering && ask.voice == 1) {
                escalate(ask)
                return
            }
            done(ask)
            chorus(ask, answers, null, acted)
            return
        }
        if (!ask.speak) {
            // Asked only so that an instruction addressed to this bot by name was heard. It is
            // already part way through answering somebody else and would be talking over itself.
            return
        }
        say(ask, option, delay)
        chorus(ask, answers, option.id, acted)
    }

    /**
     * Say [option] after [delay] milliseconds, and hand the bot back once it is said.
     *
     * Data is empty for most phrases, so generateData fills their slots from the bot's own stats
     * on the game thread and a level in a reply is the real one when it is said. Phrases naming
     * what the bot is gathering carry their value, since generateData cannot fill those.
     */
    private fun say(ask: Ask, option: ReplyOption, delay: Int) {
        val bot = ask.bot
        val send = Runnable {
            try {
                if (!bot.instructions.trySend(QuickChatPublic(0, option.id, option.data)).isSuccess) {
                    logger.debug { "Dropped a chat reply for '${bot.accountName}'; its instruction channel was unavailable." }
                } else {
                    remember(bot.accountName, "You: ${option.text}", tick())
                }
            } finally {
                free(bot.accountName, ask.id)
            }
        }
        if (delay <= 0) {
            send.run()
        } else {
            sender.schedule(send, delay.toLong(), TimeUnit.MILLISECONDS)
        }
    }

    /**
     * Let somebody else answer too.
     *
     * One bot replying to "hi everyone" while a field of them stands silent reads worse than one
     * bot replying to "hi". The message was already judged to be aimed at the room, for nothing, by
     * the bot that answered first, so all this costs is the next bot's own reply.
     *
     * Asked one after another rather than all at once: the client allows ten requests a second
     * across every feature and fails the rest where they stand, each bot can then be offered a list
     * without what the others have already said in it, and the wait between answers is what makes
     * a crowd sound like people rather than an echo.
     */
    private fun chorus(ask: Ask, answers: JevAnswers, said: Int?, acted: Action) {
        if (ask.named || ask.voice >= settings.chatCrowd) {
            return
        }
        val crowd = if (ask.voice == 1) ChatIntent.Everyone.fired(answers, settings) else ask.crowd
        if (!crowd) {
            return
        }
        // [reply] runs twice over one ask when the cascade escalates, and both passes see the same
        // voice, so the latch rather than the count is what keeps this to one chain.
        if (!ask.passedOn.compareAndSet(false, true)) {
            return
        }
        val next = ask.addressed.firstOrNull { it !in ask.heardBy && available(it) } ?: return
        val spoken = if (said == null) ask.spoken else ask.spoken + said
        val heardBy = ask.heardBy + next
        // Keyed by message as well as bot: World.queue keeps one block per name, and two people
        // talking at once would drop one of their chains without saying so.
        queue("bot_chorus_${next}_${ask.id}") {
            speak(ask, next, spoken, heardBy, acted)
        }
    }

    /** Whether this answer speaks for the room or only for the bot that gave it. */
    private fun alone(ask: Ask): Boolean = ask.named || ask.voice > 1

    /**
     * Game thread. Set the next voice up against what is true now, not what was true a tick ago.
     *
     * Everything here reads live player state, and a throw would strand the busy mark and silence
     * the bot, so the whole of it is guarded.
     */
    private fun speak(ask: Ask, name: String, spoken: Set<Int>, heardBy: Set<String>, acted: Action) {
        // Nothing is holding the bot yet, and [Ask] hands out ids from one upwards, so a failure
        // before the mark is made hands nothing back.
        var held = 0
        try {
            val bot = find(name) ?: return
            // By name rather than by the index the following uses: indexes are reused once the
            // world has cycled through them, and several seconds pass before the last voice.
            val speaker = find(ask.leader)
            // Gone, busy after all, or no longer standing with them: by the third voice several
            // seconds have passed.
            if (!bot.isBot || !available(bot) || speaker == null || !speaker.tile.within(bot.tile, VIEW_RADIUS)) {
                return
            }
            val candidates = candidates(ask.responses, bot, spoken)
            if (candidates.isEmpty()) {
                return
            }
            val next = Ask(
                bot = bot,
                heard = ask.heard,
                state = state(ask.speakerName, bot, ask.heard, ask.quickChat, stock(bot), belongings(bot, ask.heard), ask.history),
                addressed = ask.addressed,
                leader = ask.leader,
                speakerName = ask.speakerName,
                target = ask.target,
                named = false,
                speak = true,
                quickChat = ask.quickChat,
                responses = ask.responses,
                voice = ask.voice + 1,
                spoken = spoken,
                heardBy = heardBy,
                crowd = true,
                acted = acted,
                stock = stock(bot),
                history = ask.history,
            )
            // Marked before the request, and after [available] has been read: marking first would
            // make the bot look busy to itself and the cleanup would then skip it.
            held = next.id
            busy(name, next.id)
            request(next, candidates)
        } catch (exception: Exception) {
            free(name, held)
            logger.warn(exception) { "Unable to let '$name' answer as well." }
        }
    }

    /**
     * Turn what was said into what is done.
     *
     * At most one of these happens. Being told to stop wins over coming along, which wins over
     * being sent off to do something: a message that means two of them meant the more immediate
     * one, and a bot that both follows and walks off to mine obeys neither.
     *
     * Called once per message rather than once per answer, by the bot that answers first, and only
     * from the io thread. Its caller is what holds it to that; see [Ask.acted] and [Ask.decided].
     */
    private fun act(ask: Ask, answers: JevAnswers): Action {
        if (ChatIntent.StopFollowing.fired(answers, settings)) {
            if (!settings.chatFollow) {
                return Action.None
            }
            // A later voice speaks only for itself here too: one bot reading "follow me" as being
            // sent away must not call off everybody the first voice just brought along.
            orders.stopFollowing(ask.target, ask.leader, ask.heard, if (alone(ask)) ask.bot.accountName else null)
            return Action.Acknowledge
        }
        // Whether the bot was asked to come is settled here and not revisited: a message asking for
        // company is not also an instruction to wander off and do something, and reading it as both
        // would send the bot away from the player who called it.
        if (ChatIntent.ComeAlong.fired(answers, settings)) {
            if (!settings.chatFollow) {
                return Action.None
            }
            orders.follow(asked(ask, answers), ask.target, ask.leader, ask.heard)
            return Action.Acknowledge
        }
        if (settings.chatTrades && ChatIntent.WantsToGive.fired(answers, settings)) {
            // Trades are between two people; the room is not offered somebody's pickaxe.
            orders.receive(ask.bot.accountName, ask.target, ask.leader, ask.heard)
            return Action.Acknowledge
        }
        if (settings.chatTrades && ChatIntent.WantsToBuy.fired(answers, settings)) {
            // With nothing to sell the answer is "It's not for sale." Leaving it to the open
            // reply was tried, on the theory that "I don't have any" is a phrase it can pick; what
            // it picked, asked for shrimps by a bot with none, was "Yes." at forty-six percent.
            if (ask.stock.isEmpty()) {
                BotAiLog.chatSkipped(ask.bot.accountName, ask.heard, "nothing_to_sell")
                return Action.NotForSale
            }
            // Unlike an order, a sale is not agreed to before it is understood: "yes" to "can I
            // buy a dragon chainbody" from a bot selling ore is a lie, and it was being told.
            // Nothing is said until the second question settles which thing was meant, if any.
            which(ask)
            return Action.Pending
        }
        return if (order(ask, answers)) Action.Acknowledge else Action.None
    }

    /**
     * Which of what the bot has a buyer meant.
     *
     * Asked separately, of the bot's own stock, for the same reason an order's activity is: a
     * choice over a list is what the model answers well, and this list is one the bot can deliver
     * on. Said yes on being asked rather than on working out what for, as an order is.
     */
    private fun which(ask: Ask) {
        val criteria = LinkedHashMap<String, String>(ask.stock.size + 1)
        criteria[NONE] = "they are asking for something that is not in this list"
        criteria.putAll(ask.stock)
        val request = JevRequest(
            ask.bot.accountName,
            settings.model,
            orderState(ask),
            linkedMapOf("item" to Question.Choice(WHICH, criteria)),
        )
        client.request(
            request,
            { response -> bought(ask, response) },
            { dropped(ask) },
        )
    }

    /**
     * The answer to a purchase, once it is known which thing was meant.
     *
     * Yes and the errand when it is something the bot sells; no when it is not, said out loud
     * rather than left as a silence the buyer has to read.
     */
    private fun bought(ask: Ask, response: JevResponse) {
        val choice = response.answers["item"]?.choice
        BotAiLog.chatStage(ask.bot.accountName, ask.heard, "buy", choice ?: "", ask.stock.size, response)
        val selling = choice != null && choice != NONE && ask.stock.containsKey(choice)
        if (selling) {
            orders.sell(ask.bot.accountName, ask.target, ask.leader, choice!!, ask.heard)
        }
        if (!ask.speak) {
            return
        }
        val option = if (selling) agreement(ask.heard, null) else notForSale()
        if (option == null) {
            done(ask)
            return
        }
        say(ask, option, delay(option.text, response.latencyMs))
    }

    /** What a message turned out to be, where that changes what the bot should say. */
    private enum class Action {
        /** The bot did as it was told and should say so. */
        Acknowledge,

        /** Whether the bot will do it is not known yet; a second question decides, and answers. */
        Pending,

        /** The bot will not, and should say so rather than whatever the open choice picked. */
        Refuse,

        /** Asked to sell something it does not sell, or has none of. */
        NotForSale,
        None,
    }

    /**
     * Saying yes to what was asked.
     *
     * Picked from the pool rather than left to the open choice. The reply question offers
     * everything a bot could possibly say, and against a direct request it reaches for its own
     * situation instead. Measured live against a bot training strength: "follow me" answers "I'm
     * busy", "stop following me" answers "Sorry.", and "go mine" answers "I am training:
     * Strength." — "Ok." is not in the top three of any of them. Which reply fits is not in doubt
     * once the message has been read as an instruction, so it is not asked.
     */
    /**
     * Saying yes to what was asked.
     *
     * The pool's agree phrases were rotated through blind, so "Would you like an iron sword?" got
     * "No problem." A pick the model made itself, with the message in front of it, is kept when
     * it is already one of them; otherwise a question is answered "Yes." and an instruction or
     * a statement with whatever "no problem" or "okay" the rotation is on.
     */
    private fun agreement(heard: String, chosen: ReplyOption?): ReplyOption? {
        if (chosen != null && (chosen.id in pool.group(AGREE) || chosen.id in pool.group(YES))) {
            return chosen
        }
        if (question(heard)) {
            return phrase(YES) ?: phrase(AGREE)
        }
        return phrase(AGREE) ?: phrase(YES)
    }

    /** Whether [heard] asks something, by its mark or by how it starts. */
    private fun question(heard: String): Boolean {
        val trimmed = heard.trim()
        if (trimmed.endsWith('?')) {
            return true
        }
        val first = trimmed.split(*SEPARATORS).firstOrNull { it.isNotEmpty() }?.lowercase() ?: return false
        return first in QUESTION_WORDS
    }

    /** Saying no to what was asked, for the same reason [agreement] is picked from the pool. */
    private fun refusal(): ReplyOption? = phrase(REFUSE)

    /** "It's not for sale." - the answer to a buyer, falling back to a plain no if the pool lacks it. */
    private fun notForSale(): ReplyOption? = phrase(NOT_FOR_SALE) ?: refusal()

    private fun phrase(group: String): ReplyOption? {
        val ids = pool.group(group)
        if (ids.isEmpty()) {
            return null
        }
        // Rotated rather than random: this runs off the game thread, and the variety is only so
        // that a group of bots does not answer in chorus.
        val start = agreements.getAndIncrement()
        for (offset in ids.indices) {
            val id = ids[(start + offset).mod(ids.size)]
            val definition = phrase(id)
            val option = if (definition == null) pool.text(id)?.let { ReplyOption(id, it) } else ReplyOption.of(definition, emptySet())
            if (option != null && option.text.isNotBlank()) {
                return option
            }
        }
        return null
    }

    /**
     * Being sent off to do something else.
     *
     * Which activity that is cannot be asked alongside the reply: it is a choice over every
     * activity in the game and would be paid for on every passing remark. It is asked only once the
     * free yes/no above says a message was an instruction at all, and the answer is kept, so a
     * player repeating themselves costs nothing.
     */
    private fun order(ask: Ask, answers: JevAnswers): Boolean {
        val bot = ask.bot
        val heard = ask.heard
        if (!settings.chatOrders || orders.activities.isEmpty()) {
            return false
        }
        val ordered = ChatIntent.Order.read(answers)
        if (ordered < ChatIntent.Order.threshold(settings)) {
            return false
        }
        val recipients = recipients(ask, answers)
        val cached = orderCache.get(heard, tick())
        if (cached != null) {
            BotAiLog.order(bot.accountName, heard, ordered, cached.kind, cached.ranked, cached.ticks, recipients.size, true, null)
            orders.activity(recipients, cached.ranked, cached.ticks, heard, ask.leader)
            return true
        }
        // What kind of thing first, and only then which one. Asked in one go over every activity,
        // "go train woodcutting" read as nothing on the list: six near-identical tree activities
        // split the reading between them while the way out stood alone at half, and won. A skill
        // is one option against the way out, and reads at one against nothing.
        val criteria = LinkedHashMap<String, String>(orders.kinds.size + 1)
        // The docs ask for a way out when the options may not cover what was said, and most
        // instructions aimed at a bot are not one of these.
        criteria[NONE] = "they are asking for something that is not in this list"
        criteria.putAll(orders.kinds)
        val request = JevRequest(
            bot.accountName,
            settings.model,
            orderState(ask),
            linkedMapOf(
                "kind" to Question.Choice(KIND, criteria),
                "how_long" to Question.Score(HOW_LONG, ORDER_LEVELS),
            ),
        )
        client.request(
            request,
            { response -> kind(ask, response, ordered, recipients) },
            { BotAiLog.chatSkipped(bot.accountName, heard, "order_dropped") },
        )
        // Said yes on being told, not on working out where to go. Which activity was meant takes
        // another round trip, and a bot that answers only once it has worked that out has stood
        // there saying nothing while the player waited.
        return true
    }

    /**
     * The message on its own, with nothing of the bot in it.
     *
     * What a player is asking for, and how long they mean it for, do not depend on who heard them
     * - but the answer is kept under the words alone and handed to every bot that heard it, for
     * ten minutes. Asking it against one bot's levels, kit and current activity was answering a
     * different question from the one being cached.
     */
    private fun orderState(ask: Ask): Map<String, Any> = linkedMapOf(
        "situation" to ORDER_SITUATION,
        "heard" to ask.heard,
    )

    /**
     * The kind of thing that was asked for, or the way out; then which one of that kind.
     *
     * A kind with one activity to it is that activity, and costs no second question. How long
     * was asked with the kind, since it is about the words and not about where they lead.
     */
    private fun kind(ask: Ask, response: JevResponse, ordered: Double, recipients: List<String>) {
        val bot = ask.bot
        val heard = ask.heard
        // An order that expires before the bot has walked anywhere was never carried out, and a cap
        // below that floor is still a cap, so the floor gives way rather than throwing.
        val ticks = scoreTicks(response.answers["how_long"]?.score, ORDER_TICKS)
            .coerceAtMost(settings.chatOrderMaxTicks)
            .coerceAtLeast(MIN_ORDER_TICKS.coerceAtMost(settings.chatOrderMaxTicks))
        val kind = response.answers["kind"]?.choice?.takeIf { orders.kinds.containsKey(it) }
        val candidates = if (kind == null) emptyMap() else orders.activities(kind)
        if (kind == null || candidates.isEmpty()) {
            BotAiLog.order(bot.accountName, heard, ordered, "", emptyList(), ticks, recipients.size, false, response)
            return
        }
        if (candidates.size == 1) {
            settle(ask, ordered, recipients, kind, candidates.keys.toList(), ticks, response)
            return
        }
        val request = JevRequest(
            bot.accountName,
            settings.model,
            orderState(ask),
            linkedMapOf("task" to Question.Choice(TASK, LinkedHashMap(candidates))),
        )
        client.request(
            request,
            { which -> settle(ask, ordered, recipients, kind, ranked(which.answers["task"], candidates.keys), ticks, which) },
            { BotAiLog.chatSkipped(bot.accountName, heard, "order_dropped") },
        )
    }

    private fun settle(ask: Ask, ordered: Double, recipients: List<String>, kind: String, ranked: List<String>, ticks: Int, response: JevResponse) {
        val heard = ask.heard
        BotAiLog.order(ask.bot.accountName, heard, ordered, kind, ranked, ticks, recipients.size, false, response)
        if (ranked.isEmpty()) {
            return
        }
        orderCache.put(heard, kind, ranked, ticks, tick())
        orders.activity(recipients, ranked, ticks, heard, ask.leader)
    }

    /**
     * Rank the answer rather than take its winner.
     *
     * One answer is being handed to every bot that heard the order, and they differ in level, kit
     * and what they have already failed at. Each of them takes the best of these it can actually
     * do, which is what keeps an order to a crowd at a single request - but only the ones that
     * were nearly as good. Every option carries some weight, and the whole ranking would end with
     * a bot that cannot cut willows being sent to the wrong end of the map instead of told no.
     */
    private fun ranked(answer: JevAnswer?, offered: Set<String>): List<String> {
        if (answer == null) {
            return emptyList()
        }
        val sorted = answer.probabilities
            .filter { it.value > 0.0 && offered.contains(it.key) }
            .entries
            .sortedByDescending { it.value }
        if (sorted.isEmpty()) {
            val choice = answer.choice
            return if (choice != null && offered.contains(choice)) listOf(choice) else emptyList()
        }
        val floor = sorted.first().value * ORDER_FLOOR
        return sorted.asSequence()
            .takeWhile { it.value >= floor }
            .take(ORDER_ALTERNATIVES)
            .map { it.key }
            .toList()
    }

    /**
     * Who an instruction is for.
     *
     * A bot called by name is the only one that answers to it, whatever else is standing around;
     * otherwise everybody nearby if the message was aimed at the room; otherwise the bot spoken to
     * together with whoever is already with this player, since a group that has to be named one at
     * a time is not a group.
     */
    private fun recipients(ask: Ask, answers: JevAnswers): List<String> {
        if (alone(ask)) {
            return listOf(ask.bot.accountName)
        }
        val asked = asked(ask, answers)
        val led = orders.led(ask.leader)
        if (led.isEmpty()) {
            return asked
        }
        return (asked + led).distinct().take(settings.chatOrderMaxBots)
    }

    /**
     * Everybody the message itself reached: the room, or the one bot spoken to.
     *
     * Only the voice that answered first speaks for the room. The bots chiming in after it read
     * the same message for themselves, and letting each of them act for everybody would mean the
     * last one to answer overrules the rest — one bot agreeing to come along and the next, reading
     * it as being sent away, calling all of them off again.
     */
    private fun asked(ask: Ask, answers: JevAnswers): List<String> {
        if (alone(ask)) {
            return listOf(ask.bot.accountName)
        }
        return if (ChatIntent.Everyone.fired(answers, settings) && ask.addressed.isNotEmpty()) ask.addressed else listOf(ask.bot.accountName)
    }

    /**
     * How long to sit on a reply before saying it.
     *
     * An answer that lands the same tick as the question is a tell no amount of good wording fixes,
     * so the bot takes about as long as somebody would to notice the message and pick the phrase.
     * Longer replies take longer. The time the model already spent counts towards it, so a slow
     * request doesn't stack on top of the wait.
     */
    private fun delay(reply: String, latencyMs: Long): Int {
        val target = settings.chatDelayBaseMs + reply.length * settings.chatDelayPerCharMs
        val capped = target.coerceAtMost(settings.chatDelayMaxMs)
        return (capped - latencyMs).coerceAtLeast(0).toInt()
    }

    /** Untrusted player text. Bounded and stripped before it goes anywhere near a request. */
    private fun clean(heard: String): String = heard
        .filter { it >= ' ' }
        .trim()
        .take(settings.chatMaxLength)

    private companion object {
        /** How long a busy mark may stand before it is assumed to have been left behind. */
        const val STALE = 50

        /** How many speakers to remember before sweeping the ones who have gone quiet. */
        const val COOLDOWNS = 256
        val SEPARATORS = charArrayOf(' ', ',', '.', '!', '?', ':', ';', '\'', '"')

        /** The fewest letters of a shortened name that count as naming a bot. */
        private const val NAME_PREFIX = 4

        /** Openings that make a message a question without a question mark. */
        private val QUESTION_WORDS = setOf("can", "could", "would", "will", "do", "does", "did", "are", "is", "may", "shall", "want", "wanna")
        const val SILENCE = "say_nothing"
        const val NONE = "none_of_these"

        /** How many of the things a bot has to sell the model is told the names of. */
        const val STOCK_NAMED = 6

        /** How many of what it wears, carries or banks the model is told, each. */
        const val BELONGINGS_NAMED = 12

        /** How many bots' rings to keep before sweeping the ones nobody has spoken near. */
        const val HISTORY_BOTS = 256
        const val WHICH = "This player wants to buy something from you. Pick the thing they are asking for."
        const val ORDER_SITUATION = "You are playing RuneScape. Another player standing next to you said this to you."
        const val KIND = "This player is telling you to go and do something. Which skill or kind of task are they asking for?"
        const val TASK = "This player is telling you to go and do something. Pick the one they mean; if they did not say which, pick the usual one."
        const val HOW_LONG = "How long does this player mean for you to keep doing what they asked?"

        /** Ordered lowest to highest; the response reports a score along these positions. */
        val ORDER_LEVELS = listOf(
            "they mean just for a moment",
            "they mean for a few minutes",
            "they mean for ten or twenty minutes",
            "they mean for most of an hour",
            "they mean for the rest of the session",
        )

        /** Ticks matching each level, at six hundred milliseconds per tick. */
        val ORDER_TICKS = doubleArrayOf(50.0, 300.0, 1500.0, 4500.0, 9000.0)

        const val MIN_ORDER_TICKS = 100

        /** How much worse than the best reading a second reading may be and still be used. */
        const val ORDER_FLOOR = 0.1
        const val ORDER_ALTERNATIVES = 5
        const val CATEGORY = "Which part of the quick chat menu holds what you would say back to this?"
        const val REPLY = "Pick what you would say back to this. Choose staying quiet only when the message " +
            "was clearly meant for somebody else, or when none of the replies make sense as a response."
        const val FOLLOWING = "follow_player"

        /** The pool group holding the phrases that mean yes. */
        const val AGREE = "agree"

        /** The pool group holding "Yes.", the agreement a question gets. */
        const val YES = "yes"

        /** The pool group holding the phrases that mean no. */
        const val REFUSE = "refuse"

        /** The pool group holding "It's not for sale." */
        const val NOT_FOR_SALE = "not_for_sale"

        /** The pool group holding the "I'm training <skill>" phrases, one skill each. */
        const val TRAINING = "training"

        /** The item table's list of other names for an item. */
        const val AKA = "aka"
    }
}

/**
 * What orders were last taken to mean, keyed by what was said.
 *
 * Players repeat themselves, and a room of them says the same handful of things, so the expensive
 * half of an order is asked once and reused. Touched only from io threads.
 */
private class OrderCache(private val ttl: Int) {

    class Order(val kind: String, val ranked: List<String>, val ticks: Int, val tick: Int)

    private val cache = object : LinkedHashMap<String, Order>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Order>): Boolean = size > CAPACITY
    }

    @Synchronized
    fun get(heard: String, tick: Int): Order? {
        val order = cache[key(heard)] ?: return null
        if (tick - order.tick > ttl) {
            cache.remove(key(heard))
            return null
        }
        return order
    }

    @Synchronized
    fun put(heard: String, kind: String, ranked: List<String>, ticks: Int, tick: Int) {
        cache[key(heard)] = Order(kind, ranked, ticks, tick)
    }

    private fun key(heard: String): String = heard.trim().lowercase()

    private companion object {
        const val CAPACITY = 64
    }
}
