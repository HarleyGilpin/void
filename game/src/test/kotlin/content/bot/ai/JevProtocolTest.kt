package content.bot.ai

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class JevProtocolTest {

    private val state = BotState(
        name = "Mika",
        archetype = "prefers gathering and crafting skills",
        played = "about half an hour",
        location = "lumbridge swamp",
        inventory = "nearly full",
        carrying = "bronze pickaxe, copper ore",
        activity = "mine copper rocks at the Lumbridge swamp mine",
        runLength = "a while now",
        skills = mapOf("mining" to "beginner"),
        recent = listOf("mined copper ore"),
        levelled = "mining, a few minutes ago",
    )

    @Test
    fun `Request body carries state, model and every question`() {
        val request = JevRequest(
            bot = "Mika",
            model = "jev-latest",
            state = state,
            questions = mapOf(
                "activity" to Question.Choice("Pick what this player would do next.", mapOf("lumbridge_copper_mining" to "mine copper")),
                "stickiness" to Question.Score("How long would they keep at it?", listOf("a few minutes", "most of an hour")),
                "bank_first" to Question.Noul("Would they bank first?"),
            ),
        )

        val body = Json.read(request.body()) as Map<*, *>
        val questions = body["questions"] as Map<*, *>

        assertEquals("jev-latest", body["model"])
        assertEquals("Mika", (body["state"] as Map<*, *>)["player"])
        assertEquals(setOf("activity", "stickiness", "bank_first"), questions.keys)
        assertEquals("choice", (questions["activity"] as Map<*, *>)["type"])
        assertEquals("score", (questions["stickiness"] as Map<*, *>)["type"])
        assertEquals("noul", (questions["bank_first"] as Map<*, *>)["type"])
        assertEquals(mapOf("lumbridge_copper_mining" to "mine copper"), (questions["activity"] as Map<*, *>)["criteria"])
    }

    @Test
    fun `Score levels are sent as an ordered list`() {
        // The api rejects an object here with a 422, and the response refers to levels by index.
        val request = JevRequest(
            bot = "Mika",
            model = "jev-latest",
            state = state,
            questions = mapOf("stickiness" to Question.Score("How long?", listOf("a few minutes", "most of an hour"))),
        )

        val criteria = ((Json.read(request.body()) as Map<*, *>)["questions"] as Map<*, *>).let {
            (it["stickiness"] as Map<*, *>)["criteria"]
        }

        assertEquals(listOf("a few minutes", "most of an hour"), criteria)
    }

    @Test
    fun `Parses a score response with a legend`() {
        val answers = JevProtocol.parse(
            """
            {
              "model": "jev-1.13.0",
              "answers": {
                "stickiness": {
                  "type": "score",
                  "score": 3.22,
                  "confidence": 0.35,
                  "legend": { "0": "almost immediately", "4": "the rest of their session" },
                  "probabilities": { "2": 0.2, "3": 0.37, "4": 0.43 }
                }
              }
            }
            """.trimIndent(),
        )!!

        assertEquals(3.22, answers["stickiness"]?.score)
        assertEquals(0.35, answers["stickiness"]?.confidence)
    }

    @Test
    fun `Optional state fields are left out rather than sent empty`() {
        val bare = state.copy(carrying = "", activity = "", skills = emptyMap(), recent = emptyList(), levelled = "")
        val fields = bare.fields()

        assertEquals(listOf("player", "archetype", "minutes_played", "location", "inventory"), fields.keys.toList())
    }

    @Test
    fun `Parses a documented response`() {
        val answers = JevProtocol.parse(
            """
            {
              "model": "jev-latest",
              "answers": {
                "activity": {
                  "type": "choice",
                  "choice": "lumbridge_copper_mining",
                  "confidence": 0.87,
                  "probabilities": { "lumbridge_copper_mining": 0.87, "draynor_willow_trees": 0.13 }
                },
                "stickiness": { "type": "score", "score": 1.3, "probabilities": { "1": 0.7, "2": 0.3 } },
                "bank_first": { "type": "noul", "noul": 0.42 }
              }
            }
            """.trimIndent(),
        )!!

        assertEquals("lumbridge_copper_mining", answers["activity"]?.choice)
        assertEquals(0.87, answers["activity"]?.confidence)
        assertEquals(mapOf("lumbridge_copper_mining" to 0.87, "draynor_willow_trees" to 0.13), answers["activity"]?.probabilities)
        assertEquals(1.3, answers["stickiness"]?.score)
        assertEquals(0.42, answers["bank_first"]?.noul)
    }

    @Test
    fun `A missing question leaves the others intact`() {
        val answers = JevProtocol.parse("""{"answers":{"activity":{"choice":"draynor_willow_trees"}}}""")!!

        assertEquals("draynor_willow_trees", answers["activity"]?.choice)
        assertNull(answers["stickiness"])
    }

    @Test
    fun `Malformed bodies return null instead of throwing`() {
        for (body in listOf("", "   ", "not json", "{", "{\"answers\":", "[]", "null", "{\"answers\":{}}", "{\"other\":{}}", "{\"answers\":[1,2]}")) {
            assertNull(JevProtocol.parse(body), "expected null for '$body'")
        }
    }

    @Test
    fun `Non numeric probabilities are dropped rather than failing the answer`() {
        val answers = JevProtocol.parse("""{"answers":{"activity":{"choice":"a","probabilities":{"a":"lots","b":0.5}}}}""")!!

        assertEquals(mapOf("b" to 0.5), answers["activity"]?.probabilities)
    }

    @Test
    fun `Strings with quotes and newlines survive a write and read`() {
        val awkward = """He said "hello" \ then
	stopped"""
        val round = Json.read(Json.write(mapOf("text" to awkward))) as Map<*, *>

        assertEquals(awkward, round["text"])
    }

    @Test
    fun `Request body is valid json for every activity description in the table`() {
        val criteria = (1..40).associate { "activity_$it" to "do the \"thing\" number $it, slowly" }
        val request = JevRequest("Mika", "jev-latest", state, mapOf("activity" to Question.Choice("Pick one.", criteria)))

        assertTrue(Json.read(request.body()) is Map<*, *>)
    }
}
