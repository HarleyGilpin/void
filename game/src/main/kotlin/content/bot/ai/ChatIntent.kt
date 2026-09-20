package content.bot.ai

/**
 * The yes-or-no questions asked about a message, and what counts as a yes.
 *
 * Gathered in one place so that the wording, the threshold it is judged against, and the evaluation
 * that checks the two still separate what they are meant to separate cannot drift apart. Both
 * regressions on this branch were a reworded question whose threshold no longer fitted it, found by
 * a player rather than by a test.
 *
 * Not a registry of behaviour: what each answer *does* still lives where it is done. This is only
 * the question and the line.
 */
enum class ChatIntent(val key: String, val question: String) {
    /**
     * Whether the bot should say anything at all. Asked of this bot, not of the message.
     *
     * Deliberately permissive, and the one intent the evaluation cannot measure: it has no no
     * side. Two wordings were tried live against messages plainly aimed at somebody else - "can
     * you trade me that rune scimitar" said to a named player, and half of an argument about a
     * price - and neither told them from a message meant for the bot ("would a player say
     * something back" read 0.49 against them and 0.32 for a real instruction; "was this said to
     * you" read 0.45 against 0.44). The situation field says another player said this *where you
     * could hear it*, which frames every message as overheard, and the model reads them all the
     * same way. So a bot may answer something that was not for it, which is a cosmetic flaw next
     * to a field of bots that never speak, and [content.bot.ai.BotChatReplies.named] rather than
     * this is what decides who a message is actually for.
     */
    Respond(
        "respond",
        "Would a player standing here naturally say something back to this message?",
    ),
    ComeAlong(
        "come_along",
        "Is this message asking you to come with them or follow them?",
    ),
    StopFollowing(
        "stop_following",
        "Is this message asking you to stop following them, or to leave them alone?",
    ),

    /**
     * Measured against the live api, twice over. Asking whether the message tells the bot to do
     * something different answered yes to "follow me" and "go away". Asking whether it names a
     * skill or task answered yes to anything that mentioned one: "do you like mining?" 0.94, "what
     * is your mining level?" 0.81, and a question about a level sent five bots off to mine. Asking
     * whether the player is *telling* the bot to do it is what holds: orders 0.56-0.97, questions
     * and remarks about skills 0.02-0.15, "follow me" 0.23.
     */
    Order(
        "order",
        "Is this player telling you to go and do a particular task or train a particular skill?",
    ),

    /** Wanting something the bot has, for coins. Which thing is asked separately, of what it has. */
    WantsToBuy(
        "buy",
        "Is this player asking to buy something from you, or offering you money for something you have?",
    ),

    /** Handing the bot something for nothing. What it is comes from the trade screen, not the words. */
    WantsToGive(
        "give",
        "Is this player offering to give you something of theirs, for nothing in return?",
    ),

    /** Who the message was for. Only the first bot to answer is asked. */
    Everyone(
        "everyone",
        "Is this message aimed at everybody standing here rather than at one person?",
    ),
    ;

    /** The share above which this counts as a yes. */
    fun threshold(settings: JevSettings): Double = when (this) {
        Respond -> settings.chatRespond
        // One line for both: being asked to come and being asked to go are the same question
        // asked from either end, and a bot should be as ready to believe one as the other.
        ComeAlong, StopFollowing -> settings.chatComeAlong
        Order -> settings.chatOrder
        WantsToBuy -> settings.chatBuy
        WantsToGive -> settings.chatGive
        Everyone -> settings.chatEveryone
    }

    /** Whether [answers] read this as a yes. */
    fun fired(answers: JevAnswers, settings: JevSettings): Boolean = read(answers) >= threshold(settings)

    fun read(answers: JevAnswers): Double = answers[key]?.noul ?: 0.0

    companion object {
        /**
         * Everything asked of a bot answering with its own voice.
         *
         * Only the bot that answers first is asked what the message *meant*: who it was aimed at,
         * and what it was telling them to do. That is settled once and the bots chiming in after
         * simply say the same thing, so asking them again buys nothing and invites disagreement -
         * the second bot reading "follow me" as "go away" and calling off everyone the first one
         * just brought along. They are asked only whether they would say something back.
         */
        fun asked(voice: Int): List<ChatIntent> = if (voice == 1) entries else listOf(Respond)
    }
}
