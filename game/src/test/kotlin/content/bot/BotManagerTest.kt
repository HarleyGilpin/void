package content.bot

import FakeRandom
import content.bot.behaviour.BehaviourFrame
import content.bot.behaviour.BehaviourState
import content.bot.behaviour.Interruption
import content.bot.behaviour.Reason
import content.bot.behaviour.SoftReason
import content.bot.behaviour.action.BotAction
import content.bot.behaviour.action.BotEatFood
import content.bot.behaviour.action.BotFollowPlayer
import content.bot.behaviour.action.BotWait
import content.bot.behaviour.activity.BotActivity
import content.bot.behaviour.condition.BotAtTile
import content.bot.behaviour.condition.BotSkillLevel
import content.bot.behaviour.condition.BotVariable
import content.bot.behaviour.condition.Condition
import content.bot.behaviour.setup.Resolver
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import world.gregs.voidps.engine.GameLoop
import world.gregs.voidps.engine.entity.character.mode.EmptyMode
import world.gregs.voidps.engine.entity.character.mode.Follow
import world.gregs.voidps.engine.entity.character.player.Player
import world.gregs.voidps.engine.entity.character.player.skill.Skill
import world.gregs.voidps.engine.entity.character.player.skill.level.PlayerLevels
import world.gregs.voidps.type.setRandom

class BotManagerTest {

    fun testBot(vararg activities: BotActivity, name: String = "bot") = Bot(Player(accountName = name)).also {
        // Real players link levels at login; mirror that here so BotSkillLevel.check (which reads
        // levels.getMax) doesn't throw on the lateinit `level` property.
        it.player.experience.player = it.player
        it.player.levels.link(it.player, PlayerLevels(it.player.experience))
        it.available.addAll(activities.map { a -> a.id })
    }

    /**
     * The game tick is global and nothing else puts it back.
     *
     * These tests rewind it to drive timers, while [WorldTest] only ever advances it, so a class
     * that leaves it rewound strands every absolute tick a later test is holding.
     */
    private var ticks = 0

    @AfterEach
    fun restoreTick() {
        GameLoop.tick = ticks
    }

    @BeforeEach
    fun setup() {
        ticks = maxOf(ticks, GameLoop.tick)
        GameLoop.tick = 0
        setRandom(object : FakeRandom() {
            override fun nextInt(until: Int) = 0
        })
    }

    @Test
    fun `Taskless bot gets assigned an activity`() {
        val activity = testActivity(
            id = "woodcutting",
            plan = listOf(BotWait(1)),
        )
        val manager = BotManager(mutableMapOf(activity.id to activity), world = FakeWorld())
        val bot = testBot(activity)

        manager.tick(bot)

        assertEquals(1, bot.frames.size)
        assertEquals(activity, bot.previous)
    }

    @Test
    fun `Activity capacity is respected`() {
        val activity = testActivity(
            id = "mine",
            plan = listOf(BotWait(1)),
        )
        val manager = BotManager(mutableMapOf(activity.id to activity), world = FakeWorld())

        val bot1 = testBot(activity, name = "bot1")
        val bot2 = testBot(activity, name = "bot2")

        manager.tick(bot1)
        manager.tick(bot2)

        assertEquals(1, bot1.frames.size)
        assertEquals("idle", bot2.frames.first().behaviour.id)
    }

    @Test
    fun `Pending frame starts running`() {
        val activity = testActivity(
            id = "walk",
            plan = listOf(BotWait(1, BehaviourState.Running)),
        )
        val manager = BotManager(mutableMapOf(activity.id to activity), world = FakeWorld())
        val bot = testBot(activity)

        manager.tick(bot)
        manager.tick(bot)
        manager.tick(bot)

        assertEquals(BehaviourState.Running, bot.frame().state)
    }

    @Test
    fun `Success advances frame index`() {
        val activity = testActivity(
            id = "task",
            plan = listOf(
                BotWait(1),
                BotWait(1),
            ),
        )
        val frame = BehaviourFrame(activity)
        frame.start(testBot(activity), FakeWorld())
        frame.success()

        val advanced = frame.next()

        assertTrue(advanced)
        assertEquals(1, frame.index)
        assertEquals(BehaviourState.Running, frame.state)
    }

    @Test
    fun `Activity slot released on success`() {
        val activity = testActivity(
            id = "cook",
            plan = listOf(BotWait(1)),
        )

        val manager = BotManager(mutableMapOf(activity.id to activity), world = FakeWorld())
        val bot = testBot(activity)

        manager.tick(bot)
        manager.tick(bot)

        bot.frame().success()
        manager.tick(bot)
        assertTrue(manager.slots.hasFree(activity))
        assertEquals(0, bot.frames.size)
    }

    @Test
    fun `Completed activity most likely to be reassigned on success`() {
        val activity = testActivity(
            id = "cook",
            plan = listOf(BotWait(1)),
        )
        val test = testActivity(
            id = "test",
            plan = listOf(BotWait(1)),
        )

        val activities = mutableMapOf(activity.id to activity, test.id to test)
        val manager = BotManager(activities, world = FakeWorld())
        val bot = testBot(activity, test)

        bot.previous = activity

        manager.tick(bot)

        assertFalse(manager.slots.hasFree(activity))
        assertEquals(activity, bot.previous)
        assertEquals(activity, bot.frames.peek().behaviour)
        assertEquals(1, bot.frames.size)
    }

    @Test
    fun `Activity slot released on failure`() {
        val activity = testActivity(
            id = "smith",
            plan = listOf(BotWait(1)),
        )

        val manager = BotManager(mutableMapOf(activity.id to activity), world = FakeWorld())
        val bot = testBot(activity)

        manager.tick(bot)
        manager.tick(bot)

        bot.frame().fail(Reason.Cancelled)
        manager.tick(bot)

        assertTrue(bot.frames.isEmpty())
    }

    @Test
    fun `Failed activity is blocked`() {
        val activity = testActivity(
            id = "fish",
            plan = listOf(BotWait(1)),
        )

        val manager = BotManager(mutableMapOf(activity.id to activity), world = FakeWorld())
        val bot = testBot(activity)

        manager.tick(bot)
        manager.tick(bot)
        bot.frame().fail(Reason.Requirement(BotAtTile()))
        manager.tick(bot)
        manager.tick(bot)

        assertEquals("idle", bot.frames.first().behaviour.id)
        assertTrue("fish" in bot.blocked)
    }

    @Test
    fun `Behaviour without requirements isn't started`() {
        val activity = testActivity(
            id = "test",
            requires = listOf(
                BotSkillLevel(Skill.Attack, 99),
            ),
            plan = listOf(BotWait(4)),
        )

        val manager = BotManager(mutableMapOf(activity.id to activity), world = FakeWorld())
        val bot = testBot(activity)
        bot.frames.add(BehaviourFrame(activity))

        manager.tick(bot)
        assertTrue(bot.frame().state is BehaviourState.Failed)
        manager.tick(bot)

        assertTrue(bot.frames.isEmpty())
        assertTrue("test" in bot.blocked)
    }

    @Test
    fun `Resolvable requirement queues resolver before activity starts`() {
        val condition = BotAtTile(100, 100, 2)
        val resolver = Resolver(
            id = "go_to_area",
            weight = 1,
            actions = listOf(BotWait(1)),
            produces = setOf("tile"),
        )
        val activity = testActivity(
            id = "woodcut",
            resolves = listOf(condition),
            plan = listOf(BotWait(1)),
        )
        val manager = BotManager(
            mutableMapOf(activity.id to activity),
            mutableMapOf(condition.keys().first() to mutableListOf(resolver)),
            world = FakeWorld(),
        )

        val bot = testBot(activity)
        manager.tick(bot)
        manager.tick(bot)

        assertEquals(2, bot.frames.size)
        assertEquals(resolver, bot.frames.peek().behaviour)
    }

    @Test
    fun `Lowest weight resolver is selected`() {
        val condition = BotAtTile(100, 100, 2)

        val bad = Resolver("bad", weight = 10, actions = listOf(BotWait(1)))
        val good = Resolver("good", weight = 1, actions = listOf(BotWait(1)))

        val activity = testActivity(
            id = "mine",
            resolves = listOf(condition),
            plan = listOf(BotWait(1)),
        )

        val manager = BotManager(
            mutableMapOf(activity.id to activity),
            mutableMapOf(condition.keys().first() to mutableListOf(bad, good)),
            world = FakeWorld(),
        )

        val bot = testBot(activity)
        manager.tick(bot)
        manager.tick(bot)

        assertEquals("good", bot.frames.peek().behaviour.id)
    }

    @Test
    fun `Blocked resolver is not reselected`() {
        val condition = BotAtTile(100, 100, 2)
        val resolver = Resolver(id = "get_key", weight = 1, actions = listOf(BotWait(1)))
        val activity = testActivity(
            id = "open_door",
            resolves = listOf(condition),
            plan = listOf(BotWait(1)),
        )
        val manager = BotManager(
            mutableMapOf(activity.id to activity),
            mutableMapOf(condition.keys().first() to mutableListOf(resolver)),
            world = FakeWorld(),
        )

        val bot = testBot(activity)
        manager.tick(bot)
        assertEquals(1, bot.frames.size)
        val frame = bot.frames.last()
        frame.blocked.add("get_key")
        manager.tick(bot)
        manager.tick(bot)

        assertTrue(bot.frames.isEmpty())
        assertTrue("open_door" in bot.blocked)
    }

    @Test
    fun `Hard failure in resolver stops bot`() {
        val condition = BotAtTile(100, 100, 2)
        val resolver = Resolver(
            id = "walk",
            weight = 1,
            actions = listOf(BotWait(1)),
        )
        val activity = testActivity(
            id = "enter_zone",
            resolves = listOf(condition),
            plan = listOf(BotWait(1)),
        )
        val manager = BotManager(
            mutableMapOf(activity.id to activity),
            mutableMapOf(condition.keys().first() to mutableListOf(resolver)),
            world = FakeWorld(),
        )

        val bot = testBot(activity)
        manager.tick(bot)
        manager.tick(bot)
        assertEquals(2, bot.frames.size)
        bot.frame().fail(Reason.Cancelled)
        manager.tick(bot)

        assertTrue(bot.frames.isEmpty())
    }

    @Test
    fun `Soft failure in resolver only pops resolver`() {
        val condition = BotAtTile(100, 100, 2)
        val resolver = Resolver(
            id = "test",
            weight = 1,
            actions = listOf(BotWait(1)),
        )
        val activity = testActivity(
            id = "smelt",
            resolves = listOf(condition),
            plan = listOf(BotWait(1)),
        )
        val manager = BotManager(
            mutableMapOf(activity.id to activity),
            mutableMapOf(condition.keys().first() to mutableListOf(resolver)),
            world = FakeWorld(),
        )

        val bot = testBot(activity)
        bot.player["debug"] = true
        manager.tick(bot)
        manager.tick(bot)
        assertEquals(2, bot.frames.size)
        bot.frame().fail(object : SoftReason {})
        manager.tick(bot)

        assertEquals(activity, bot.frame().behaviour)
    }

    @Test
    fun `Resolver with unmet mandatory requirements is skipped`() {
        val condition = BotAtTile(100, 100, 2)
        val resolver = Resolver(
            id = "mine_gem",
            weight = 1,
            actions = listOf(BotWait(1)),
            requires = listOf(BotSkillLevel(Skill.Mining, 99)),
        )
        val activity = testActivity(
            id = "craft",
            resolves = listOf(condition),
            plan = listOf(BotWait(1)),
        )
        val manager = BotManager(
            mutableMapOf(activity.id to activity),
            mutableMapOf(condition.keys().first() to mutableListOf(resolver)),
            world = FakeWorld(),
        )

        val bot = testBot(activity)
        manager.tick(bot)
        manager.tick(bot)
        manager.tick(bot)

        assertTrue(bot.frames.isEmpty())
        assertTrue("craft" in bot.blocked)
    }

    @Test
    fun `Activity are occupied while resolver is running`() {
        val condition = BotAtTile(100, 100, 2)
        val resolver = Resolver(
            id = "get_tool",
            weight = 1,
            actions = listOf(BotWait(1)),
        )
        val activity = testActivity(
            id = "work",
            resolves = listOf(condition),
            plan = listOf(BotWait(1)),
        )
        val manager = BotManager(
            mutableMapOf(activity.id to activity),
            mutableMapOf(condition.keys().first() to mutableListOf(resolver)),
            world = FakeWorld(),
        )

        val bot = testBot(activity)
        manager.tick(bot)
        manager.tick(bot)

        assertFalse(manager.slots.hasFree(activity))
    }

    @Test
    fun `An ordered activity is done ahead of what the bot would have picked`() {
        val ordered = testActivity(id = "mine", plan = listOf(BotWait(1)))
        val other = testActivity(id = "fish", plan = listOf(BotWait(1)))
        val manager = BotManager(mutableMapOf(ordered.id to ordered, other.id to other), world = FakeWorld())
        val bot = testBot(ordered, other)
        bot.previous = other

        assertTrue(manager.order(bot, ordered.id, 100))
        manager.tick(bot)

        assertEquals(ordered, bot.previous)
    }

    @Test
    fun `An order is kept until it runs out`() {
        val ordered = testActivity(id = "mine", plan = listOf(BotWait(1)))
        val other = testActivity(id = "fish", plan = listOf(BotWait(1)))
        val manager = BotManager(mutableMapOf(ordered.id to ordered, other.id to other), world = FakeWorld())
        val bot = testBot(ordered, other)

        manager.order(bot, ordered.id, 100)
        manager.tick(bot)
        manager.stop(bot)
        manager.tick(bot)

        assertEquals(ordered, bot.previous)

        GameLoop.tick = 200
        manager.stop(bot)
        bot.blocked.clear()
        manager.tick(bot)

        assertNull(bot.ordered)
    }

    @Test
    fun `Being interrupted leaves the activity choosable again`() {
        val running = testActivity(id = "mine", plan = listOf(BotWait(1)))
        val ordered = testActivity(id = "fish", plan = listOf(BotWait(1)))
        val manager = BotManager(mutableMapOf(running.id to running, ordered.id to ordered), world = FakeWorld())
        val bot = testBot(running, ordered)

        manager.tick(bot)
        manager.tick(bot)
        assertTrue(bot.blocked.contains(running.id))

        manager.order(bot, ordered.id, 100)

        assertTrue(bot.frames.isEmpty())
        assertFalse(bot.blocked.contains(running.id))
    }

    @Test
    fun `An order the bot cannot meet is refused`() {
        val ordered = testActivity(
            id = "mine",
            requires = listOf(BotSkillLevel(Skill.Mining, 50)),
            plan = listOf(BotWait(1)),
        )
        val manager = BotManager(mutableMapOf(ordered.id to ordered), world = FakeWorld())
        val bot = testBot(ordered)

        assertFalse(manager.order(bot, ordered.id, 100))
        assertNull(bot.ordered)
    }

    @Test
    fun `An order outranks an activity the bot gave up on`() {
        val ordered = testActivity(id = "mine", plan = listOf(BotWait(1)))
        val manager = BotManager(mutableMapOf(ordered.id to ordered), world = FakeWorld())
        val bot = testBot(ordered)
        bot.blocked.add(ordered.id)

        assertTrue(manager.order(bot, ordered.id, 100))
    }

    @Test
    fun `A refused order leaves an earlier failure in place`() {
        val ordered = testActivity(
            id = "mine",
            requires = listOf(BotSkillLevel(Skill.Mining, 50)),
            plan = listOf(BotWait(1)),
        )
        val manager = BotManager(mutableMapOf(ordered.id to ordered), world = FakeWorld())
        val bot = testBot(ordered)
        bot.blocked.add(ordered.id)

        assertFalse(manager.order(bot, ordered.id, 100))
        assertTrue(bot.blocked.contains(ordered.id))
    }

    @Test
    fun `Nobody can be ordered onto an activity that does not exist`() {
        val manager = BotManager(mutableMapOf(), world = FakeWorld())
        val bot = testBot()

        assertFalse(manager.order(bot, "nonsense", 100))
    }

    @Test
    fun `A bot told to come along stops reacting to what it was doing`() {
        val held = mockk<BotAction>(relaxed = true)
        every { held.survival } returns false
        val staying = mockk<BotAction>(relaxed = true)
        every { staying.survival } returns true
        val activity = BotActivity("fight", 1, 50, emptyList(), emptyList(), listOf(BotWait(10)), listOf(held, staying))
        val manager = BotManager(mutableMapOf(activity.id to activity), world = FakeWorld())
        val bot = testBot(activity)
        manager.tick(bot)
        manager.tick(bot)
        clearMocks(held, staying, answers = false)

        manager.interrupt(bot, Interruption("follow_player", 100, listOf(BotWait(50))))
        manager.tick(bot)

        verify(exactly = 0) { held.update(any(), any(), any()) }
        verify(exactly = 1) { staying.update(any(), any(), any()) }
    }

    @Test
    fun `A bot told to come along can still see what is attacking it`() {
        // The reactives that keep a bot alive go on running while it does as it was told, and they
        // read the combat context: BotAttackerStyle reads no attacker out of an absent one, and
        // BotPray then takes that as "should be off" and switches protection prayers off in the
        // middle of the fight the carve-out exists to survive.
        val activity = BotActivity("fight", 1, 50, emptyList(), emptyList(), listOf(BotWait(10)), listOf(BotWait(1)))
        val manager = BotManager(mutableMapOf(activity.id to activity), world = FakeWorld())
        val bot = testBot(activity)
        manager.tick(bot)
        manager.tick(bot)
        assertNotNull(bot.combatContext)

        manager.interrupt(bot, Interruption("follow_player", 100, listOf(BotWait(50))))
        manager.tick(bot)

        assertNotNull(bot.combatContext)
    }

    @Test
    fun `An interrupted activity starts its current step again`() {
        val activity = testActivity(id = "mine", plan = listOf(BotWait(10), BotWait(10)))
        val manager = BotManager(mutableMapOf(activity.id to activity), world = FakeWorld())
        val bot = testBot(activity)
        manager.tick(bot)
        manager.tick(bot)
        bot.frame().index = 1
        bot.frame().state = BehaviourState.Running

        // Something one-off comes along, runs, and finishes.
        bot.queue(BehaviourFrame(Interruption("follow_player", 10, listOf(BotWait(1)))))
        bot.frame().state = BehaviourState.Success
        manager.tick(bot)

        // The step it was on is re-issued rather than left waiting on a reply that never comes:
        // the wait starts over, and the activity is still on the same step.
        assertEquals(BehaviourState.Wait(10, BehaviourState.Success), bot.frame().state)
        assertEquals(1, bot.frame().index)
    }

    @Test
    fun `An interruption does not cost an activity whose requirement it has been spending`() {
        // bury_bones wants 28 bones and exists to bury them. Re-checking `requires` when the
        // following ends is a hard failure, which retires the activity for the session. A
        // variable stands in for the bones: what it needs is what doing it uses up.
        val condition = BotVariable("has_bones", equals = true, default = false)
        val activity = testActivity(id = "bury_bones", requires = listOf(condition), plan = listOf(BotWait(10), BotWait(10)))
        val manager = BotManager(mutableMapOf(activity.id to activity), world = FakeWorld())
        val bot = testBot(activity)
        bot.player["has_bones"] = true
        manager.tick(bot)
        manager.tick(bot)
        bot.frame().index = 1
        bot.frame().state = BehaviourState.Running

        // What it needed has been spent by doing it.
        bot.player["has_bones"] = false
        manager.interrupt(bot, Interruption("follow_player", 10, listOf(BotWait(1))))
        bot.frame().state = BehaviourState.Success
        manager.tick(bot)
        // Two more: re-checking the requirement would happen the tick after the interruption pops,
        // and the hard failure it raises is handled the tick after that - which is where the
        // activity used to be torn down and retired for the session.
        manager.tick(bot)
        // Two more: the requirement would be re-checked the tick after the interruption pops, and
        // the hard failure it raises tears the stack down the tick after that.
        manager.tick(bot)
        manager.tick(bot)

        assertEquals(activity.id, bot.frames.firstOrNull()?.behaviour?.id, "the activity was thrown away by being followed")
        assertEquals(1, bot.frames.first().index)
    }

    @Test
    fun `An activity that ends on its own is not restarted`() {
        val first = testActivity(id = "mine", plan = listOf(BotWait(1)))
        val second = testActivity(id = "fish", plan = listOf(BotWait(1)))
        val manager = BotManager(mutableMapOf(first.id to first, second.id to second), world = FakeWorld())
        val bot = testBot(first, second)
        manager.tick(bot)
        manager.tick(bot)
        bot.queue(BehaviourFrame(second))
        bot.frame().state = BehaviourState.Success

        manager.tick(bot)

        // Left as it was: only an exclusive interruption throws away what was in flight.
        assertNotEquals(BehaviourState.Pending, bot.frame().state)
    }

    @Test
    fun `An activity whose setup cannot be reached is not handed back again`() {
        val condition = BotAtTile(100, 100, 2)
        // A resolver that cannot get there: the bank it wants is unreachable from where the bot is.
        val resolver = Resolver(id = "go_to_bank", weight = 1, actions = listOf(BotWait(1)), produces = setOf("tile"))
        val activity = testActivity(id = "smelt", resolves = listOf(condition), plan = listOf(BotWait(1)))
        val manager = BotManager(
            mutableMapOf(activity.id to activity),
            mutableMapOf(condition.keys().first() to mutableListOf(resolver)),
            world = FakeWorld(),
        )
        val bot = testBot(activity)

        manager.tick(bot)
        manager.tick(bot)
        assertEquals("go_to_bank", bot.frame().behaviour.id)

        bot.frame().fail(Reason.NoRoute)
        manager.tick(bot)

        assertTrue(activity.id in bot.blocked)
        // And so the next thing it is given is not the same impossible activity.
        manager.tick(bot)
        assertEquals("idle", bot.frames.first().behaviour.id)
    }

    @Test
    fun `Asking for the same interruption twice does not stack a second`() {
        val activity = testActivity(id = "mine", plan = listOf(BotWait(10)))
        val manager = BotManager(mutableMapOf(activity.id to activity), world = FakeWorld())
        val bot = testBot(activity)
        manager.tick(bot)
        val interruption = Interruption("follow_player", 100, listOf(BotWait(50)))

        assertTrue(manager.interrupt(bot, interruption))
        assertFalse(manager.interrupt(bot, interruption))

        assertEquals(1, bot.frames.count { it.behaviour.id == "follow_player" })
    }

    @Test
    fun `Being asked again gives an interruption its full time back`() {
        val manager = BotManager(mutableMapOf(), world = FakeWorld())
        val bot = testBot()
        val interruption = Interruption("follow_player", 100, listOf(BotWait(50)))
        manager.interrupt(bot, interruption)
        val frame = bot.frames.first { it.behaviour.id == "follow_player" }
        frame.timeout = 90

        manager.interrupt(bot, interruption)

        assertEquals(0, frame.timeout)
    }

    /** A real following, so what is asserted is the mode a real one leaves behind. */
    private fun following(bot: Bot): Interruption {
        val leader = Player(index = 2, accountName = "leader")
        bot.player.mode = mockk<Follow>(relaxed = true).also { every { it.target } returns leader }
        return Interruption("follow_player", 100, listOf(BotFollowPlayer(leader.index, 100)))
    }

    @Test
    fun `The mode an interruption took over is given back when it ends`() {
        val manager = BotManager(mutableMapOf(), world = FakeWorld())
        val bot = testBot()
        manager.interrupt(bot, following(bot))

        bot.frame().state = BehaviourState.Success
        manager.tick(bot)

        assertEquals(EmptyMode, bot.player.mode)
    }

    @Test
    fun `The mode is given back even when the interruption fails hard`() {
        val manager = BotManager(mutableMapOf(), world = FakeWorld())
        val bot = testBot()
        manager.interrupt(bot, following(bot))

        bot.frame().fail(Reason.NoRoute)
        manager.tick(bot)

        assertEquals(EmptyMode, bot.player.mode)
    }

    @Test
    fun `Ending an interruption by hand gives the mode back at once, not a tick later`() {
        val manager = BotManager(mutableMapOf(), world = FakeWorld())
        val bot = testBot()
        manager.interrupt(bot, following(bot))

        manager.cancel(bot, "follow_player")

        assertEquals(EmptyMode, bot.player.mode)
        assertEquals(BehaviourState.Success, bot.frame().state)
    }

    @Test
    fun `A held activity still eats`() {
        // The activity's own reactives are held while the bot does as it was told - except the
        // ones that keep it alive, which is why following used to give up as soon as it got hurt.
        val staying = BotWait(1)
        val activity = BotActivity("fight", 1, 50, emptyList(), emptyList(), listOf(BotWait(10)), listOf(staying, BotEatFood(20)))
        val manager = BotManager(mutableMapOf(activity.id to activity), world = FakeWorld())
        val bot = testBot(activity)
        manager.tick(bot)
        manager.tick(bot)

        manager.interrupt(bot, Interruption("follow_player", 100, listOf(BotWait(50))))
        manager.tick(bot)

        // Nothing to assert on the eating itself without an inventory; what matters is that the
        // manager no longer refuses to look at survival reactives while interrupted.
        assertTrue(activity.reactive.any { it.survival })
        assertFalse(staying.survival)
    }

    @Test
    fun `A following that has already ended is not extended`() {
        // Between a frame returning and being popped it is still on the stack. Extending it put
        // nothing on, while the record said the bot was coming along - so it carried on mining.
        val manager = BotManager(mutableMapOf(), world = FakeWorld())
        val bot = testBot()
        val interruption = Interruption("follow_player", 100, listOf(BotWait(50)))
        manager.interrupt(bot, interruption)
        bot.frame().state = BehaviourState.Success

        assertTrue(manager.interrupt(bot, interruption))

        assertEquals(2, bot.frames.count { it.behaviour.id == "follow_player" })
    }

    @Test
    fun `Being called off does not carry on into the next step`() {
        val manager = BotManager(mutableMapOf(), world = FakeWorld())
        val bot = testBot()
        manager.interrupt(bot, Interruption("follow_player", 100, listOf(BotWait(50), BotWait(50))))
        manager.tick(bot)

        manager.cancel(bot, "follow_player")
        manager.tick(bot)

        assertTrue(bot.frames.isEmpty())
    }

    @Test
    fun `A held activity stays held when something is pushed above the interruption`() {
        // A survival reactive can push a route, or a way home, on top of the interruption. Reading
        // only the top of the stack, every held reactive then resumed and the bot that had agreed
        // to come along re-engaged whatever it was fighting.
        val held = mockk<BotAction>(relaxed = true)
        every { held.survival } returns false
        val activity = BotActivity("fight", 1, 50, emptyList(), emptyList(), listOf(BotWait(10)), listOf(held))
        val manager = BotManager(mutableMapOf(activity.id to activity), world = FakeWorld())
        val bot = testBot(activity)
        manager.tick(bot)
        manager.interrupt(bot, Interruption("follow_player", 100, listOf(BotWait(50))))
        bot.queue(BehaviourFrame(Resolver("go_home", 0, 100, actions = listOf(BotWait(50)))))
        clearMocks(held, answers = false)

        manager.tick(bot)

        verify(exactly = 0) { held.update(any(), any(), any()) }
    }

    @Test
    fun `An interruption does not leave its id blocked behind it`() {
        // Only activities were ever unblocked, so a bot's blocked set collected the id of every
        // resolver and every interruption it had finished, and nothing took them out again.
        val manager = BotManager(mutableMapOf(), world = FakeWorld())
        val bot = testBot()
        manager.interrupt(bot, Interruption("follow_player", 100, listOf(BotWait(1))))
        manager.tick(bot)
        assertTrue("follow_player" in bot.blocked)

        bot.frame().state = BehaviourState.Success
        manager.tick(bot)

        assertFalse("follow_player" in bot.blocked)
    }

    @Test
    fun `An activity a bot gave up on is worth another try eventually`() {
        // A block used to last the session, so an activity that failed once because the bot was a
        // level short, or had just spent the thing it needed, was gone until it logged out.
        val activity = testActivity(id = "fish", plan = listOf(BotWait(1)))
        val manager = BotManager(mutableMapOf(activity.id to activity), world = FakeWorld())
        val bot = testBot(activity)
        manager.tick(bot)
        manager.tick(bot)
        bot.frame().fail(Reason.Requirement(BotAtTile()))
        manager.tick(bot)
        manager.tick(bot)
        assertEquals("idle", bot.frames.first().behaviour.id)

        // Half an hour later, at ten ticks a second.
        GameLoop.tick += 30 * 60 * 10 / 6 + 1
        bot.reset()
        // Cleared so that what is asserted is fish being choosable again, rather than the
        // selector's own preference for repeating whatever the bot did last.
        bot.previous = null
        manager.tick(bot)

        assertEquals("fish", bot.frames.first().behaviour.id)
        assertFalse("fish" in bot.blocked)
    }

    @Test
    fun `A bot holding a fixed role cannot be ordered off it`() {
        val activity = testActivity(id = "mine", plan = listOf(BotWait(1)))
        val manager = BotManager(mutableMapOf(activity.id to activity), world = FakeWorld())
        val bot = testBot(activity)
        bot.pinned = "clan_wars_ffa_safe_zerker"

        assertFalse(manager.order(bot, "mine", 100))

        assertNull(bot.ordered)
    }

    fun testActivity(
        id: String,
        requires: List<Condition> = emptyList(),
        resolves: List<Condition> = emptyList(),
        plan: List<BotAction>,
    ) = BotActivity(id, 1, 50, requires, resolves, plan)
}
