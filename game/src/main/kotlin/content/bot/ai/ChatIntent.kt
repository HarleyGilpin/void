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
    /** Whether the bot should say anything at all. Asked of this bot, not of the message. */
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
        Everyone -> settings.chatEveryone
    }

    /** Whether [answers] read this as a yes. */
    fun fired(answers: JevAnswers, settings: JevSettings): Boolean = read(answers) >= threshold(settings)

    fun read(answers: JevAnswers): Double = answers[key]?.noul ?: 0.0

    companion object {
        /**
         * Everything asked of a bot answering with its own voice.
         *
         * A bot chiming in after another does not re-judge who the message was aimed at: that was
         * settled by the one that answered first, and asking again only invites disagreement.
         */
        fun asked(voice: Int): List<ChatIntent> = entries.filter { voice == 1 || it != Everyone }
    }
}
