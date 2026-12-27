package com.kongeskog.still.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mudita.mmd.components.buttons.ButtonMMD
import com.mudita.mmd.components.buttons.OutlinedButtonMMD
import com.mudita.mmd.components.divider.HorizontalDividerMMD
import com.mudita.mmd.components.switcher.SwitchMMD
import com.mudita.mmd.components.text.TextMMD
import com.mudita.mmd.components.text_field.TextFieldDefaultsMMD
import com.mudita.mmd.components.text_field.TextFieldMMD

/*
 * One design language for every screen, taken from Mudita's Messages app: a heavy rule under
 * a bold title, open line icons, bold names over dotted row dividers, and no explanatory prose.
 */

private fun lineIcon(name: String, draw: PathBuilder.() -> Unit): ImageVector =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
        .path(
            stroke = SolidColor(Color.Black), strokeLineWidth = 1.8f,
            strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round, pathBuilder = draw,
        )
        .build()

private fun filledIcon(name: String, draw: PathBuilder.() -> Unit): ImageVector =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
        .path(
            fill = SolidColor(Color.Black),
            stroke = SolidColor(Color.Black), strokeLineWidth = 1.4f,
            strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round, pathBuilder = draw,
        )
        .build()

private fun PathBuilder.circle(cx: Float, cy: Float, r: Float) {
    moveTo(cx - r, cy)
    arcToRelative(r, r, 0f, true, true, 2 * r, 0f)
    arcToRelative(r, r, 0f, true, true, -2 * r, 0f)
    close()
}

object Icons {
    val Back = lineIcon("Back") { moveTo(20f, 12f); lineTo(4f, 12f); moveTo(11f, 5f); lineTo(4f, 12f); lineTo(11f, 19f) }
    val More = lineIcon("More") { listOf(5f, 12f, 19f).forEach { circle(it, 12f, 2f) } }
    val Send = lineIcon("Send") { moveTo(3f, 4f); lineTo(21f, 12f); lineTo(3f, 20f); lineTo(6f, 12f); close(); moveTo(6f, 12f); lineTo(13f, 12f) }
    val Plus = lineIcon("New") { moveTo(12f, 5f); lineTo(12f, 19f); moveTo(5f, 12f); lineTo(19f, 12f) }
    val Chevron = lineIcon("Open") { moveTo(9f, 5f); lineTo(16f, 12f); lineTo(9f, 19f) }
    val HideKeyboard = lineIcon("Hide keyboard") { moveTo(6f, 9f); lineTo(12f, 15f); lineTo(18f, 9f) }
    val Close = lineIcon("Close") { moveTo(6f, 6f); lineTo(18f, 18f); moveTo(18f, 6f); lineTo(6f, 18f) }
    val Check = lineIcon("Selected") { moveTo(5f, 12f); lineTo(10f, 17f); lineTo(19f, 7f) }
    val Settings = lineIcon("Settings") {
        listOf(6f to 15f, 12f to 7f, 18f to 13f).forEach { (y, knob) ->
            moveTo(3f, y); lineTo(knob - 2f, y); moveTo(knob + 2f, y); lineTo(21f, y)
            circle(knob, y, 2f)
        }
    }
    val Phone = lineIcon("Call") {
        moveTo(6f, 3f); lineTo(9f, 3f); lineTo(10.5f, 7.5f); lineTo(8.5f, 9f)
        arcToRelative(11f, 11f, 0f, false, false, 6.5f, 6.5f)
        lineTo(16.5f, 13.5f); lineTo(21f, 15f); lineTo(21f, 18f)
        arcToRelative(2f, 2f, 0f, false, true, -2f, 2f)
        arcToRelative(15f, 15f, 0f, false, true, -15f, -15f)
        arcToRelative(2f, 2f, 0f, false, true, 2f, -2f)
    }
    val PhoneFilled = filledIcon("Calls") {
        moveTo(6f, 3f); lineTo(9f, 3f); lineTo(10.5f, 7.5f); lineTo(8.5f, 9f)
        arcToRelative(11f, 11f, 0f, false, false, 6.5f, 6.5f)
        lineTo(16.5f, 13.5f); lineTo(21f, 15f); lineTo(21f, 18f)
        arcToRelative(2f, 2f, 0f, false, true, -2f, 2f)
        arcToRelative(15f, 15f, 0f, false, true, -15f, -15f)
        arcToRelative(2f, 2f, 0f, false, true, 2f, -2f)
        close()
    }
    val PhonePlus = lineIcon("New call") {
        moveTo(4.5f, 5.5f); lineTo(7.2f, 5.5f); lineTo(8.5f, 9.2f); lineTo(6.8f, 10.6f)
        arcToRelative(9.5f, 9.5f, 0f, false, false, 6.6f, 6.6f)
        lineTo(14.8f, 15.5f); lineTo(18.5f, 16.8f); lineTo(18.5f, 19.5f)
        arcToRelative(1.8f, 1.8f, 0f, false, true, -1.8f, 1.8f)
        arcToRelative(13.5f, 13.5f, 0f, false, true, -13.5f, -13.5f)
        arcToRelative(1.8f, 1.8f, 0f, false, true, 1.8f, -1.8f)
        close()
        moveTo(17f, 3f); lineTo(17f, 10f)
        moveTo(13.5f, 6.5f); lineTo(20.5f, 6.5f)
    }
    val Chat = lineIcon("Messages") {
        moveTo(4f, 6f)
        arcToRelative(2f, 2f, 0f, false, true, 2f, -2f)
        lineTo(18f, 4f)
        arcToRelative(2f, 2f, 0f, false, true, 2f, 2f)
        lineTo(20f, 15f)
        arcToRelative(2f, 2f, 0f, false, true, -2f, 2f)
        lineTo(9f, 17f)
        lineTo(4f, 21f)
        close()
    }
    val ChatFilled = filledIcon("Messages") {
        moveTo(4f, 6f)
        arcToRelative(2f, 2f, 0f, false, true, 2f, -2f)
        lineTo(18f, 4f)
        arcToRelative(2f, 2f, 0f, false, true, 2f, 2f)
        lineTo(20f, 15f)
        arcToRelative(2f, 2f, 0f, false, true, -2f, 2f)
        lineTo(9f, 17f)
        lineTo(4f, 21f)
        close()
    }
    val ChatPlus = lineIcon("New message") {
        moveTo(12f, 5.5f)
        lineTo(5.5f, 5.5f)
        arcToRelative(2f, 2f, 0f, false, false, -2f, 2f)
        lineTo(3.5f, 20.5f)
        lineTo(8f, 17.5f)
        lineTo(17.5f, 17.5f)
        arcToRelative(2f, 2f, 0f, false, false, 2f, -2f)
        lineTo(19.5f, 12f)
        moveTo(17f, 3f); lineTo(17f, 10f)
        moveTo(13.5f, 6.5f); lineTo(20.5f, 6.5f)
    }
    val Link = lineIcon("Call link") {
        moveTo(10f, 8f); lineTo(7f, 8f)
        arcToRelative(4f, 4f, 0f, false, false, 0f, 8f)
        lineTo(10f, 16f)
        moveTo(14f, 8f); lineTo(17f, 8f)
        arcToRelative(4f, 4f, 0f, false, true, 0f, 8f)
        lineTo(14f, 16f)
        moveTo(8f, 12f); lineTo(16f, 12f)
    }
    val MicOff = lineIcon("Mute") {
        moveTo(9f, 6f); arcToRelative(3f, 3f, 0f, true, true, 6f, 0f); lineTo(15f, 11f); arcToRelative(3f, 3f, 0f, true, true, -6f, 0f); close()
        moveTo(6f, 11f); arcToRelative(6f, 6f, 0f, false, false, 12f, 0f); moveTo(12f, 17f); lineTo(12f, 21f)
        moveTo(4f, 3f); lineTo(20f, 21f)
    }
    val Speaker = lineIcon("Speaker") {
        moveTo(3f, 9.5f); lineTo(7f, 9.5f); lineTo(12f, 5f); lineTo(12f, 19f); lineTo(7f, 14.5f); lineTo(3f, 14.5f); close()
        moveTo(15.5f, 9f); arcToRelative(4f, 4f, 0f, false, true, 0f, 6f)
        moveTo(18f, 6.5f); arcToRelative(7.5f, 7.5f, 0f, false, true, 0f, 11f)
    }
    val Bluetooth = lineIcon("Bluetooth") {
        moveTo(6.5f, 6.5f); lineTo(17.5f, 17.5f); lineTo(12f, 22f); lineTo(12f, 2f); lineTo(17.5f, 6.5f); lineTo(6.5f, 17.5f)
    }
    val Headset = lineIcon("Headset") {
        moveTo(4f, 14f); arcToRelative(8f, 8f, 0f, false, true, 16f, 0f)
        moveTo(4f, 13f); lineTo(4f, 18f); arcToRelative(2f, 2f, 0f, false, false, 2f, 2f); lineTo(7.5f, 20f); lineTo(7.5f, 13f); close()
        moveTo(20f, 13f); lineTo(20f, 18f); arcToRelative(2f, 2f, 0f, false, true, -2f, 2f); lineTo(16.5f, 20f); lineTo(16.5f, 13f); close()
    }
    val Search = lineIcon("Search") { circle(10.5f, 10.5f, 6f); moveTo(15f, 15f); lineTo(20.5f, 20.5f) }
    // Matches Mudita Messages' composer photo icon (ic_image): rounded square, sun, rolling hills.
    val Attach = lineIcon("Photo") {
        moveTo(4.75f, 2.75f)
        lineTo(19.25f, 2.75f)
        arcToRelative(2f, 2f, 0f, false, true, 2f, 2f)
        lineTo(21.25f, 19.25f)
        arcToRelative(2f, 2f, 0f, false, true, -2f, 2f)
        lineTo(4.75f, 21.25f)
        arcToRelative(2f, 2f, 0f, false, true, -2f, -2f)
        lineTo(2.75f, 4.75f)
        arcToRelative(2f, 2f, 0f, false, true, 2f, -2f)
        close()
        circle(14.75f, 8.75f, 2.75f)
        moveTo(15f, 21f)
        curveTo(14.566f, 18.714f, 13.324f, 16.655f, 11.497f, 15.19f)
        curveTo(9.669f, 13.725f, 7.375f, 12.95f, 5.022f, 13.002f)
        curveTo(4.344f, 13.001f, 3.667f, 13.063f, 3f, 13.189f)
        moveTo(21f, 16.641f)
        curveTo(19.999f, 16.216f, 18.949f, 15.999f, 17.892f, 16f)
        curveTo(16.554f, 15.996f, 15.229f, 16.337f, 14f, 17f)
    }
    val Mic = lineIcon("Voice note") {
        moveTo(9f, 6f); arcToRelative(3f, 3f, 0f, true, true, 6f, 0f); lineTo(15f, 11f); arcToRelative(3f, 3f, 0f, true, true, -6f, 0f); close()
        moveTo(6f, 11f); arcToRelative(6f, 6f, 0f, false, false, 12f, 0f); moveTo(12f, 17f); lineTo(12f, 21f)
    }
    val Play = filledIcon("Play") { moveTo(7f, 5f); lineTo(19f, 12f); lineTo(7f, 19f); close() }
    val Pause = filledIcon("Pause") {
        moveTo(6.5f, 5.5f); lineTo(10f, 5.5f); lineTo(10f, 18.5f); lineTo(6.5f, 18.5f); close()
        moveTo(14f, 5.5f); lineTo(17.5f, 5.5f); lineTo(17.5f, 18.5f); lineTo(14f, 18.5f); close()
    }
    val Stop = lineIcon("Stop") { moveTo(7f, 7f); lineTo(17f, 7f); lineTo(17f, 17f); lineTo(7f, 17f); close() }
    val Download = lineIcon("Save") {
        moveTo(12f, 4f); lineTo(12f, 15f)
        moveTo(7f, 10f); lineTo(12f, 15f); lineTo(17f, 10f)
        moveTo(5f, 19f); lineTo(19f, 19f)
    }
    val File = lineIcon("File") { moveTo(6f, 3f); lineTo(14f, 3f); lineTo(18f, 7f); lineTo(18f, 21f); lineTo(6f, 21f); close(); moveTo(14f, 3f); lineTo(14f, 7f); lineTo(18f, 7f) }
    val Reply = lineIcon("Reply") { moveTo(10f, 6f); lineTo(4f, 12f); lineTo(10f, 18f); moveTo(4f, 12f); lineTo(14f, 12f); arcToRelative(6f, 6f, 0f, false, true, 6f, 6f) }
}

/** Optional fixed top banner (active call or voice player) rendered directly below every [Screen]'s top app bar. */
val LocalVoicePlayerBar = compositionLocalOf<(@Composable () -> Unit)?> { null }

/** A white full-screen column under the Messages-style bar. */
@Composable
fun Screen(
    title: String,
    onBack: (() -> Unit)? = null,
    /** The small line above the title, as "SMS" sits above a name in Messages. */
    label: String? = null,
    onTitle: (() -> Unit)? = null,
    /** Set false when the screen hosts [LocalVoicePlayerBar] itself (e.g. as an overlay over messages). */
    showVoiceBar: Boolean = true,
    actions: @Composable RowScope.() -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxSize().background(Color.White)) {
        Row(Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (onBack != null) {
                BarAction(Icons.Back, stringResource(R.string.back), onBack)
                Spacer(Modifier.width(4.dp))
            } else {
                Spacer(Modifier.width(12.dp))
            }
            Column(Modifier.weight(1f).then(if (onTitle != null) Modifier.clickable(onClick = onTitle) else Modifier)) {
                if (label != null) TextMMD(label, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                TextMMD(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            actions()
        }
        HorizontalDividerMMD()
        if (showVoiceBar) LocalVoicePlayerBar.current?.invoke()
        content()
    }
}

/** A white full-screen column whose 64dp top app bar hosts a live search input in place of the title. */
@Composable
fun SearchBarScreen(
    query: String,
    onQueryChange: (String) -> Unit,
    placeholder: String,
    onBack: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { focusRequester.requestFocus() }
    Column(Modifier.fillMaxSize().background(Color.White)) {
        Row(
            Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BarAction(Icons.Back, stringResource(R.string.back), onBack)
            TextFieldMMD(
                value = query,
                onValueChange = onQueryChange,
                modifier = Modifier.weight(1f).focusRequester(focusRequester),
                textStyle = MaterialTheme.typography.bodyLarge,
                singleLine = true,
                placeholder = {
                    TextMMD(
                        placeholder,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                colors = TextFieldDefaultsMMD.colors(
                    focusedIndicatorColor = Color.White,
                    unfocusedIndicatorColor = Color.White,
                ),
            )
            if (query.isNotEmpty()) {
                BarAction(Icons.Close, stringResource(R.string.cancel)) { onQueryChange("") }
            }
        }
        HorizontalDividerMMD()
        LocalVoicePlayerBar.current?.invoke()
        content()
    }
}

/** A 48dp icon button for the app bar. */
@Composable
fun BarAction(icon: ImageVector, label: String, onClick: () -> Unit) {
    Box(Modifier.size(48.dp).clickable(onClick = onClick), contentAlignment = Alignment.Center) { Icon(icon, label, Modifier.size(30.dp)) }
}

/** The filled "+" of the Messages list: the one primary action on a screen. */
@Composable
fun BarPrimary(icon: ImageVector, label: String, onClick: () -> Unit) {
    Box(Modifier.size(52.dp).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        Box(Modifier.size(42.dp).background(Color.Black, RoundedCornerShape(10.dp)), contentAlignment = Alignment.Center) {
            Icon(icon, label, Modifier.size(26.dp), tint = Color.White)
        }
    }
}

/** A 40dp outlined box like the Messages send button, inside a full 48dp tap target. */
@Composable
fun SquareButton(icon: ImageVector, description: String, onClick: () -> Unit) {
    Box(Modifier.size(48.dp).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        Box(Modifier.size(40.dp).border(2.dp, Color.Black, RoundedCornerShape(11.dp)), contentAlignment = Alignment.Center) {
            Icon(icon, description, Modifier.size(24.dp))
        }
    }
}

/** The dotted rule between list rows in Messages, inset from both edges. */
@Composable
fun DottedDivider() {
    Canvas(Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(1.dp)) {
        drawLine(
            Color.Black, Offset(0f, size.height / 2), Offset(size.width, size.height / 2), strokeWidth = size.height,
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(2f, 3f)),
        )
    }
}

/** A list row of fixed height: a bold line, an optional second line, and something at the end. */
@Composable
fun ListRow(
    title: String,
    detail: String? = null,
    bold: Boolean = true,
    onClick: (() -> Unit)? = null,
    trailing: @Composable RowScope.() -> Unit = {},
) {
    Row(
        Modifier.fillMaxWidth().height(72.dp).then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            TextMMD(
                title, style = MaterialTheme.typography.titleMedium, fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            if (detail != null) TextMMD(detail, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        trailing()
    }
    DottedDivider()
}

/** A row that opens another screen. */
@Composable
fun NavRow(title: String, detail: String? = null, onClick: () -> Unit) =
    ListRow(title, detail, onClick = onClick) { Icon(Icons.Chevron, null, Modifier.size(24.dp)) }

@Composable
fun SwitchRow(title: String, checked: Boolean, onChange: (Boolean) -> Unit) =
    ListRow(title, onClick = { onChange(!checked) }) { SwitchMMD(checked = checked, onCheckedChange = onChange) }

/** One of several exclusive choices; the chosen one carries a tick. */
@Composable
fun ChoiceRow(title: String, selected: Boolean, onClick: () -> Unit) =
    ListRow(title, bold = selected, onClick = onClick) { if (selected) Icon(Icons.Check, stringResource(R.string.selected), Modifier.size(26.dp)) }

@Composable
fun PrimaryButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    ButtonMMD(onClick, modifier.height(56.dp), enabled) {
        TextMMD(text, style = MaterialTheme.typography.titleMedium, maxLines = 1)
    }
}

@Composable
fun SecondaryButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    OutlinedButtonMMD(onClick, modifier.height(56.dp), enabled) {
        TextMMD(text, style = MaterialTheme.typography.titleMedium, maxLines = 1)
    }
}
