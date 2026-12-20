package xenonisawesome.switchboard

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import xenonisawesome.switchboard.core.*
import xenonisawesome.switchboard.ui.*

@OptIn(ExperimentalCoroutinesApi::class)
class LogicTest {
    @Before fun setup() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun teardown() { Dispatchers.resetMain() }

    @Test fun daysAreDescribedTheWayPeopleSayThem() {
        assertEquals("Sun–Thu", DayFormat.describe(listOf(7, 1, 2, 3, 4)))
        assertEquals("Mon–Fri", DayFormat.describe(listOf(1, 2, 3, 4, 5)))
        assertEquals("Fri", DayFormat.describe(listOf(5)))
        assertEquals("Mon–Wed, Fri", DayFormat.describe(listOf(5, 1, 2, 3)))
        assertEquals("Every day", DayFormat.describe((1..7).toList()))
        assertEquals("Sat–Mon", DayFormat.describe(listOf(6, 7, 1)))
        assertEquals("No days", DayFormat.describe(emptyList()))
    }

    @Test fun agentPreviewMatchesTheServerStatus() {
        val outside = Availability(true, "Asia/Jerusalem", listOf(Window(listOf(7, 1, 2, 3, 4), "09:00", "18:00")),
            AvailabilityStatus(false, "2026-12-20T21:44:00+02:00", "2026-12-21T09:00:00+02:00", 540))
        val p = AgentPreview.build(outside)
        assertEquals("Sunday 21:44 is outside your hours, so the call is declined at once.", p.sentence)
        assertTrue(p.json.contains("outside_available_hours") && p.json.contains("2026-12-21T09:00:00+02:00") && p.json.contains("540"))
        assertTrue(AgentPreview.build(Availability(false, "UTC", emptyList(), null)).sentence.contains("any time"))
        assertEquals("9h", AgentPreview.formatMinutes(540)); assertEquals("1h 30m", AgentPreview.formatMinutes(90)); assertEquals("45m", AgentPreview.formatMinutes(45))
    }

    @Test fun summaryLine() {
        assertEquals("Any time", availabilitySummary(Availability(false, "UTC", emptyList(), null)))
        assertEquals("Sun–Thu 09:00–18:00 +1 more", availabilitySummary(Availability(true, "UTC", listOf(Window(listOf(7, 1, 2, 3, 4), "09:00", "18:00"), Window(listOf(5), "09:00", "13:00")), null)))
    }

    private class MemStore(override var replies: List<String> = DEFAULT_REPLIES) : ReplyStore

    @Test fun repliesCanBeAddedEditedDeletedAndReordered() {
        val store = MemStore(); val vm = RepliesViewModel(store)
        assertEquals(5, vm.replies.value.size)                                  // five defaults on first run
        assertTrue(vm.add("  On my way.  ")); assertEquals("On my way.", vm.replies.value.last())
        assertFalse(vm.add("   ")); assertFalse(vm.add("x".repeat(301)))
        assertTrue(vm.edit(0, "Busy.")); assertEquals("Busy.", store.replies[0])
        vm.move(0, 1); assertEquals("Busy.", vm.replies.value[1]); vm.move(0, -1); assertEquals("Busy.", vm.replies.value[1])   // can't move past the top
        vm.delete(1); assertEquals(5, vm.replies.value.size); assertFalse(vm.replies.value.contains("Busy."))
        assertEquals(vm.replies.value, store.replies)
    }

    private class FakeRemote(var a: Availability = Availability.default) : AvailabilityRemote {
        override suspend fun load() = a
        override suspend fun save(a: Availability): Availability { this.a = a; return a }
    }

    @Test fun availabilityEditing() {
        val r = FakeRemote(); val vm = AvailabilityViewModel(r)
        vm.load(); assertFalse(vm.state.value.loading)
        vm.setEnabled(true); assertTrue(r.a.enabled)
        assertNull(vm.saveWindow(-1, Window(listOf(1, 2, 3), "22:00", "06:00")))       // windows may cross midnight (A1)
        assertEquals("Pick at least one day.", vm.saveWindow(-1, Window(emptyList(), "09:00", "10:00")))
        assertEquals("Times must look like 09:00.", vm.saveWindow(-1, Window(listOf(1), "9:00", "10:00")))
        assertEquals(1, r.a.windows.size)
        vm.saveWindow(0, Window(listOf(1), "08:00", "09:00")); assertEquals("08:00", r.a.windows[0].start)
        vm.deleteWindow(0); assertTrue(r.a.windows.isEmpty())
        vm.setTimezone("Asia/Jerusalem"); assertEquals("Asia/Jerusalem", r.a.timezone)
    }

    @Test fun timeValidation() {
        assertTrue(TimeText.valid("00:00")); assertTrue(TimeText.valid("23:59"))
        assertFalse(TimeText.valid("24:00")); assertFalse(TimeText.valid("9:00")); assertFalse(TimeText.valid("09:60"))
        assertEquals(1080, TimeText.toMinutes("18:00"))
    }

    @Test fun elapsedFormat() { assertEquals("02:14", formatElapsed(134_000)); assertEquals("00:00", formatElapsed(-5)) }
}
