package content.bot.ai

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import world.gregs.config.Config
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch

/**
 * Checks that the intent questions still separate what they are meant to separate.
 *
 * Both wording regressions on this branch were found by a player: a question reworded until it read
 * yes to "what is your mining level?" sent five bots off to mine, and an earlier one read yes to
 * "follow me". Neither could fail a test, because the only thing that could tell was the live api.
 *
 * So the api is asked once, on purpose, and what it said is written down; every run after judges
 * that recording, offline and deterministically. **Asking costs real requests, so it only happens
 * when `BOT_AI_EVAL=record` is set in the environment** - never as part of an ordinary build, and
 * never in CI. Re-record after changing any wording:
 *
 * ```
 * BOT_AI_EVAL=record ./gradlew :game:test --tests "content.bot.ai.IntentEvalTest"
 * ```
 *
 * A recording that does not cover a case, or that was made against different wording, **fails**
 * rather than passing over what it is missing: a harness that reports green for questions it has
 * never asked is worse than no harness, because it is believed.
 *
 * What it reports is the **margin**: the gap between the lowest yes and the highest no for each
 * question. A question with a comfortable margin survives rewording; one whose margin is thin is
 * where the next regression will come from, whatever the pass or fail says today. The table is
 * written to `build/reports/bot-ai/intent-margins.txt`, since the test task hides standard output.
 */
class IntentEvalTest {

    private val fixtures = File("../data/bot/ai/intent_eval.toml")

    // Toml, not json: anything under data/ that does not end in .toml is walked as a directory by
    // the config loader (ConfigFiles.walkPath), and a stray file there breaks every world test.
    private val recording = File("../data/bot/ai/intent_eval_recorded.toml")

    private val report = File("build/reports/bot-ai/intent-margins.txt")

    private class Case(
        val id: String,
        val heard: String,
        val busy: String,
        val following: Boolean,
        val expect: Set<String>,
        /** Intents this case does not judge, because the right answer is arguable. */
        val ignore: Set<String>,
        /** What was said nearby before, oldest first, for a follow-up that only reads with it. */
        val history: List<String>,
    )

    /** What the api said, and the wording it was answering. */
    private class Recording(val answers: Map<String, Map<String, Double>>, val questions: Map<String, String>)

    @Test
    fun `The intent questions separate instructions from talk about them`() {
        assumeTrue(fixtures.exists(), "no ${fixtures.absolutePath}; nothing to evaluate")
        val cases = load()
        val answers = if (record()) ask(cases) else replay(cases) ?: return

        val settings = JevSettings()
        val failures = mutableListOf<String>()
        val margins = StringBuilder("intent question margins\n")

        for (intent in ChatIntent.entries) {
            val threshold = intent.threshold(settings)
            val yes = mutableListOf<Pair<String, Double>>()
            val no = mutableListOf<Pair<String, Double>>()
            for (case in cases) {
                if (intent.key in case.ignore) {
                    continue
                }
                val read = answers.getValue(case.id).getValue(intent.key)
                (if (intent.key in case.expect) yes else no).add(case.id to read)
                val fired = read >= threshold
                if (fired != (intent.key in case.expect)) {
                    val wanted = if (intent.key in case.expect) "yes" else "no"
                    failures.add("${intent.key} read ${format(read)} for '${case.heard}' (wanted $wanted, threshold ${format(threshold)})")
                }
            }
            if (yes.isEmpty() || no.isEmpty()) {
                // Worth saying: an intent every case agrees about is not being tested at all.
                margins.append("  %-15s no margin to measure: %d yes, %d no%n".format(Locale.ROOT, intent.key, yes.size, no.size))
                continue
            }
            val lowestYes = yes.minBy { it.second }
            val highestNo = no.maxBy { it.second }
            val margin = lowestYes.second - highestNo.second
            margins.append(
                "  %-15s threshold %.2f  yes from %.2f (%s)  no up to %.2f (%s)  margin %+.2f%s%n".format(
                    Locale.ROOT,
                    intent.key,
                    threshold,
                    lowestYes.second,
                    lowestYes.first,
                    highestNo.second,
                    highestNo.first,
                    margin,
                    if (margin < NARROW) "  <- thin" else "",
                ),
            )
        }
        report.parentFile?.mkdirs()
        report.writeText(margins.toString())
        println(margins)
        check(failures.isEmpty()) { "The intent wording no longer separates these:\n  " + failures.joinToString("\n  ") + "\n\n$margins" }
    }

    /** Asking the api is opt in, and costs one request per case. */
    private fun record(): Boolean = System.getenv(RECORD).equals("record", ignoreCase = true)

    private fun load(): List<Case> {
        val cases = mutableListOf<Case>()
        Config.fileReader(fixtures.absolutePath, MAX_TEXT) {
            while (nextSection()) {
                val id = section()
                var heard = ""
                var busy = ""
                var following = false
                val expect = mutableSetOf<String>()
                val ignore = mutableSetOf<String>()
                val history = mutableListOf<String>()
                while (nextPair()) {
                    when (val key = key()) {
                        "heard" -> heard = string()
                        "busy" -> busy = string()
                        "following" -> following = boolean()
                        "expect" -> while (nextElement()) {
                            expect.add(string())
                        }
                        "ignore" -> while (nextElement()) {
                            ignore.add(string())
                        }
                        "history" -> while (nextElement()) {
                            history.add(string())
                        }
                        else -> throw IllegalArgumentException("Unexpected key '$key' in case '$id'.")
                    }
                }
                require(heard.isNotBlank()) { "Case '$id' has nothing heard." }
                val known = ChatIntent.entries.map { it.key }.toSet()
                val unknown = (expect + ignore) - known
                require(unknown.isEmpty()) { "Case '$id' names unknown intents $unknown." }
                require(id != QUESTIONS) { "'$QUESTIONS' is reserved; the recording keeps the wording under it." }
                cases.add(Case(id, heard, busy, following, expect, ignore, history))
            }
        }
        return cases
    }

    /** One request per case, asking only the intents - the phrase choice is not what is being judged. */
    private fun ask(cases: List<Case>): Map<String, Map<String, Double>> {
        val key = JevKey.find("~/.config/typesafe/env")
        check(!key.isNullOrBlank()) { "$RECORD=record, but no api key was found to record with." }
        val settings = JevSettings()
        val client = HttpJevClient(
            key = key,
            endpoint = settings.endpoint,
            timeoutMs = 10_000,
            maxConcurrent = 1,
            limiter = JevLimiter(settings.maxRequestsPerSecond),
        )
        val answers = LinkedHashMap<String, Map<String, Double>>()
        try {
            // One at a time with a breath between: the client's own breaker opens after five
            // failures in a row and then fails everything for a minute, which on the first run of
            // this turned nine of eighteen cases into silence that looked like data.
            for (case in cases) {
                request(client, settings, case, answers)
                Thread.sleep(PAUSE_MS)
            }
            // A second go for whatever the breaker swallowed, after it has closed again.
            val missed = cases.filter { it.id !in answers }
            if (missed.isNotEmpty()) {
                println("retrying ${missed.size} unanswered cases")
                Thread.sleep(BREAKER_MS)
                for (case in missed) {
                    request(client, settings, case, answers)
                    Thread.sleep(PAUSE_MS)
                }
            }
        } finally {
            client.close()
        }
        val unanswered = cases.filter { it.id !in answers }.map { it.id }
        check(unanswered.isEmpty()) { "The api never answered for: $unanswered. Nothing recorded." }
        write(answers)
        return answers
    }

    private fun request(client: JevClient, settings: JevSettings, case: Case, answers: MutableMap<String, Map<String, Double>>) {
        val questions = ChatIntent.entries.associate { it.key to Question.Noul(it.question) }
        val read = CountDownLatch(1)
        client.request(
            JevRequest("eval", settings.model, state(case), questions),
            { response ->
                answers[case.id] = ChatIntent.entries.associate { it.key to it.read(response.answers) }
                read.countDown()
            },
            { read.countDown() },
        )
        check(read.await(30, java.util.concurrent.TimeUnit.SECONDS)) { "'${case.heard}' never came back." }
    }

    /** The same fields a bot sends in play; the thresholds were calibrated with them present. */
    private fun state(case: Case): Map<String, Any> {
        val fields = linkedMapOf<String, Any>(
            "situation" to "You are playing RuneScape. Another player is standing right next to you and said this where you could hear it.",
            "your_name" to "Botty",
            "said_by" to "Human",
            "heard" to case.heard,
            "how_they_said_it" to "typed it out",
        )
        if (case.busy.isNotEmpty()) {
            fields["you_are_busy_with"] = case.busy
        }
        if (case.following) {
            fields["you_are_busy_with"] = "walking along with Human"
        }
        fields["your_combat_level"] = "average"
        if (case.history.isNotEmpty()) {
            fields["recent_conversation"] = case.history
        }
        return fields
    }

    private fun write(answers: Map<String, Map<String, Double>>) {
        val body = StringBuilder(
            "# What the model answered, case by case. Written by this test; re-record it with\n" +
                "# BOT_AI_EVAL=record after changing any wording.\n" +
                "# Every value is the yes-or-no share the question came back with.\n",
        )
        // The wording is recorded with the answers, so that changing a question invalidates the
        // recording of the answer to the old one rather than silently keeping it.
        body.append("\n[").append(QUESTIONS).append("]\n")
        for (intent in ChatIntent.entries) {
            body.append(intent.key).append(" = \"").append(intent.question.replace("\"", "'")).append("\"\n")
        }
        for ((id, reads) in answers) {
            body.append("\n[").append(id).append("]\n")
            for ((intent, read) in reads) {
                body.append(intent).append(" = ").append(format(read)).append("\n")
            }
        }
        recording.writeText(body.toString())
        println("recorded ${answers.size} cases to ${recording.name}")
    }

    /**
     * What the api said last time, checked against what is being asked now.
     *
     * Absence is the failure worth catching. A case, an intent or a rewording the recording has
     * nothing for used to be skipped over, so a new fixture and a freshly reworded question - the
     * two moments this exists for - both reported green having tested nothing.
     */
    private fun replay(cases: List<Case>): Map<String, Map<String, Double>>? {
        if (!recording.exists()) {
            assumeTrue(false, "no ${recording.name}; run with $RECORD=record and an api key to make one")
            return null
        }
        val recorded = read()
        val stale = mutableListOf<String>()
        for (intent in ChatIntent.entries) {
            val asked = recorded.questions[intent.key]
            if (asked == null) {
                stale.add("${intent.key} was not recorded")
            } else if (asked != intent.question.replace("\"", "'")) {
                stale.add("${intent.key} was recorded against different wording:\n      was  $asked\n      now  ${intent.question}")
            }
        }
        for (case in cases) {
            val reads = recorded.answers[case.id]
            if (reads == null) {
                stale.add("'${case.id}' has never been asked")
                continue
            }
            for (intent in ChatIntent.entries) {
                if (intent.key !in case.ignore && intent.key !in reads) {
                    stale.add("'${case.id}' has no answer for ${intent.key}")
                }
            }
        }
        check(stale.isEmpty()) {
            "${recording.name} does not cover what is being asked; re-record with $RECORD=record:\n  " + stale.joinToString("\n  ")
        }
        return recorded.answers
    }

    private fun read(): Recording {
        val answers = LinkedHashMap<String, Map<String, Double>>()
        val questions = LinkedHashMap<String, String>()
        Config.fileReader(recording.absolutePath, MAX_TEXT) {
            while (nextSection()) {
                val id = section()
                if (id == QUESTIONS) {
                    while (nextPair()) {
                        questions[key()] = string()
                    }
                    continue
                }
                val reads = LinkedHashMap<String, Double>()
                while (nextPair()) {
                    reads[key()] = double()
                }
                answers[id] = reads
            }
        }
        return Recording(answers, questions)
    }

    /** Fixed locale: a comma for the decimal point writes a recording the reader cannot parse. */
    private fun format(value: Double) = String.format(Locale.ROOT, "%.2f", value)

    private companion object {
        /** Anything closer than this is one rewording away from being wrong. */
        private const val NARROW = 0.25
        private const val MAX_TEXT = 512

        /** Set to "record" to ask the live api. Anything else, including unset, replays. */
        private const val RECORD = "BOT_AI_EVAL"

        /** The section of the recording holding the wording, rather than a case. */
        private const val QUESTIONS = "questions"

        /** Space between calls, so a run does not look like a burst. */
        private const val PAUSE_MS = 400L

        /** How long the client's circuit breaker stays open. */
        private const val BREAKER_MS = 61_000L
    }
}
