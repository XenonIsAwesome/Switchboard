package xenonisawesome.switchboard.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.launch
import xenonisawesome.switchboard.SwitchboardApp
import xenonisawesome.switchboard.core.*

private val app get() = SwitchboardApp.get()

/** The main screen: connection, pairings, the Messages inbox with its unread badge, and the way into Settings. */
@Composable
fun HomeScreen(nav: (String) -> Unit) {
    val links by app.secrets.links.collectAsState()
    val messages by app.inbox.messages.collectAsState()
    val changes by app.settings.changes.collectAsState()
    val unread = messages.count { !it.read }
    var up by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(changes, links) { up = if (app.settings.serverUrl.isBlank()) null else app.api.check(links.firstOrNull()) }
    Screen(Modifier.verticalScroll(rememberScrollState()), gap = 14) {
        TopBar("Switchboard", null, 30) { IconBtn(Ic.gear, "Settings", true) { nav("settings") } }
        Card {
            SettingRow(when (up) { true -> "Connected"; false -> "Not connected"; null -> "Not set up" },
                if (links.isEmpty()) "Pair this phone with a call gateway to start receiving agent calls." else "${links.size} ${if (links.size == 1) "gateway" else "gateways"} paired · ${if (app.settings.connectionMode == "persistent") "persistent" else "push"} mode",
                chevron = false, divider = false, trailing = { Box(Modifier.size(10.dp).clip(CircleShape).background(if (up == true) Sb.accent else if (up == false) Sb.decline else Sb.muted)) })
        }
        Card {
            SettingRow("Messages", if (messages.isEmpty()) "Nothing from your agents yet" else "${messages.size} saved", onClick = { nav("messages") }, divider = false, tag = "row_messages", trailing = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (unread > 0) Text(unread.toString(), color = Sb.onAccent, fontSize = 13.sp, fontWeight = FontWeight.Medium, modifier = Modifier.testTag("unread_badge").clip(CircleShape).background(Sb.accent).padding(horizontal = 9.dp, vertical = 3.dp))
                    SbIcon(Ic.chevron, Sb.muted, 20)
                }
            })
        }
        SectionLabel("Paired gateways")
        Card {
            links.forEach { l -> SettingRow(l.name.ifBlank { l.gatewayId }, "Key ${app.crypto.fingerprint(l.gatewayKeyBytes)}", chevron = false) }
            if (links.isEmpty()) SettingRow("No gateways", "Scan the QR code your gateway prints, or open its pairing link.", chevron = false)
            SettingRow("Pair a gateway", null, onClick = { nav("pair") }, divider = false, tag = "row_pair", chevron = false, titleColor = Sb.accent, trailing = { SbIcon(Ic.add, Sb.accent, 20) })
        }
        SecondaryButton("Send a test ring", { app.coordinator.selfTest() }, Modifier.testTag("test_ring"))
        SecondaryButton("Run first-time setup again", { nav("onboarding") })
    }
}

private fun ago(t: Long): String {
    val m = (System.currentTimeMillis() - t) / 60000
    return when { m < 1 -> "now"; m < 60 -> "${m}m ago"; m < 1440 -> "${m / 60}h ago"; else -> "${m / 1440}d ago" }
}

/** The Messages inbox (D8): newest first, unread dot, tap to expand, swipe to delete. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MessagesScreen(openId: String?, onBack: () -> Unit) {
    val messages by app.inbox.messages.collectAsState()
    var expanded by remember { mutableStateOf(openId) }
    LaunchedEffect(openId) { openId?.let { app.inbox.markRead(it) } }
    Screen(gap = 14) {
        TopBar("Messages", onBack) { if (messages.isNotEmpty()) Text("Delete all", color = Sb.decline, fontSize = 15.sp, modifier = Modifier.clickable { app.inbox.deleteAll() }.padding(10.dp).testTag("delete_all")) }
        if (messages.isEmpty()) CenterText("Messages your agents leave after a declined call appear here.", modifier = Modifier.fillMaxWidth().padding(top = 40.dp))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(messages.sortedByDescending { it.receivedAt }, key = { it.id }) { m ->
                val dismiss = rememberSwipeToDismissBoxState(confirmValueChange = { if (it != SwipeToDismissBoxValue.Settled) { app.inbox.delete(m.id); true } else false })
                SwipeToDismissBox(dismiss, backgroundContent = { Box(Modifier.fillMaxSize().clip(RoundedCornerShape(16.dp)).background(Sb.decline).padding(end = 20.dp), contentAlignment = Alignment.CenterEnd) { SbIcon(Ic.trash, Color.White) } }) {
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Sb.surface).border(1.dp, Sb.border, RoundedCornerShape(16.dp))
                        .clickable { expanded = if (expanded == m.id) null else m.id; app.inbox.markRead(m.id) }.padding(14.dp).testTag("message_row"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            HarnessLogo(m.harness, 40)
                            Column(Modifier.weight(1f)) { Text(m.model.ifBlank { "Agent" }, color = Sb.text, fontSize = 16.sp, fontWeight = FontWeight.Medium); Text(m.session, color = Sb.muted, fontSize = 13.sp) }
                            Text(ago(m.receivedAt), color = Sb.muted, fontSize = 13.sp)
                            if (!m.read) Box(Modifier.size(10.dp).clip(CircleShape).background(Sb.accent).testTag("unread_dot"))
                        }
                        Text(m.text, color = Sb.text, fontSize = 15.sp, lineHeight = 21.sp, maxLines = if (expanded == m.id) Int.MAX_VALUE else 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

/** Pairing: scan the QR code or type the text code. Opening a pairing link goes straight to the confirmation screen (P7). */
@Composable
fun PairScreen(onBack: () -> Unit, onOffer: (String) -> Unit) {
    var code by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val scan = rememberLauncherForActivityResult(ScanContract()) { r -> r.contents?.let { if (PairingParser.parse(it) != null) onOffer(it) else error = "That QR code is not a Switchboard pairing code." } }
    Screen(Modifier.verticalScroll(rememberScrollState()), gap = 16) {
        TopBar("Pair a gateway", onBack)
        Text("Run switchboard-gateway pair on the machine where your agents run, then scan the QR code it prints.", color = Sb.muted, fontSize = 15.sp, lineHeight = 21.sp)
        PrimaryButton("Scan QR code", { scan.launch(ScanOptions().setBeepEnabled(false).setOrientationLocked(false).setPrompt("Scan the Switchboard pairing QR code").setDesiredBarcodeFormats(ScanOptions.QR_CODE)) }, modifier = Modifier.testTag("scan"))
        SectionLabel("Or type the text code or paste the pairing link")
        OutlinedTextField(code, { code = it; error = null }, modifier = Modifier.fillMaxWidth().testTag("code_input"), placeholder = { Text("SBP1-…") }, minLines = 3,
            colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Sb.text, unfocusedTextColor = Sb.text, focusedBorderColor = Sb.accent, unfocusedBorderColor = Sb.border, cursorColor = Sb.accent))
        error?.let { Text(it, color = Sb.decline, fontSize = 14.sp) }
        SecondaryButton("Continue", { if (PairingParser.parse(code) != null) onOffer(code) else error = "That is not a valid pairing code or link." }, Modifier.testTag("continue"))
    }
}

/** The confirmation tapped links land on: pairing continues only after Confirm (P7). */
@Composable
fun PairConfirmScreen(raw: String, onCancel: () -> Unit, onDone: () -> Unit) {
    val offer = remember(raw) { PairingParser.parse(raw) }
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    Screen(Modifier.verticalScroll(rememberScrollState()), gap = 16) {
        TopBar("Confirm pairing", onCancel)
        if (offer == null) { Text("This pairing link is not valid.", color = Sb.decline); return@Screen }
        Text("Pair this phone with this gateway? Only continue if you started the pairing yourself.", color = Sb.muted, fontSize = 15.sp, lineHeight = 21.sp)
        Card {
            SettingRow("Gateway", offer.gatewayName.ifBlank { offer.gatewayId }, chevron = false)
            SettingRow("Gateway ID", offer.gatewayId, chevron = false)
            SettingRow("Key fingerprint", app.crypto.fingerprint(offer.gatewayKeyBytes), chevron = false, tag = "fingerprint")
            SettingRow("Server", offer.server, chevron = false, divider = false)
        }
        Text("The fingerprint should match the one your gateway shows. This phone will only trust calls signed by this key.", color = Sb.muted, fontSize = 13.sp)
        error?.let { Text(it, color = Sb.decline, fontSize = 14.sp, modifier = Modifier.testTag("pair_error")) }
        PrimaryButton(if (busy) "Pairing…" else "Confirm", { busy = true; error = null; scope.launch { try { app.pair(offer); onDone() } catch (e: Exception) { error = e.message ?: "Pairing failed"; busy = false } } }, enabled = !busy, modifier = Modifier.testTag("confirm"))
        SecondaryButton("Cancel", onCancel)
    }
}

// ---- first-run walkthrough (B4) -------------------------------------------------------------------------------

private val OEM_MANAGERS = mapOf(
    "xiaomi" to "Xiaomi: open Security > Permissions > Autostart and turn Switchboard on. Also set Battery saver to No restrictions for Switchboard.",
    "redmi" to "Xiaomi: open Security > Permissions > Autostart and turn Switchboard on. Also set Battery saver to No restrictions for Switchboard.",
    "huawei" to "Huawei: open Battery > App launch, set Switchboard to Manage manually and allow auto-launch, secondary launch and run in background.",
    "honor" to "Honor: open Battery > App launch, set Switchboard to Manage manually and allow all three options.",
    "oppo" to "OPPO: open Battery > Switchboard and allow background activity and auto-launch.",
    "realme" to "realme: open Battery > Switchboard and allow background activity and auto-launch.",
    "vivo" to "vivo: open Battery > Background power consumption and allow Switchboard. Turn on Autostart for it.",
    "oneplus" to "OnePlus: open Battery > Battery optimization > Switchboard > Don't optimize, and allow auto-launch.",
    "samsung" to "Samsung: open Battery > Background usage limits and remove Switchboard from Sleeping and Deep sleeping apps.")

@Composable
fun OnboardingScreen(onDone: () -> Unit) {
    val ctx = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    fun notifOk() = Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    fun micOk() = ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    fun fsiOk() = Build.VERSION.SDK_INT < 34 || ctx.getSystemService(android.app.NotificationManager::class.java).canUseFullScreenIntent()
    fun batteryOk() = ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName)
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { refresh++ }
    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { refresh++ }
    val settingsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { refresh++ }
    val oem = OEM_MANAGERS[Build.MANUFACTURER.lowercase()]
    key(refresh) {
        Screen(Modifier.verticalScroll(rememberScrollState()), gap = 14) {
            TopBar("Set up your phone", null, 28)
            Text("A few permissions make sure a call rings reliably, even with the screen off.", color = Sb.muted, fontSize = 15.sp, lineHeight = 21.sp)
            Card {
                Step("Notifications", "Shows the incoming call and messages from agents.", notifOk(), "step_notifications") { notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
                Step("Full-screen calls", "Lets the call screen appear over the lock screen.", fsiOk(), "step_fullscreen") {
                    settingsLauncher.launch(Intent(AndroidSettings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:${ctx.packageName}")))
                }
                Step("Microphone", "So the agent can hear you when you answer.", micOk(), "step_mic") { micLauncher.launch(Manifest.permission.RECORD_AUDIO) }
                Step("Battery", "Exempt Switchboard from battery optimization so calls are not delayed.", batteryOk(), "step_battery") {
                    settingsLauncher.launch(Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}")))
                }
                if (oem != null) Step("${Build.MANUFACTURER} battery manager", oem, null, "step_oem", divider = true) { settingsLauncher.launch(Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))) }
                Step("Smartwatch (optional)", "Calls ring on a connected watch as a notification. If your watch's companion app needs notification access to mirror calls, allow it. Voice always stays on the phone.", null, "step_watch", divider = false) {
                    settingsLauncher.launch(Intent(AndroidSettings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                }
            }
            SecondaryButton("Send a test ring", { app.coordinator.selfTest() }, Modifier.testTag("test_ring"))
            PrimaryButton("Done", { app.settings.onboardingDone = true; onDone() }, modifier = Modifier.testTag("done"))
        }
    }
}

@Composable
private fun Step(title: String, text: String, done: Boolean?, tag: String, divider: Boolean = true, onClick: () -> Unit) {
    SettingRow(title, text, onClick = onClick, divider = divider, tag = tag, trailing = {
        if (done == true) SbIcon(Ic.check, Sb.accent, 22, "Done") else Text(if (done == null) "Open" else "Allow", color = Sb.accent, fontSize = 15.sp, fontWeight = FontWeight.Medium)
    })
}
