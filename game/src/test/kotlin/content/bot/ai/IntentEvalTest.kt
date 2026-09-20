package content.bot.ai

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import world.gregs.config.Config
import java.io.File

/**
 * Checks that the intent questions still separate what they are meant to separate.
 *
 * Both wording regressions on this branch were found by a player: a question reworded until it read
 * yes to "what is your mining level?" sent five bots off to mine, and an earlier one read yes to
 * "follow me". Neither could fail a test, because the only thing that could tell was the live api.
 *
 * So this talks to it once and writes down what it said, then judges that recording on every run
 * after, offline and deterministically. It records when there is no recording and an api key is to
 * hand; **delete `data/bot/ai/intent_eval_recorded.json` to ask the model again**, which is what to
 * do after changing any wording. Without fixtures or a recording it skips rather than fails, so a
 * checkout without the local data still builds.
 *
 * What it reports is the **margin**: the gap between the lowest yes and the highest no for each
 * question. A question with a comfortable margin survives rewording; one whose margin is thin is
 * where the next regression will come from, whatever the pass or fail says today.
 */
class IntentEvalTest {

    private val fixtures = File("../data/bot/ai/intent_eval.toml")

    // Toml, not json: anything under data/ that does not end in .toml is walked as a directory by
    // the config loader (ConfigFiles.walkPath), and a stray file there breaks every world test.
    private val recording = File("../data/bot/ai/intent_eval_recorded.toml")

    private class Case(
        val id: String,
        val heard: String,
        val busy: String,
        val following: Boolean,
        val expect: Set<String>,
        /** Intents this case does not judge, because the right answer is arguable. */
        val ignore: Set<String>,
    )

    @Test
    fun `The intent questions separate instructions from talk about them`() {
        assumeTrue(fixtures.exists(), "no ${fixtures.absolutePath}; nothing to evaluate")
        val cases = load()
        val recorded = replay()
        val answers = recorded.ifEmpty { ask(cases) }
        assumeTrue(answers.isNotEmpty(), "no recording and no api key to make one")

        val settings = JevSettings()
        val failures = mutableListOf<String>()
        val margins = StringBuilder("\nintent question margins\n")

        for (intent in ChatIntent.entries) {
            val threshold = intent.threshold(settings)
            val yes = mutableListOf<Pair<String, Double>>()
            val no = mutableListOf<Pair<String, Double>>()
            for (case in cases) {
                if (intent.key in case.ignore) {
                    continue
                }
                val read = answers[case.id]?.get(intent.key) ?: continue
                (if (intent.key in case.expect) yes else no).add(case.id to read)
                val fired = read >= threshold
                if (fired != (intent.key in case.expect)) {
                    val wanted = if (intent.key in case.expect) "yes" else "no"
                    failures.add("${intent.key} read ${"%.2f".format(read)} for '${case.heard}' (wanted $wanted, threshold ${"%.2f".format(threshold)})")
                }
            }
            if (yes.isEmpty() || no.isEmpty()) {
                continue
            }
            val lowestYes = yes.minBy { it.second }
            val highestNo = no.maxBy { it.second }
            val margin = lowestYes.second - highestNo.second
            margins.append(
                "  %-15s threshold %.2f  yes from %.2f (%s)  no up to %.2f (%s)  margin %+.2f%s\n".format(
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
        println(margins)
        check(failures.isEmpty()) { "The intent wording no longer separates these:\n  " + failures.joinToString("\n  ") }
    }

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
                        else -> throw IllegalArgumentException("Unexpected key '$key' in case '$id'.")
                    }
                }
                require(heard.isNotBlank()) { "Case '$id' has nothing heard." }
                val known = ChatIntent.entries.map { it.key }.toSet()
                val unknown = (expect + ignore) - known
                require(unknown.isEmpty()) { "Case '$id' names unknown intents $unknown." }
                cases.add(Case(id, heard, busy, following, expect, ignore))
            }
        }
        return cases
    }

    /** One request per case, asking only the intents — the phrase choice is not what is being judged. */
    private fun ask(cases: List<Case>): Map<String, Map<String, Double>> {
        val key = JevKey.find("~/.config/typesafe/env")
        if (key.isNullOrBlank()) {
            return emptyMap()
        }
        val settings = JevSettings()
        val client = HttpJevClient(
            key = key!!,
            endpoint = settings.endpoint,
            timeoutMs = 10_000,
            maxConcurrent = 1,
            limiter = JevLimiter(settings.maxRequestsPerSecond),
        )
        val answers = LinkedHashMap<String, Map<String, Double>>()
        val missed = mutableListOf<String>()
        try {
            // One at a time with a breath between: the client's own breaker opens after five
            // failures in a row and then fails everything for a minute, which on the first run of
            // this turned nine of eighteen cases into silence that looked like data.
            for (case in cases) {
                val questions = ChatIntent.entries.associate { it.key to Question.Noul(it.question) }
                val request = JevRequest("eval", settings.model, state(case), questions)
                val read = java.util.concurrent.CountDownLatch(1)
                client.request(
                    request,
                    { response ->
                        answers[case.id] = ChatIntent.entries.associate { it.key to it.read(response.answers) }
                        read.countDown()
                    },
                    { read.countDown() },
                )
                check(read.await(30, java.util.concurrent.TimeUnit.SECONDS)) { "'${case.heard}' never came back." }
                if (case.id !in answers) {
                    missed.add(case.id)
                }
                Thread.sleep(PAUSE_MS)
            }
            // A second go for whatever the breaker swallowed, after it has closed again.
            if (missed.isNotEmpty()) {
                println("retrying ${missed.size} unanswered cases")
                Thread.sleep(BREAKER_MS)
                for (case in cases.filter { it.id in missed }) {
                    val questions = ChatIntent.entries.associate { it.key to Question.Noul(it.question) }
                    val read = java.util.concurrent.CountDownLatch(1)
                    client.request(
                        JevRequest("eval", settings.model, state(case), questions),
                        { response ->
                            answers[case.id] = ChatIntent.entries.associate { it.key to it.read(response.answers) }
                            read.countDown()
                        },
                        { read.countDown() },
                    )
                    read.await(30, java.util.concurrent.TimeUnit.SECONDS)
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
        return fields
    }

    private fun write(answers: Map<String, Map<String, Double>>) {
        val body = StringBuilder(
            "# What the model answered, case by case. Written by this test; delete it to ask again.\n" +
                "# Every value is the yes-or-no share the question came back with.\n",
        )
        for ((id, reads) in answers) {
            body.append("\n[").append(id).append("]\n")
            for ((intent, read) in reads) {
                body.append(intent).append(" = ").append("%.2f".format(read)).append("\n")
            }
        }
        recording.writeText(body.toString())
        println("recorded ${answers.size} cases to ${recording.name}")
    }

    private fun replay(): Map<String, Map<String, Double>> {
        if (!recording.exists()) {
            return emptyMap()
        }
        val answers = LinkedHashMap<String, Map<String, Double>>()
        Config.fileReader(recording.absolutePath, MAX_TEXT) {
            while (nextSection()) {
                val id = section()
                val reads = LinkedHashMap<String, Double>()
                while (nextPair()) {
                    reads[key()] = double()
                }
                answers[id] = reads
            }
        }
        return answers
    }

    private companion object {
        /** Anything closer than this is one rewording away from being wrong. */
        private const val NARROW = 0.25
        private const val MAX_TEXT = 512

        /** Space between calls, so a run does not look like a burst. */
        private const val PAUSE_MS = 400L

        /** How long the client's circuit breaker stays open. */
        private const val BREAKER_MS = 61_000L
    }
}
