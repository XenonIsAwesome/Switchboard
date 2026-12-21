package xenonisawesome.switchboard.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import xenonisawesome.switchboard.core.CallerDetails

private val Soft = Color(0x472DD4A7)   // rgba(45,212,167,.28)
private val Ring = Color(0x8C2DD4A7)   // rgba(45,212,167,.55)

@Composable
private fun RoundAction(bg: Color, label: String, border: Color? = null, tag: String, onClick: () -> Unit, icon: @Composable () -> Unit) {
    Column(Modifier.clickable(onClick = onClick).testTag(tag).semantics { role = Role.Button; contentDescription = label }, horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(72.dp).clip(CircleShape).background(bg).then(if (border != null) Modifier.border(1.dp, border, CircleShape) else Modifier), contentAlignment = Alignment.Center) { icon() }
        Text(label, color = Sb.muted, fontSize = 14.sp)
    }
}

/** "Incoming call" and "Incoming call, opencode" in the design canvas (R4). */
@Composable
fun IncomingScreen(d: CallerDetails, onDecline: () -> Unit, onMessage: () -> Unit, onAnswer: () -> Unit) {
    Column(Modifier.fillMaxSize().background(Sb.bg).statusBarsPadding().navigationBarsPadding().padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 28.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(Sb.accent)); Text("Switchboard", color = Sb.muted, fontSize = 13.sp)
            }
            if (d.others > 0) Text("Also ringing on ${d.others} other ${if (d.others == 1) "device" else "devices"}", color = Sb.muted, fontSize = 13.sp, modifier = Modifier.testTag("others"))
        }
        Column(Modifier.weight(1f).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically)) {
            Text("Incoming agent call", color = Sb.muted, fontSize = 14.sp)
            Box(Modifier.padding(vertical = 14.dp).size(176.dp).border(1.dp, Soft, CircleShape), contentAlignment = Alignment.Center) {
                Box(Modifier.size(140.dp).border(1.dp, Ring, CircleShape), contentAlignment = Alignment.Center) { HarnessLogo(d.harness, 104) }
            }
            Text(d.model.ifBlank { "Agent" }, color = Sb.text, fontSize = 32.sp, fontWeight = FontWeight.Medium, modifier = Modifier.testTag("caller_name"))
            Text(d.session, color = Sb.muted, fontSize = 15.sp)
            if (d.topic.isNotBlank()) Column(Modifier.padding(top = 22.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Sb.surface).border(1.dp, Sb.border, RoundedCornerShape(16.dp))
                .padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Topic", color = Sb.muted, fontSize = 12.sp); Text(d.topic, color = Sb.text, fontSize = 16.sp, lineHeight = 22.sp)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.Top) {
            RoundAction(Sb.decline, "Decline", tag = "decline", onClick = onDecline) { SbIcon(Ic.phone, Color.White, 32, modifier = Modifier.rotate(135f)) }
            RoundAction(Sb.raised, "Message", Sb.border, tag = "message", onClick = onMessage) { SbIcon(Ic.message, Sb.text, 30) }
            RoundAction(Sb.answer, "Answer", tag = "answer", onClick = onAnswer) { SbIcon(Ic.phone, Color(0xFF062A17), 32) }
        }
    }
}

/** "Reply with a message": saved replies as one-tap buttons (D2). */
@Composable
fun ReplyScreen(d: CallerDetails, replies: List<String>, onBack: () -> Unit, onSend: (String) -> Unit, onEdit: () -> Unit) {
    Column(Modifier.fillMaxSize().background(Sb.bg).statusBarsPadding().navigationBarsPadding().padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
        TopBar("Reply with a message", onBack, 22)
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Sb.surface).padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            HarnessLogo(d.harness, 40)
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) { Text(d.model.ifBlank { "Agent" }, color = Sb.text, fontSize = 16.sp, fontWeight = FontWeight.Medium); Text(d.session, color = Sb.muted, fontSize = 13.sp) }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Tap a quick reply to send it", color = Sb.muted, fontSize = 13.sp)
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(replies) { r ->
                    Text(r, color = Sb.text, fontSize = 16.sp, lineHeight = 22.sp, modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Sb.surface)
                        .border(1.dp, Sb.border, RoundedCornerShape(14.dp)).clickable { onSend(r) }.testTag("reply_item").padding(16.dp))
                }
            }
        }
        Box(Modifier.fillMaxWidth().heightIn(min = 44.dp).clickable(onClick = onEdit), contentAlignment = Alignment.Center) { Text("Edit quick replies in Settings", color = Sb.accent, fontSize = 15.sp) }
    }
}

fun formatElapsed(ms: Long): String { val s = (ms / 1000).coerceAtLeast(0); return "%02d:%02d".format(s / 60, s % 60) }

@Composable
private fun WaveBars() {
    val heights = listOf(10, 18, 26, 14, 22, 12)
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(180); tick++ } }
    Row(Modifier.height(28.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        heights.forEachIndexed { i, h -> Box(Modifier.width(4.dp).height(heights[(i + tick) % heights.size].dp).clip(RoundedCornerShape(2.dp)).background(Sb.accent)) }
    }
}

@Composable
private fun Control(label: String, on: Boolean, tag: String, icon: androidx.compose.ui.graphics.vector.ImageVector, modifier: Modifier, onClick: () -> Unit) {
    val fg = if (on) Sb.onAccent else Sb.text
    Column(modifier.height(92.dp).clip(RoundedCornerShape(20.dp)).background(if (on) Sb.accent else Sb.surface).border(1.dp, if (on) Sb.accent else Sb.border, RoundedCornerShape(20.dp))
        .clickable(onClick = onClick).testTag(tag).semantics { role = Role.Switch; contentDescription = label }, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically)) {
        SbIcon(icon, fg, 26); Text(label, color = fg, fontSize = 14.sp)
    }
}

/** "Active call": timer, encrypted indicator, live transcript, and exactly hangup, hold, speaker and mute (C2). */
@Composable
fun InCallScreen(a: xenonisawesome.switchboard.call.CallUi.Active, bargeIn: Boolean, onMute: () -> Unit, onHold: () -> Unit, onSpeaker: () -> Unit, onEnd: () -> Unit) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(a.startedAt) { while (true) { now = System.currentTimeMillis(); delay(500) } }
    Column(Modifier.fillMaxSize().background(Sb.bg).statusBarsPadding().navigationBarsPadding().padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top, modifier = Modifier.weight(1f)) {
                HarnessLogo(a.d.harness, 52)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(a.d.model.ifBlank { "Agent" }, color = Sb.text, fontSize = 22.sp, fontWeight = FontWeight.Medium, maxLines = 2)
                    Text(a.d.session, color = Sb.muted, fontSize = 13.sp, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SbIcon(Ic.lock, Sb.muted, 14)
                        Text(formatElapsed(now - a.startedAt) + " · Encrypted, direct", color = Sb.muted, fontSize = 14.sp, modifier = Modifier.testTag("timer"))
                    }
                }
            }
            if (a.deviceName.isNotBlank()) Text(a.deviceName, color = Sb.muted, fontSize = 13.sp, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 120.dp).clip(RoundedCornerShape(20.dp)).background(Sb.surface)
                .border(1.dp, Sb.border, RoundedCornerShape(20.dp)).padding(horizontal = 12.dp, vertical = 6.dp))
        }
        val state = rememberLazyListState()
        LaunchedEffect(a.lines.size, a.lines.lastOrNull()?.text) { if (a.lines.isNotEmpty()) state.animateScrollToItem(a.lines.size - 1) }
        Column(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.Bottom) {
            LazyColumn(state = state, verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.Bottom), modifier = Modifier.weight(1f, fill = false)) {
                items(a.lines) { line ->
                    val agent = line.role == "agent"
                    Box(Modifier.fillMaxWidth(), contentAlignment = if (agent) Alignment.CenterStart else Alignment.CenterEnd) {
                        Text(line.text, color = Sb.text, fontSize = 16.sp, lineHeight = 22.sp, modifier = Modifier.fillMaxWidth(0.82f).wrapContentWidth(if (agent) Alignment.Start else Alignment.End)
                            .clip(if (agent) RoundedCornerShape(18.dp, 18.dp, 18.dp, 6.dp) else RoundedCornerShape(18.dp, 18.dp, 6.dp, 18.dp))
                            .background(if (agent) Sb.surface else Sb.bubbleUser).then(if (agent) Modifier.border(1.dp, Sb.border, RoundedCornerShape(18.dp, 18.dp, 18.dp, 6.dp)) else Modifier)
                            .padding(horizontal = 14.dp, vertical = 12.dp).testTag(if (agent) "line_agent" else "line_user"))
                    }
                }
            }
            if (a.agentSpeaking && bargeIn) Row(Modifier.padding(top = 12.dp, start = 2.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                WaveBars(); Text("Agent speaking. Talk to interrupt.", color = Sb.muted, fontSize = 13.sp, modifier = Modifier.testTag("speaking_hint"))
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Control("Mute", a.muted, "mute", Ic.micOff, Modifier.weight(1f), onMute)
            Control("Hold", a.held, "hold", Ic.pause, Modifier.weight(1f), onHold)
            Control("Speaker", a.speaker, "speaker", Ic.speaker, Modifier.weight(1f), onSpeaker)
        }
        Row(Modifier.fillMaxWidth().height(64.dp).clip(RoundedCornerShape(32.dp)).background(Sb.decline).clickable(onClick = onEnd).testTag("end_call").semantics { role = Role.Button; contentDescription = "End call" },
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
            SbIcon(Ic.phone, Color.White, 26, modifier = Modifier.rotate(135f)); Text("End call", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
fun ConnectingScreen(d: CallerDetails) {
    Column(Modifier.fillMaxSize().background(Sb.bg).statusBarsPadding(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically)) {
        HarnessLogo(d.harness, 104); Text(d.model.ifBlank { "Agent" }, color = Sb.text, fontSize = 28.sp, fontWeight = FontWeight.Medium); Text("Connecting…", color = Sb.muted, fontSize = 15.sp, modifier = Modifier.testTag("connecting"))
    }
}

@Composable
fun EndedScreen(d: CallerDetails?, message: String) {
    Column(Modifier.fillMaxSize().background(Sb.bg).statusBarsPadding(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)) {
        if (d != null) HarnessLogo(d.harness, 88)
        Text(message, color = Sb.text, fontSize = 22.sp, fontWeight = FontWeight.Medium, modifier = Modifier.testTag("ended"))
    }
}
