package xenonisawesome.switchboard.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject
import xenonisawesome.switchboard.core.Availability
import xenonisawesome.switchboard.core.Window
import java.time.OffsetDateTime
import java.time.format.TextStyle
import java.util.Locale

/** "Sun–Thu", "Mon–Wed, Fri", "Every day": windows are written the way people say them. ISO days: 1 = Monday ... 7 = Sunday. */
object DayFormat {
    private val names = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")

    fun describe(days: Collection<Int>): String {
        val set = days.filter { it in 1..7 }.toSet()
        if (set.isEmpty()) return "No days"
        if (set.size == 7) return "Every day"
        val runs = mutableListOf<Pair<Int, Int>>()
        val starts = set.filter { ((it + 5) % 7 + 1) !in set }       // days whose previous day is not selected
        for (s in starts.sortedBy { it - 1 }) {                 // Monday-first order, so "Sun–Thu" sorts after "Fri" runs naturally
            var e = s
            while (((e % 7) + 1) in set) e = (e % 7) + 1
            runs += s to e
        }
        return runs.joinToString(", ") { (a, b) -> if (a == b) names[a - 1] else "${names[a - 1]}–${names[b - 1]}" }
    }

    fun window(w: Window) = "${w.start}–${w.end}"
    fun dayName(day: Int) = names[day - 1]
}

object TimeText {
    private val re = Regex("^([01]\\d|2[0-3]):[0-5]\\d$")
    fun valid(s: String) = re.matches(s)
    fun toMinutes(s: String) = s.substring(0, 2).toInt() * 60 + s.substring(3, 5).toInt()
    fun format(h: Int, m: Int) = "%02d:%02d".format(h, m)
}

/** The "What an agent hears right now" card: the sentence and the exact JSON an agent receives (A3). */
object AgentPreview {
    data class Preview(val sentence: String, val json: String)

    fun build(a: Availability): Preview {
        val st = a.status
        if (!a.enabled || st == null || st.availableNow) {
            val left = st?.availableForMinutes
            return Preview(if (!a.enabled) "Hours are not enforced, so the phone rings at any time." else "You are inside your hours, so the phone rings." +
                (left?.let { " That lasts another ${formatMinutes(it)}." } ?: ""),
                JSONObject().put("available_now", true).put("available_for_minutes", left ?: JSONObject.NULL).toString(2))
        }
        val now = runCatching { OffsetDateTime.parse(st.now) }.getOrNull()
        val whenText = now?.let { it.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH) + " " + "%02d:%02d".format(it.hour, it.minute) } ?: "Right now"
        val json = JSONObject().put("status", "unavailable").put("reason", "outside_available_hours")
            .put("next_available_at", st.nextAvailableAt ?: JSONObject.NULL).put("available_for_minutes", st.availableForMinutes ?: JSONObject.NULL).put("now", st.now)
        return Preview("$whenText is outside your hours, so the call is declined at once.", json.toString(2))
    }

    fun formatMinutes(m: Int): String = if (m >= 60) (m / 60).toString() + "h" + (if (m % 60 != 0) " ${m % 60}m" else "") else "${m}m"
}

/** Summary line shown under "Availability" in Settings. */
fun availabilitySummary(a: Availability?): String = when {
    a == null -> "…"
    !a.enabled -> "Any time"
    a.windows.isEmpty() -> "Never"
    else -> a.windows.first().let { DayFormat.describe(it.days) + " " + DayFormat.window(it) } + if (a.windows.size > 1) " +${a.windows.size - 1} more" else ""
}

// --- saved replies (D3) ----------------------------------------------------------------------------------------

interface ReplyStore { var replies: List<String> }

class RepliesViewModel(private val store: ReplyStore) : ViewModel() {
    companion object { const val MAX = 300 }
    private val _replies = MutableStateFlow(store.replies)
    val replies: StateFlow<List<String>> = _replies

    private fun commit(l: List<String>) { store.replies = l; _replies.value = l }

    fun add(text: String): Boolean { val t = text.trim(); if (t.isEmpty() || t.length > MAX) return false; commit(_replies.value + t); return true }
    fun edit(i: Int, text: String): Boolean {
        val t = text.trim(); if (t.isEmpty() || t.length > MAX || i !in _replies.value.indices) return false
        commit(_replies.value.toMutableList().also { it[i] = t }); return true
    }
    fun delete(i: Int) { if (i in _replies.value.indices) commit(_replies.value.filterIndexed { n, _ -> n != i }) }
    fun move(i: Int, delta: Int) {
        val j = i + delta
        if (i !in _replies.value.indices || j !in _replies.value.indices) return
        commit(_replies.value.toMutableList().also { val x = it[i]; it[i] = it[j]; it[j] = x })
    }
}

// --- availability editing (A1, A2) --------------------------------------------------------------------------------

interface AvailabilityRemote {
    suspend fun load(): Availability
    suspend fun save(a: Availability): Availability
}

class AvailabilityViewModel(private val remote: AvailabilityRemote) : ViewModel() {
    data class State(val availability: Availability = Availability.default, val loading: Boolean = true, val error: String? = null)
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    fun load() = viewModelScope.launch {
        _state.value = try { State(remote.load(), false) } catch (e: Exception) { State(_state.value.availability, false, "Could not load: ${e.message}") }
    }

    private fun push(next: Availability) = viewModelScope.launch {
        _state.update { it.copy(availability = next, error = null) }
        try { _state.update { State(remote.save(next), false) } } catch (e: Exception) { _state.update { it.copy(error = "Could not save: ${e.message}") } }
    }

    fun setEnabled(on: Boolean) = push(_state.value.availability.copy(enabled = on))
    fun setTimezone(tz: String) = push(_state.value.availability.copy(timezone = tz))

    /** Index -1 adds a window. Returns an error text, or null when saved. */
    fun saveWindow(index: Int, w: Window): String? {
        if (w.days.isEmpty()) return "Pick at least one day."
        if (!TimeText.valid(w.start) || !TimeText.valid(w.end)) return "Times must look like 09:00."
        val list = _state.value.availability.windows.toMutableList()
        if (index in list.indices) list[index] = w else list.add(w)
        push(_state.value.availability.copy(windows = list))
        return null
    }

    fun deleteWindow(index: Int) { push(_state.value.availability.copy(windows = _state.value.availability.windows.filterIndexed { i, _ -> i != index })) }
}
