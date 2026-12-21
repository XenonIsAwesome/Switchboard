package xenonisawesome.switchboard.ui

import android.app.Activity
import android.content.Intent
import android.media.RingtoneManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.launch
import xenonisawesome.switchboard.SwitchboardApp
import xenonisawesome.switchboard.core.*

private val app get() = SwitchboardApp.get()

@Composable
fun TextEditDialog(title: String, initial: String, hint: String = "", keyboard: KeyboardType = KeyboardType.Text, singleLine: Boolean = true, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var v by remember { mutableStateOf(initial) }
    AlertDialog(onDismissRequest = onDismiss, containerColor = Sb.surface, titleContentColor = Sb.text, title = { Text(title) },
        text = { OutlinedTextField(v, { v = it }, singleLine = singleLine, placeholder = { Text(hint) }, keyboardOptions = KeyboardOptions(keyboardType = keyboard), modifier = Modifier.fillMaxWidth().testTag("dialog_input"),
            colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Sb.text, unfocusedTextColor = Sb.text, focusedBorderColor = Sb.accent, unfocusedBorderColor = Sb.border, cursorColor = Sb.accent)) },
        confirmButton = { TextButton(onClick = { onSave(v) }, modifier = Modifier.testTag("dialog_save")) { Text("Save", color = Sb.accent) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel", color = Sb.muted) } })
}

@Composable
fun SettingsScreen(nav: (String) -> Unit, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val changes by app.settings.changes.collectAsState()
    val links by app.secrets.links.collectAsState()
    var status by remember { mutableStateOf("Checking…") }
    var ok by remember { mutableStateOf(false) }
    var devices by remember { mutableStateOf<Int?>(null) }
    var av by remember { mutableStateOf<Availability?>(null) }
    var dialog by remember { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK) {
            val uri = if (android.os.Build.VERSION.SDK_INT >= 33) r.data?.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI, Uri::class.java)
                else @Suppress("DEPRECATION") r.data?.getParcelableExtra<Uri>(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
            app.settings.ringtoneUri = uri?.toString().orEmpty()
            app.settings.ringtoneTitle = uri?.let { RingtoneManager.getRingtone(ctx, it)?.getTitle(ctx) }.orEmpty()
        }
    }
    LaunchedEffect(changes, links) {
        if (app.settings.serverUrl.isBlank()) { status = "No server set"; ok = false; return@LaunchedEffect }
        val up = app.api.check(links.firstOrNull())
        ok = up
        status = if (!up) "Not connected" else if (links.isEmpty()) "Server reachable · not paired yet" else "Connected · keys verified"
        if (up && links.isNotEmpty()) {
            runCatching { av = app.api.availability(links.first()) }
            runCatching { devices = links.flatMap { app.api.devices(it) }.distinctBy { it.id }.size }
        }
    }
    SettingsContent(SettingsState(app.settings.serverUrl, status, ok, app.settings.deviceName, app.settings.ringtoneTitle, app.settings.bargeIn, app.settings.startOnSpeaker,
        app.settings.connectionMode, availabilitySummary(av), app.settings.replies.size, devices),
        SettingsActions(onBack, nav, { dialog = it }, {
            picker.launch(Intent(RingtoneManager.ACTION_RINGTONE_PICKER).putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_RINGTONE)
                .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true).putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false)
                .putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, if (app.settings.ringtoneUri.isBlank()) null else Uri.parse(app.settings.ringtoneUri)))
        }, { app.settings.bargeIn = it }, { app.settings.startOnSpeaker = it }))
    when (dialog) {
        "server" -> TextEditDialog("Server address", app.settings.serverUrl, "https://switchboard.example.com", KeyboardType.Uri, onDismiss = { dialog = "" }) {
            val t = it.trim().trimEnd('/')
            app.settings.serverUrl = if (t.isNotEmpty() && !t.startsWith("http")) "https://$t" else t; dialog = ""
        }
        "name" -> TextEditDialog("Device name", app.settings.deviceName, onDismiss = { dialog = "" }) {
            if (it.isNotBlank()) { app.settings.deviceName = it; scope.launch { links.forEach { l -> runCatching { app.api.updateDevice(l, name = it.trim()) } } } }; dialog = ""
        }
        "mode" -> AlertDialog(onDismissRequest = { dialog = "" }, containerColor = Sb.surface, titleContentColor = Sb.text, title = { Text("Connection mode") },
            text = { Column {
                listOf("push" to "Push (recommended)\nNo connection while idle, almost no battery use. Needs Google Play Services.", "persistent" to "Persistent\nKeeps a connection open all the time. Works without Google Play Services, uses more battery.").forEach { (k, t) ->
                    Row(Modifier.fillMaxWidth().clickable { app.settings.connectionMode = k; app.applyConnectionMode(); dialog = "" }.padding(vertical = 10.dp).testTag("mode_$k"), verticalAlignment = Alignment.Top) {
                        RadioButton(app.settings.connectionMode == k, null); Spacer(Modifier.width(10.dp)); Text(t, color = Sb.text, fontSize = 15.sp)
                    }
                }
            } }, confirmButton = {}, dismissButton = { TextButton({ dialog = "" }) { Text("Close", color = Sb.muted) } })
    }
}

/** What the Settings screen shows. Kept apart from the app singletons so the screen renders in tests and previews. */
data class SettingsState(val serverUrl: String, val status: String, val connected: Boolean, val deviceName: String, val ringtoneTitle: String, val bargeIn: Boolean,
                         val startOnSpeaker: Boolean, val connectionMode: String, val availability: String, val replyCount: Int, val deviceCount: Int?)

class SettingsActions(val onBack: () -> Unit, val nav: (String) -> Unit, val dialog: (String) -> Unit, val pickRingtone: () -> Unit, val setBargeIn: (Boolean) -> Unit,
                      val setStartOnSpeaker: (Boolean) -> Unit)

/** "Settings" in the design canvas, with the rows the canvas leaves for Start calls on speaker and Connection mode added (B1). */
@Composable
fun SettingsContent(st: SettingsState, a: SettingsActions) {
    Screen(Modifier.verticalScroll(rememberScrollState())) {
        TopBar("Settings", a.onBack, 30)
        SectionLabel("Server")
        Card {
            SettingRow("Server address", st.serverUrl.ifBlank { "Not set" }, onClick = { a.dialog("server") }, tag = "row_server")
            Row(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(if (st.connected) Sb.accent else Sb.decline)); Text(st.status, color = Sb.text, fontSize = 15.sp, modifier = Modifier.testTag("server_status"))
            }
        }
        Spacer(Modifier.height(6.dp)); SectionLabel("This device")
        Card {
            SettingRow("Device name", st.deviceName, onClick = { a.dialog("name") }, tag = "row_name")
            SettingRow("Ringtone", st.ringtoneTitle.ifBlank { "Use my phone ringtone" }, onClick = a.pickRingtone, tag = "row_ringtone")
            SettingRow("Barge-in", "Interrupt the agent by speaking", trailing = { Toggle(st.bargeIn, a.setBargeIn, "Barge-in") })
            SettingRow("Start calls on speaker", "Off by default", trailing = { Toggle(st.startOnSpeaker, a.setStartOnSpeaker, "Start calls on speaker") })
            SettingRow("Connection mode", if (st.connectionMode == "persistent") "Persistent: always connected, uses more battery" else "Push: connects only when a call comes in",
                onClick = { a.dialog("mode") }, divider = false, tag = "row_mode")
        }
        Spacer(Modifier.height(6.dp)); SectionLabel("Calls")
        Card {
            SettingRow("Availability", st.availability, onClick = { a.nav("availability") }, tag = "row_availability")
            SettingRow("Quick replies", "${st.replyCount} messages", onClick = { a.nav("replies") }, tag = "row_replies")
            SettingRow("Devices that can ring", st.deviceCount?.let { "$it ${if (it == 1) "device" else "devices"}" } ?: "…", onClick = { a.nav("devices") }, tag = "row_devices", divider = false)
        }
    }
}

@Composable
fun AvailabilityScreen(nav: (String) -> Unit, onBack: () -> Unit, vm: AvailabilityViewModel) {
    val s by vm.state.collectAsState()
    LaunchedEffect(Unit) { vm.load() }
    var tzDialog by remember { mutableStateOf(false) }
    val a = s.availability
    AvailabilityContent(a, s.error, nav, onBack, { vm.setEnabled(it) }) { tzDialog = true }
    if (tzDialog) TextEditDialog("Time zone", a.timezone, "Asia/Jerusalem", onDismiss = { tzDialog = false }) {
        if (runCatching { java.time.ZoneId.of(it.trim()) }.isSuccess) { vm.setTimezone(it.trim()); tzDialog = false }
    }
}

/** "Availability" in the design canvas: the master switch, the weekly windows and what an agent hears right now (A1, A3). */
@Composable
fun AvailabilityContent(a: Availability, error: String?, nav: (String) -> Unit, onBack: () -> Unit, setEnabled: (Boolean) -> Unit, editZone: () -> Unit) {
    Screen(Modifier.verticalScroll(rememberScrollState()), gap = 14) {
        TopBar("Availability", onBack)
        Card { SettingRow("Decline calls outside these hours", "Agents are told when to call back", divider = false, trailing = { Toggle(a.enabled, setEnabled, "Decline calls outside these hours") }) }
        Text("Windows · ${a.timezone}", color = Sb.muted, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 4.dp).clickable(onClick = editZone).testTag("timezone"))
        Card {
            a.windows.forEachIndexed { i, w -> SettingRow(DayFormat.describe(w.days), null, onClick = { nav("window/$i") }, chevron = false, minHeight = 72, trailing = { Text(DayFormat.window(w), color = Sb.text, fontSize = 16.sp) }, tag = "window_$i") }
            val uncovered = (1..7).filter { d -> a.windows.none { d in it.days } }
            if (a.windows.isNotEmpty() && uncovered.isNotEmpty()) SettingRow(DayFormat.describe(uncovered), null, chevron = false, minHeight = 72, trailing = { Text("Unavailable", color = Sb.muted, fontSize = 16.sp) })
            if (a.windows.isEmpty()) SettingRow("No windows yet", if (a.enabled) "Calls are declined at all times." else "Hours are not enforced.", chevron = false)
            Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).clickable { nav("window/-1") }.padding(horizontal = 16.dp, vertical = 14.dp).testTag("add_window"), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) { SbIcon(Ic.add, Sb.accent, 20); Text("Add window", color = Sb.accent, fontSize = 16.sp) }
        }
        Text("What an agent hears right now", color = Sb.muted, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 4.dp))
        val p = AgentPreview.build(a)
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Sb.surface).border(1.dp, Sb.border, RoundedCornerShape(16.dp)).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(p.sentence, color = Sb.muted, fontSize = 15.sp, lineHeight = 21.sp, modifier = Modifier.testTag("preview_sentence"))
            Text(p.json, color = Sb.accent, fontSize = 13.sp, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(Sb.bg).padding(12.dp).fillMaxWidth())
        }
        error?.let { Text(it, color = Sb.decline, fontSize = 14.sp) }
    }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun WindowEditorScreen(index: Int, vm: AvailabilityViewModel, onDone: () -> Unit) {
    val s by vm.state.collectAsState()
    val existing = s.availability.windows.getOrNull(index)
    var days by remember(existing) { mutableStateOf((existing?.days ?: listOf(1, 2, 3, 4, 5)).toSet()) }
    var start by remember(existing) { mutableStateOf(existing?.start ?: "09:00") }
    var end by remember(existing) { mutableStateOf(existing?.end ?: "18:00") }
    var error by remember { mutableStateOf<String?>(null) }
    var picking by remember { mutableStateOf("") }
    Screen(Modifier.verticalScroll(rememberScrollState()), gap = 16) {
        TopBar(if (existing == null) "Add window" else "Edit window", onDone)
        SectionLabel("Days")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            (1..7).forEach { d ->
                val on = d in days
                Box(Modifier.weight(1f).heightIn(min = 44.dp).clip(RoundedCornerShape(12.dp)).background(if (on) Sb.accent else Sb.surface).border(1.dp, if (on) Sb.accent else Sb.border, RoundedCornerShape(12.dp))
                    .clickable { days = if (on) days - d else days + d }.testTag("day_$d"), contentAlignment = Alignment.Center) { Text(DayFormat.dayName(d).take(3), color = if (on) Sb.onAccent else Sb.text, fontSize = 13.sp, fontWeight = FontWeight.Medium) }
            }
        }
        Card {
            SettingRow("Starts", null, onClick = { picking = "start" }, chevron = false, trailing = { Text(start, color = Sb.text, fontSize = 16.sp) }, tag = "start")
            SettingRow("Ends", if (TimeText.valid(start) && TimeText.valid(end) && TimeText.toMinutes(end) <= TimeText.toMinutes(start)) "The next day" else null, onClick = { picking = "end" }, chevron = false,
                trailing = { Text(end, color = Sb.text, fontSize = 16.sp) }, divider = false, tag = "end")
        }
        error?.let { Text(it, color = Sb.decline, fontSize = 14.sp) }
        PrimaryButton("Save window", { error = vm.saveWindow(index, Window(days.sorted(), start, end)); if (error == null) onDone() }, modifier = Modifier.testTag("save_window"))
        if (existing != null) SecondaryButton("Delete window", { vm.deleteWindow(index); onDone() })
    }
    if (picking.isNotEmpty()) {
        val cur = if (picking == "start") start else end
        val st = rememberTimePickerState(cur.substring(0, 2).toInt(), cur.substring(3, 5).toInt(), true)
        AlertDialog(onDismissRequest = { picking = "" }, containerColor = Sb.surface, text = { TimePicker(st) },
            confirmButton = { TextButton({ val t = TimeText.format(st.hour, st.minute); if (picking == "start") start = t else end = t; picking = "" }) { Text("OK", color = Sb.accent) } },
            dismissButton = { TextButton({ picking = "" }) { Text("Cancel", color = Sb.muted) } })
    }
}

@Composable
fun RepliesScreen(onBack: () -> Unit, vm: RepliesViewModel) {
    val replies by vm.replies.collectAsState()
    var editing by remember { mutableStateOf<Int?>(null) }     // -1 = new
    Screen(Modifier.verticalScroll(rememberScrollState()), gap = 14) {
        TopBar("Quick replies", onBack)
        Text("Sent as a text message when you decline a call. Each device keeps its own list.", color = Sb.muted, fontSize = 14.sp, modifier = Modifier.padding(horizontal = 4.dp))
        Card {
            replies.forEachIndexed { i, r ->
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, top = 6.dp, bottom = 6.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(r, color = Sb.text, fontSize = 16.sp, modifier = Modifier.weight(1f).clickable { editing = i }.padding(vertical = 8.dp).testTag("reply_$i"))
                    IconBtn(Ic.up, "Move up", i > 0) { vm.move(i, -1) }; IconBtn(Ic.down, "Move down", i < replies.size - 1) { vm.move(i, 1) }; IconBtn(Ic.trash, "Delete", true) { vm.delete(i) }
                }
                Divider()
            }
            Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).clickable { editing = -1 }.padding(horizontal = 16.dp, vertical = 14.dp).testTag("add_reply"), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SbIcon(Ic.add, Sb.accent, 20); Text("Add reply", color = Sb.accent, fontSize = 16.sp)
            }
        }
    }
    editing?.let { i ->
        TextEditDialog(if (i < 0) "New reply" else "Edit reply", if (i < 0) "" else replies[i], singleLine = false, onDismiss = { editing = null }) {
            if (if (i < 0) vm.add(it) else vm.edit(i, it)) editing = null
        }
    }
}

@Composable
fun IconBtn(icon: androidx.compose.ui.graphics.vector.ImageVector, desc: String, enabled: Boolean, onClick: () -> Unit) {
    Box(Modifier.size(44.dp).clickable(enabled = enabled, onClick = onClick), contentAlignment = Alignment.Center) { SbIcon(icon, if (enabled) Sb.text else Sb.border, 20, desc) }
}

@Composable
fun DevicesScreen(onBack: () -> Unit) {
    val links by app.secrets.links.collectAsState()
    val scope = rememberCoroutineScope()
    var devices by remember { mutableStateOf<List<Pair<GatewayLink, DeviceInfo>>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var target by remember { mutableStateOf<Pair<GatewayLink, DeviceInfo>?>(null) }
    var tick by remember { mutableIntStateOf(0) }
    var renaming by remember { mutableStateOf<Pair<GatewayLink, DeviceInfo>?>(null) }
    LaunchedEffect(links, tick) {
        try { devices = links.flatMap { l -> app.api.devices(l).map { l to it } }.distinctBy { it.second.id } } catch (e: Exception) { error = "Could not load devices: ${e.message}"; devices = emptyList() }
    }
    Screen(Modifier.verticalScroll(rememberScrollState()), gap = 14) {
        TopBar("Devices that can ring", onBack)
        Text("An agent can ring one of these or all of them. The first to answer wins.", color = Sb.muted, fontSize = 14.sp, modifier = Modifier.padding(horizontal = 4.dp))
        Card {
            devices?.forEach { (l, d) ->
                SettingRow(d.name + if (d.self) " (this phone)" else "", if (d.reachable) "Reachable" else "Offline", onClick = { target = l to d }, tag = "device_${d.id}")
            }
            if (devices?.isEmpty() == true) SettingRow("No devices", "Pair a gateway first.", chevron = false, divider = false)
        }
        error?.let { Text(it, color = Sb.decline, fontSize = 14.sp) }
    }
    target?.let { (l, d) ->
        AlertDialog(onDismissRequest = { target = null }, containerColor = Sb.surface, titleContentColor = Sb.text, textContentColor = Sb.muted, title = { Text(d.name) },
            text = { Text(if (d.self) "Remove this phone from the server and the gateway. You will need to pair again to receive calls." else "Remove this device. It stops ringing at once and the gateway forgets its key.") },
            confirmButton = { TextButton({ scope.launch { runCatching { app.api.removeDevice(l, d.id) }; if (d.self) app.secrets.removeLink(d.id); tick++; target = null } }, modifier = Modifier.testTag("remove_device")) { Text("Remove", color = Sb.decline) } },
            dismissButton = { Row { TextButton({ renaming = target; target = null }, modifier = Modifier.testTag("rename_device")) { Text("Rename", color = Sb.accent) }; TextButton({ target = null }) { Text("Cancel", color = Sb.muted) } } })
    }
    renaming?.let { (l, d) ->
        TextEditDialog("Rename device", d.name, onDismiss = { renaming = null }) { n ->
            if (n.isNotBlank()) scope.launch { runCatching { app.api.renameDevice(l, d.id, n.trim()) }; if (d.self) app.settings.deviceName = n.trim(); tick++ }
            renaming = null
        }
    }
}
