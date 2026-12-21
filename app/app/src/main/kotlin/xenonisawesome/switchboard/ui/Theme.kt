package xenonisawesome.switchboard.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.RowScope
import androidx.compose.material3.Icon
import xenonisawesome.switchboard.call.Harness

/** Palette from the spec's "Look" section. Text contrast is at least 4.5:1 on every surface. */
object Sb {
    val bg = Color(0xFF0F1517)
    val surface = Color(0xFF182126)
    val raised = Color(0xFF1F2B31)
    val border = Color(0xFF2A383F)
    val text = Color(0xFFF2F6F5)
    val muted = Color(0xFF9FB1B0)
    val accent = Color(0xFF2DD4A7)
    val answer = Color(0xFF2FBF71)
    val decline = Color(0xFFE5484D)
    val onAccent = Color(0xFF06231C)
    val bubbleUser = Color(0xFF0F3B33)
}

@Composable
fun SbTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme(primary = Sb.accent, onPrimary = Sb.onAccent, background = Sb.bg, surface = Sb.surface, onSurface = Sb.text,
        onBackground = Sb.text, secondary = Sb.accent, error = Sb.decline, surfaceVariant = Sb.raised, outline = Sb.border), content = content)
}

private fun icon(vararg d: String): ImageVector = ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f).apply {
    for (p in d) addPath(PathParser().parsePathString(p).toNodes(), stroke = SolidColor(Color.Black), strokeLineWidth = 1.75f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round)
}.build()

/** Icon paths: the first group is copied from the design canvas so the shapes match it exactly. */
object Ic {
    val back = icon("M15 6l-6 6l6 6")
    val chevron = icon("M9 6l6 6l-6 6")
    val add = icon("M12 5v14 M5 12h14")
    val lock = icon("M5 13a2 2 0 0 1 2 -2h10a2 2 0 0 1 2 2v6a2 2 0 0 1 -2 2h-10a2 2 0 0 1 -2 -2v-6 M8 11v-4a4 4 0 1 1 8 0v4")
    val micOff = icon("M3 3l18 18 M9 5a3 3 0 0 1 6 0v5a3 3 0 0 1 -.13 .874m-2 2a3 3 0 0 1 -3.87 -2.872v-1 M5 10a7 7 0 0 0 10.846 5.85m2 -2a6.967 6.967 0 0 0 1.152 -3.85 M8 21h8 M12 17v4")
    val pause = icon("M6 5h4v14h-4z M14 5h4v14h-4z")
    val speaker = icon("M15 8a5 5 0 0 1 0 8 M17.7 5a9 9 0 0 1 0 14 M6 15h-2a1 1 0 0 1 -1 -1v-4a1 1 0 0 1 1 -1h2l3.5 -4.5a.8 .8 0 0 1 1.5 .5v14a.8 .8 0 0 1 -1.5 .5l-3.5 -4.5")
    val phone = icon("M5 4h4l2 5l-2.5 1.5a11 11 0 0 0 5 5l1.5 -2.5l5 2v4a2 2 0 0 1 -2 2a16 16 0 0 1 -15 -15a2 2 0 0 1 2 -2")
    val message = icon("M8 9h8 M8 13h6 M9 18h-3a3 3 0 0 1 -3 -3v-8a3 3 0 0 1 3 -3h12a3 3 0 0 1 3 3v8a3 3 0 0 1 -3 3h-3l-3 3l-3 -3")
    val trash = icon("M4 7h16 M10 11v6 M14 11v6 M5 7l1 12a2 2 0 0 0 2 2h8a2 2 0 0 0 2 -2l1 -12 M9 7v-3a1 1 0 0 1 1 -1h4a1 1 0 0 1 1 1v3")
    val edit = icon("M4 20h4l10.5 -10.5a2.828 2.828 0 1 0 -4 -4l-10.5 10.5v4 M13.5 6.5l4 4")
    val up = icon("M12 19v-14 M18 11l-6 -6l-6 6")
    val down = icon("M12 5v14 M18 13l-6 6l-6 -6")
    val check = icon("M5 12l5 5l10 -10")
    val scan = icon("M4 8v-2a2 2 0 0 1 2 -2h2 M4 16v2a2 2 0 0 0 2 2h2 M16 4h2a2 2 0 0 1 2 2v2 M16 20h2a2 2 0 0 0 2 -2v-2 M4 12h16")
    val bell = icon("M10 5a2 2 0 1 1 4 0a7 7 0 0 1 4 6v3a4 4 0 0 0 2 3h-16a4 4 0 0 0 2 -3v-3a7 7 0 0 1 4 -6 M9 17v1a3 3 0 0 0 6 0v-1")
    val mail = icon("M3 7a2 2 0 0 1 2 -2h14a2 2 0 0 1 2 2v10a2 2 0 0 1 -2 2h-14a2 2 0 0 1 -2 -2v-10 M3 7l9 6l9 -6")
    val device = icon("M7 4a1 1 0 0 1 1 -1h8a1 1 0 0 1 1 1v16a1 1 0 0 1 -1 1h-8a1 1 0 0 1 -1 -1v-16 M11 18h2")
    // A cog (Tabler "settings", MIT): the previous eight-ray circle read as a sun, i.e. a theme toggle.
    val gear = icon("M10.325 4.317c.426 -1.756 2.924 -1.756 3.35 0a1.724 1.724 0 0 0 2.573 1.066c1.543 -.94 3.31 .826 2.37 2.37a1.724 1.724 0 0 0 1.065 2.572c1.756 .426 1.756 2.924 0 3.35a1.724 1.724 0 0 0 -1.066 2.573c.94 1.543 -.826 3.31 -2.37 2.37a1.724 1.724 0 0 0 -2.572 1.065c-.426 1.756 -2.924 1.756 -3.35 0a1.724 1.724 0 0 0 -2.573 -1.066c-1.543 .94 -3.31 -.826 -2.37 -2.37a1.724 1.724 0 0 0 -1.065 -2.572c-1.756 -.426 -1.756 -2.924 0 -3.35a1.724 1.724 0 0 0 1.066 -2.573c-.94 -1.543 .826 -3.31 2.37 -2.37c1 .608 2.296 .07 2.572 -1.065z M9 12a3 3 0 1 0 6 0a3 3 0 0 0 -6 0")
}

@Composable
fun SbIcon(i: ImageVector, tint: Color = Sb.text, size: Int = 24, desc: String? = null, modifier: Modifier = Modifier) {
    Icon(i, contentDescription = desc, tint = tint, modifier = modifier.size(size.dp))
}

@Composable
fun Screen(modifier: Modifier = Modifier, bottomPad: Int = 24, gap: Int = 10, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxSize().background(Sb.bg).statusBarsPadding().navigationBarsPadding().padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = bottomPad.dp),
        verticalArrangement = Arrangement.spacedBy(gap.dp), content = content)
}

@Composable
fun TopBar(title: String, onBack: (() -> Unit)?, size: Int = 24, actions: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (onBack != null) Box(Modifier.size(44.dp).clip(CircleShape).background(Sb.surface).border(1.dp, Sb.border, CircleShape).clickable(onClick = onBack)
            .semantics { role = Role.Button; contentDescription = "Back" }, contentAlignment = Alignment.Center) { SbIcon(Ic.back, size = 22) }
        Text(title, color = Sb.text, fontSize = size.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
        actions()
    }
}

@Composable
fun SectionLabel(text: String) = Text(text, color = Sb.muted, fontSize = 13.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(horizontal = 4.dp))

@Composable
fun Card(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Sb.surface).border(1.dp, Sb.border, RoundedCornerShape(16.dp)), content = content)
}

@Composable
fun Divider() = Box(Modifier.fillMaxWidth().height(1.dp).background(Sb.border))

/** One settings row: a title, an optional second line, and either a chevron, a switch or custom trailing content. */
@Composable
fun SettingRow(title: String, subtitle: String? = null, onClick: (() -> Unit)? = null, divider: Boolean = true, chevron: Boolean = onClick != null,
               trailing: @Composable (() -> Unit)? = null, titleColor: Color = Sb.text, tag: String? = null, minHeight: Int = 44) {
    Column {
        Row(Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).then(if (tag != null) Modifier.testTag(tag) else Modifier)
            .heightIn(min = minHeight.dp).padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(title, color = titleColor, fontSize = 16.sp)
                if (subtitle != null) Text(subtitle, color = Sb.muted, fontSize = 14.sp)
            }
            trailing?.invoke()
            if (chevron && trailing == null) SbIcon(Ic.chevron, Sb.muted, 20)
        }
        if (divider) Divider()
    }
}

@Composable
fun Toggle(checked: Boolean, onChange: (Boolean) -> Unit, label: String) {
    Box(Modifier.size(width = 48.dp, height = 28.dp).clip(RoundedCornerShape(14.dp)).background(if (checked) Sb.accent else Sb.raised)
        .border(1.dp, if (checked) Sb.accent else Sb.border, RoundedCornerShape(14.dp))
        .clickable { onChange(!checked) }.semantics { role = Role.Switch; contentDescription = label; stateDescription = if (checked) "On" else "Off" }) {
        Box(Modifier.align(if (checked) Alignment.CenterEnd else Alignment.CenterStart).padding(3.dp).size(22.dp).clip(CircleShape).background(Color.White))
    }
}

@Composable
fun PrimaryButton(text: String, onClick: () -> Unit, enabled: Boolean = true, modifier: Modifier = Modifier, danger: Boolean = false) {
    Button(onClick, enabled = enabled, modifier = modifier.fillMaxWidth().heightIn(min = 52.dp), shape = RoundedCornerShape(26.dp),
        colors = ButtonDefaults.buttonColors(containerColor = if (danger) Sb.decline else Sb.accent, contentColor = if (danger) Color.White else Sb.onAccent,
            disabledContainerColor = Sb.raised, disabledContentColor = Sb.muted)) { Text(text, fontSize = 16.sp, fontWeight = FontWeight.Medium) }
}

@Composable
fun SecondaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    OutlinedButton(onClick, modifier = modifier.fillMaxWidth().heightIn(min = 52.dp), shape = RoundedCornerShape(26.dp), border = BorderStroke(1.dp, Sb.border),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = Sb.text)) { Text(text, fontSize = 16.sp) }
}

/** The harness logo as the caller's picture. Unknown harness: the generic agent icon. */
@Composable
fun HarnessLogo(harness: String, size: Int, modifier: Modifier = Modifier) {
    Box(modifier.size(size.dp).clip(CircleShape).background(Sb.raised), contentAlignment = Alignment.Center) {
        Image(painterResource(Harness.logo(harness)), contentDescription = null, modifier = Modifier.size((size * 0.6f).dp))
    }
}

@Composable
fun CenterText(text: String, color: Color = Sb.muted, size: Int = 14, modifier: Modifier = Modifier) =
    Text(text, color = color, fontSize = size.sp, textAlign = TextAlign.Center, modifier = modifier)
