package content.bot.ai

import com.github.michaelbull.logging.InlineLogger
import content.bot.behaviour.BehaviourFrame
import content.bot.behaviour.BehaviourState
import content.bot.behaviour.FollowBehaviour
import content.bot.behaviour.action.BotFollowPlayer
import content.bot.bot
import content.bot.isBot
import content.entity.combat.inCombat
import world.gregs.voidps.cache.definition.data.QuickChatPhraseDefinition
import world.gregs.voidps.engine.GameLoop
import world.gregs.voidps.engine.entity.World
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.entity.character.player.Players
import world.gregs.voidps.engine.entity.character.player.combatLevel
import world.gregs.voidps.engine.entity.character.player.name
import world.gregs.voidps.engine.entity.character.player.skill.Skill
import world.gregs.voidps.network.client.instruction.QuickChatPublic
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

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
    private val tick: () -> Int = { GameLoop.tick },
) {
    private val logger = InlineLogger("BotChatReplies")

    private val speakerCooldown = HashMap<String, Int>()
    private val truncated = HashSet<Int>()

    /**
     * Bots with a reply in flight or waiting to be said.
     *
     * This is what bounds how much work a talkative player can cause, in place of a timer that
     * threw messages away. A bot already answering someone is simply busy, which is also how a
     * person behaves. Touched from the game thread and from [sender], hence the concurrent set.
     */
    private val pending: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Who a bot is answering, so agreeing to come along knows who to come along with. */
    private val speakers = ConcurrentHashMap<String, Int>()

    /** Bots currently walking after somebody, so they can all be told to stop. */
    private val following = ConcurrentHashMap<String, Int>()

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
        if (named != null && !available(named)) {
            // Somebody was called by name and cannot answer. Letting a different bot reply to a
            // message addressed to someone else is worse than nobody replying.
            BotAiLog.chatSkipped(speaker.accountName, text, "named_bot_busy")
            return
        }
        val bot = named ?: nearest(speaker, nearby)
        if (bot == null) {
            val bots = nearby.count { it.isBot && it != speaker }
            BotAiLog.chatSkipped(speaker.accountName, text, if (bots == 0) "no_bot_nearby" else "all_bots_busy")
            return
        }
        val candidates = candidates(responses, bot)
        if (candidates.isEmpty()) {
            BotAiLog.chatSkipped(speaker.accountName, text, "no_candidates")
            return
        }
        speakerCooldown[speaker.accountName] = now
        pending.add(bot.accountName)
        speakers[bot.accountName] = speaker.index
        request(speaker, bot, text, candidates, responses != null)
    }

    private fun candidates(responses: IntArray?, bot: Player): Map<Int, ReplyOption> {
        val ids = if (responses != null && responses.isNotEmpty()) responses.toList() else pool.ids.toList()
        if (ids.size > settings.chatMaxCandidates && truncated.add(ids.size)) {
            // Silent truncation would quietly remove whole groups of replies from the end of the
            // pool, which looks like the model refusing to use them.
            logger.warn { "Offering only ${settings.chatMaxCandidates} of ${ids.size} replies; raise bots.ai.chat.maxCandidates." }
        }
        val produces = produces(bot)
        val candidates = LinkedHashMap<Int, ReplyOption>()
        for (id in ids.take(settings.chatMaxCandidates)) {
            val definition = phrase(id)
            // A phrase whose blank cannot be filled is not offered at all, so the model never picks
            // something the bot is unable to say.
            val option = if (definition == null) pool.text(id)?.let { ReplyOption(id, it) } else ReplyOption.of(definition, produces)
            if (option == null || option.text.isBlank()) {
                continue
            }
            candidates[id] = option
        }
        return candidates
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
     * Walking off after somebody is a different matter, and is checked separately in [canFollow].
     */
    private fun available(bot: Player): Boolean = !pending.contains(bot.accountName)

    /** Game thread only: following replaces what the bot is doing, so some bots must not. */
    private fun canFollow(bot: Player): Boolean = bot.bot.pinned == null && !bot.inCombat

    /**
     * The bot a message names, if any.
     *
     * Knowing its own name is not enough by itself: the nearest bot would still be the one asked,
     * would correctly decide the message was not for it, and the bot actually addressed would never
     * get a turn.
     */
    private fun named(heard: String, nearby: List<Player>, speaker: Player): Player? {
        val words = heard.split(*SEPARATORS).filter { it.isNotEmpty() }.map { it.lowercase() }
        if (words.isEmpty()) {
            return null
        }
        return nearby.firstOrNull { it.isBot && it != speaker && words.contains(it.name.lowercase()) }
    }

    private fun onCooldown(cooldowns: MutableMap<String, Int>, key: String, now: Int, ticks: Int): Boolean {
        if (ticks <= 0) {
            return false
        }
        val last = cooldowns[key] ?: return false
        return now - last < ticks
    }

    private fun request(speaker: Player, bot: Player, heard: String, candidates: Map<Int, ReplyOption>, quickChat: Boolean) {
        val state = state(speaker, bot, heard, quickChat)
        val request = JevRequest(bot.accountName, settings.model, state, questions(choices(candidates)))
        client.request(request) { response -> reply(bot, response, candidates, heard, state) }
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
    private fun escalate(bot: Player, heard: String, state: Map<String, Any>) {
        if (categories.isEmpty) {
            pending.remove(bot.accountName)
            return
        }
        val criteria = LinkedHashMap<String, String>(categories.labels.size + 1)
        criteria[NONE] = "nothing in the quick chat menu fits this"
        for (label in categories.labels) {
            criteria[label] = label
        }
        val request = JevRequest(bot.accountName, settings.model, state, mapOf("category" to Question.Choice(CATEGORY, criteria)))
        client.request(request) { response -> category(bot, response, heard, state) }
    }

    private fun category(bot: Player, response: JevResponse, heard: String, state: Map<String, Any>) {
        val label = response.answers["category"]?.choice
        if (label == null || label == NONE || !categories.labels.contains(label)) {
            BotAiLog.chatStage(bot.accountName, heard, "category", label ?: "", 0, response)
            pending.remove(bot.accountName)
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
        BotAiLog.chatStage(bot.accountName, heard, "category", label, candidates.size, response)
        if (candidates.isEmpty()) {
            pending.remove(bot.accountName)
            return
        }
        val request = JevRequest(bot.accountName, settings.model, state, questions(choices(candidates)))
        client.request(request) { second -> reply(bot, second, candidates, heard, state, escalated = true) }
    }

    /**
     * The player's words sit in one clearly labelled field and nothing else in the request comes
     * from them. The model can only answer with a phrase id that was offered, so the worst an
     * awkwardly worded message can achieve is an odd canned reply.
     */
    private fun state(speaker: Player, bot: Player, heard: String, quickChat: Boolean): Map<String, Any> {
        val activity = activity(bot)
        val fields = LinkedHashMap<String, Any>()
        // Second person throughout. Describing the bot as a third party made the model judge
        // whether someone else should answer, and it consistently decided they should not.
        fields["situation"] = "You are playing RuneScape. Another player is standing right next to you and said this where you could hear it."
        fields["your_name"] = bot.name
        fields["said_by"] = speaker.name
        fields["heard"] = heard
        fields["how_they_said_it"] = if (quickChat) "picked it from the quick chat menu" else "typed it out"
        if (activity.isNotEmpty()) {
            fields["you_are_busy_with"] = descriptions.text(activity)
        }
        fields["your_combat_level"] = BotStateSnapshot.combat(bot.combatLevel)
        val levels = levels(bot, activity)
        if (levels.isNotEmpty()) {
            fields["your_levels"] = levels
        }
        return fields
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
    private fun questions(criteria: Map<String, String>): Map<String, Question> = linkedMapOf(
        "reply" to Question.Choice(REPLY, criteria),
        "respond" to Question.Noul(RESPOND),
        // Asked alongside the reply rather than in its own request: extra questions over the same
        // state are answered in parallel and cost only their own words.
        "come_along" to Question.Noul(COME_ALONG),
        "stop_following" to Question.Noul(STOP_FOLLOWING),
    )

    /**
     * Runs on an IO thread. Only [Player.instructions] is touched, which is a coroutine channel and
     * safe from any thread; the game thread drains it next tick and fills the phrase's parameters
     * from the bot's stats at that point.
     */
    private fun reply(
        bot: Player,
        response: JevResponse,
        candidates: Map<Int, ReplyOption>,
        heard: String,
        state: Map<String, Any>,
        escalated: Boolean = false,
    ) {
        val answers = response.answers
        val reply = answers["reply"]
        val respond = answers["respond"]?.noul ?: 0.0
        val choice = reply?.choice
        val probability = reply?.probabilities?.get(choice) ?: 0.0
        // The chosen option's own probability is deliberately not a gate. Several replies being
        // equally good spreads the distribution, which is not the same as no reply fitting.
        val silent = when {
            choice == null || choice == SILENCE -> "chose_silence"
            respond < settings.chatRespond -> "would_not_respond"
            choice.toIntOrNull()?.let { candidates.containsKey(it) } != true -> "not_offered"
            else -> null
        }
        val id = if (silent == null) choice?.toIntOrNull() else null
        val option = if (id == null) null else candidates[id]
        val delay = if (option == null) 0 else delay(option.text, response.latencyMs)
        BotAiLog.chat(bot.accountName, heard, choice ?: "", probability, respond, candidates.size, silent, delay, response)
        // Before the early returns below: being told to stop has to be acted on even when the bot
        // decides it has nothing to say back.
        act(bot, answers, option?.id, heard, escalated)
        if (option == null) {
            // The pool had nothing, but the message still deserved an answer, so look further
            // rather than staying quiet for want of a phrase.
            val worthAnswering = silent != "would_not_respond" && respond >= settings.chatRespond
            if (settings.chatCascade && !escalated && worthAnswering) {
                escalate(bot, heard, state)
                return
            }
            pending.remove(bot.accountName)
            return
        }
        // Data is empty for most phrases, so generateData fills their slots from the bot's own
        // stats on the game thread and a level in a reply is the real one when it is said. Phrases
        // naming what the bot is gathering carry their value, since generateData cannot fill those.
        val send = Runnable {
            try {
                if (!bot.instructions.trySend(QuickChatPublic(0, option.id, option.data)).isSuccess) {
                    logger.debug { "Dropped a chat reply for '${bot.accountName}'; its instruction channel was unavailable." }
                }
            } finally {
                pending.remove(bot.accountName)
            }
        }
        if (delay <= 0) {
            send.run()
        } else {
            sender.schedule(send, delay.toLong(), TimeUnit.MILLISECONDS)
        }
    }

    /**
     * Turn what was said into what is done.
     *
     * Only ever called once per answer, and only from the io thread, so the speaker is taken here
     * rather than in each branch.
     */
    private fun act(bot: Player, answers: JevAnswers, chosen: Int?, heard: String, escalated: Boolean) {
        if (!settings.chatFollow || escalated) {
            return
        }
        val target = speakers.remove(bot.accountName) ?: return
        if ((answers["stop_following"]?.noul ?: 0.0) >= settings.chatComeAlong) {
            stopFollowing(target, heard)
            return
        }
        follow(bot, answers, chosen, target, heard)
    }

    /**
     * Agreeing to come along is acted on, not just said.
     *
     * Both halves have to hold: the message asked the bot to come, and the bot agreed rather than
     * declining. A bot that answered "No." should not then trail after them.
     */
    private fun follow(bot: Player, answers: JevAnswers, chosen: Int?, target: Int, heard: String) {
        if (chosen == null || chosen !in AGREEMENT) {
            return
        }
        if ((answers["come_along"]?.noul ?: 0.0) < settings.chatComeAlong) {
            return
        }
        // World.queue is a concurrent map drained by the game loop, so this hands the work over
        // from an io thread without touching anything the game thread owns.
        // Recorded now rather than inside the block below, so being told to stop in the moment
        // before the game loop picks the follow up still stops it.
        following[bot.accountName] = target
        World.queue("bot_follow_${bot.accountName}") {
            val follower = bot.takeIf { it.isBot } ?: return@queue
            if (!canFollow(follower)) {
                following.remove(bot.accountName)
                return@queue
            }
            BotAiLog.chatFollow(bot.accountName, heard, target, false)
            follower.bot.queue(BehaviourFrame(FollowBehaviour(FOLLOWING, settings.chatFollowTicks, listOf(BotFollowPlayer(target, settings.chatFollowTicks)))))
        }
    }

    /**
     * Stop every bot following this player, not only the one that happened to be answering.
     *
     * Being told to stop and carrying on regardless is worse than any mismatched reply, so this
     * does not wait for the bot to agree first.
     */
    private fun stopFollowing(target: Int, heard: String) {
        for ((name, followed) in following) {
            if (followed != target) {
                continue
            }
            following.remove(name)
            World.queue("bot_unfollow_$name") {
                val follower = Players.findByAccount(name) ?: return@queue
                if (!follower.isBot) {
                    return@queue
                }
                BotAiLog.chatFollow(name, heard, target, true)
                // Success rather than cancelled: cancelling is a hard failure and would throw away
                // the activity underneath as well as the following.
                for (frame in follower.bot.frames) {
                    if (frame.behaviour.id == FOLLOWING) {
                        frame.state = BehaviourState.Success
                    }
                }
            }
        }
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
        val SEPARATORS = charArrayOf(' ', ',', '.', '!', '?', ':', ';', '\'', '"')
        const val SILENCE = "say_nothing"
        const val NONE = "none_of_these"
        const val CATEGORY = "Which part of the quick chat menu holds what you would say back to this?"
        const val REPLY = "Pick what you would say back to this. Choose staying quiet only when the message " +
            "was clearly meant for somebody else, or when none of the replies make sense as a response."
        const val RESPOND = "Would a player standing here naturally say something back to this message?"
        const val COME_ALONG = "Is this message asking you to come with them or follow them?"
        const val STOP_FOLLOWING = "Is this message asking you to stop following them, or to leave them alone?"
        const val FOLLOWING = "follow_player"

        /** Phrases that mean yes. Saying one of these is what turns agreement into action. */
        val AGREEMENT = setOf(153, 661, 155)
    }
}
