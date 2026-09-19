package content.bot.ai

import com.github.michaelbull.logging.InlineLogger
import content.bot.bot
import content.bot.isBot
import content.entity.combat.inCombat
import world.gregs.voidps.cache.definition.data.QuickChatPhraseDefinition
import world.gregs.voidps.engine.GameLoop
import world.gregs.voidps.engine.entity.character.player.Player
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
    private val descriptions: ActivityDescriptions,
    private val settings: JevSettings,
    private val tick: () -> Int = { GameLoop.tick },
) {
    private val logger = InlineLogger("BotChatReplies")

    private val speakerCooldown = HashMap<String, Int>()

    /**
     * Bots with a reply in flight or waiting to be said.
     *
     * This is what bounds how much work a talkative player can cause, in place of a timer that
     * threw messages away. A bot already answering someone is simply busy, which is also how a
     * person behaves. Touched from the game thread and from [sender], hence the concurrent set.
     */
    private val pending: MutableSet<String> = ConcurrentHashMap.newKeySet()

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
        val bot = nearest(speaker, nearby)
        if (bot == null) {
            BotAiLog.chatSkipped(speaker.accountName, text, "no_bot_free_nearby")
            return
        }
        val candidates = candidates(responses)
        if (candidates.isEmpty()) {
            BotAiLog.chatSkipped(speaker.accountName, text, "no_candidates")
            return
        }
        speakerCooldown[speaker.accountName] = now
        pending.add(bot.accountName)
        request(speaker, bot, text, candidates, responses != null)
    }

    private fun candidates(responses: IntArray?): Map<Int, String> {
        val ids = if (responses != null && responses.isNotEmpty()) responses.toList() else pool.ids.toList()
        val candidates = LinkedHashMap<Int, String>()
        for (id in ids.take(settings.chatMaxCandidates)) {
            val text = pool.text(id) ?: ChatReplyPool.render(phrase(id) ?: continue)
            if (text.isBlank()) {
                continue
            }
            candidates[id] = text
        }
        return candidates
    }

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
        .filter { !pending.contains(it.accountName) }
        .filter { it.bot.pinned == null && !it.inCombat }
        .minByOrNull { it.tile.distanceTo(speaker.tile) }

    private fun onCooldown(cooldowns: MutableMap<String, Int>, key: String, now: Int, ticks: Int): Boolean {
        if (ticks <= 0) {
            return false
        }
        val last = cooldowns[key] ?: return false
        return now - last < ticks
    }

    private fun request(speaker: Player, bot: Player, heard: String, candidates: Map<Int, String>, quickChat: Boolean) {
        val criteria = LinkedHashMap<String, String>(candidates.size + 1)
        criteria[SILENCE] = "stay quiet and carry on with what they were doing"
        for ((id, text) in candidates) {
            criteria[id.toString()] = text
        }
        val state = state(speaker, bot, heard, quickChat)
        val request = JevRequest(bot.accountName, settings.model, state, questions(criteria))
        client.request(request) { response -> reply(bot, response, candidates, heard) }
    }

    /**
     * The player's words sit in one clearly labelled field and nothing else in the request comes
     * from them. The model can only answer with a phrase id that was offered, so the worst an
     * awkwardly worded message can achieve is an odd canned reply.
     */
    private fun state(speaker: Player, bot: Player, heard: String, quickChat: Boolean): Map<String, Any> {
        val activity = bot.bot.previous?.id ?: ""
        val fields = LinkedHashMap<String, Any>()
        // Second person throughout. Describing the bot as a third party made the model judge
        // whether someone else should answer, and it consistently decided they should not.
        fields["situation"] = "You are playing RuneScape. Another player is standing right next to you and said this where you could hear it."
        fields["said_by"] = speaker.accountName
        fields["heard"] = heard
        fields["how_they_said_it"] = if (quickChat) "picked it from the quick chat menu" else "typed it out"
        if (activity.isNotEmpty()) {
            fields["you_are_busy_with"] = descriptions.text(activity)
        }
        return fields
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
    )

    /**
     * Runs on an IO thread. Only [Player.instructions] is touched, which is a coroutine channel and
     * safe from any thread; the game thread drains it next tick and fills the phrase's parameters
     * from the bot's stats at that point.
     */
    private fun reply(bot: Player, response: JevResponse, candidates: Map<Int, String>, heard: String) {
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
        val delay = if (id == null) 0 else delay(candidates[id].orEmpty(), response.latencyMs)
        BotAiLog.chat(bot.accountName, heard, choice ?: "", probability, respond, candidates.size, silent, delay, response)
        if (id == null) {
            pending.remove(bot.accountName)
            return
        }
        // Empty data: generateData fills the phrase's slots from the bot's own stats on the game
        // thread, so a level in a reply is the real one at the moment it is said.
        val send = Runnable {
            try {
                if (!bot.instructions.trySend(QuickChatPublic(0, id, byteArrayOf())).isSuccess) {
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
        const val SILENCE = "say_nothing"
        const val REPLY = "Pick what you would say back to this. Choose staying quiet only when the message " +
            "was clearly meant for somebody else, or when none of the replies make sense as a response."
        const val RESPOND = "Would a player standing here naturally say something back to this message?"
    }
}
