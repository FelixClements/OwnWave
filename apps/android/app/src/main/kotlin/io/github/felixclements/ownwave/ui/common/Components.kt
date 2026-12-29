package io.github.felixclements.ownwave.ui.common

import android.graphics.Bitmap
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import io.github.felixclements.ownwave.R
import io.github.felixclements.ownwave.reach.NotAsked
import io.github.felixclements.ownwave.ui.downloads.LocalDownloadMarks
import io.github.felixclements.ownwave.ui.offline.LocalWhy
import io.github.felixclements.ownwave.ui.player.LocalPlayer
import io.github.felixclements.ownwave.ui.theme.Ow
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlinx.coroutines.delay

/** Side padding of every page. */
val PagePad = 16.dp

/** Height of the top bar the shell lays over each page, plus the status bar. Pages start below it. */
val LocalTopInset = staticCompositionLocalOf { 64.dp }

fun Rgb.toColor(alpha: Float = 1f) = Color(r, g, b).copy(alpha = alpha)

// --- Artwork ------------------------------------------------------------------------------------

/**
 * Artwork: the image when it loads, else a gradient from the name with its initials, so missing
 * cover art still looks deliberate.
 */
@Composable
fun Art(url: String?, name: String, modifier: Modifier = Modifier, shape: Shape = RoundedCornerShape(6.dp)) {
    val c = remember(name) { Colors.nameColor(name) }
    BoxWithConstraints(
        modifier
            .clip(shape)
            .background(Brush.linearGradient(listOf(c.toColor(), c.scaled(1 / 3.0).toColor()))),
        contentAlignment = Alignment.Center,
    ) {
        val size = with(LocalDensity.current) { (maxWidth * 0.32f).toSp().value.coerceIn(10f, 64f).sp }
        Text(Format.initials(name), color = Color.White.copy(alpha = 0.8f), fontWeight = FontWeight.Bold, fontSize = size)
        if (url != null) Cover(url)
    }
}

/** All covers of a page come back within this time after the server does, and not at once. */
private const val COVERS_MS = 2_000L

@Composable
internal fun Cover(url: String) {
    val why = LocalWhy.current.value
    var tries by remember(url) { mutableIntStateOf(0) }
    var isMissing by remember(url) { mutableStateOf(false) }
    LaunchedEffect(url, isMissing, why == null) {
        if (!isMissing) return@LaunchedEffect
        if (why == null) {
            delay(Random.nextLong(COVERS_MS))
        } else if (tries > 0) {
            return@LaunchedEffect
        }
        // Without the server once more: one that was cut off can be on the phone.
        isMissing = false
        tries++
    }
    key(tries) {
        AsyncImage(
            model = url,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
            onError = { if (it.result.throwable is NotAsked) isMissing = true },
        )
    }
}

private val artColors = HashMap<String, Rgb>()

/** Colour sampled from artwork, for hero gradients; the name's colour until (or unless) it loads. */
@Composable
fun rememberArtColor(url: String?, name: String): Color {
    val context = LocalContext.current
    var rgb by remember(url, name) { mutableStateOf(url?.let { artColors[it] } ?: Colors.nameColor(name)) }
    LaunchedEffect(url, name) {
        if (url == null || artColors.containsKey(url)) return@LaunchedEffect
        val request = ImageRequest.Builder(context).data(url).size(32).allowHardware(false).build()
        val result = context.imageLoader.execute(request) as? SuccessResult ?: return@LaunchedEffect
        val bitmap = result.image.toBitmap().copy(Bitmap.Config.ARGB_8888, false)
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val sampled = Colors.dominantColor(pixels, bitmap.width, bitmap.height)
        val chosen = if (sampled == Colors.FALLBACK) Colors.nameColor(name) else sampled
        artColors[url] = chosen
        rgb = chosen
    }
    return rgb.toColor()
}

// --- Buttons ------------------------------------------------------------------------------------

enum class Variant { Primary, Secondary, Ghost, Danger }

/** Its background, what is written on it, and its border. */
private val Variant.look get() = when (this) {
    Variant.Primary -> Triple(Ow.Accent, Color.Black, null)
    Variant.Secondary -> Triple(Color.Transparent, Ow.Ink, Ow.Line)
    Variant.Ghost -> Triple(Color.Transparent, Ow.Muted, null)
    Variant.Danger -> Triple(Color.Transparent, Ow.Danger, Ow.Danger.copy(alpha = 0.6f))
}

private fun Modifier.pill(variant: Variant, small: Boolean): Modifier {
    val (bg, _, border) = variant.look
    return height(if (small) 32.dp else 40.dp)
        .clip(CircleShape)
        .background(bg)
        .then(if (border != null) Modifier.border(1.dp, border, CircleShape) else Modifier)
}

/** The web's pill button. */
@Composable
fun OwButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    variant: Variant = Variant.Secondary,
    small: Boolean = false,
    enabled: Boolean = true,
    loading: Boolean = false,
    icon: ImageVector? = null,
) {
    val active = enabled && !loading
    val fg = variant.look.second
    Row(
        modifier
            .alpha(if (active) 1f else 0.5f)
            .pill(variant, small)
            .clickable(enabled = active, role = Role.Button, onClick = onClick)
            .padding(horizontal = if (small) 14.dp else 20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        if (loading) {
            CircularProgressIndicator(Modifier.size(16.dp), color = fg, strokeWidth = 2.dp)
        } else if (icon != null) {
            Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(16.dp))
        }
        Text(text, color = fg, fontSize = if (small) 13.sp else 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * A button that is on or off, like Save and Follow. It is as wide in both states, so nothing moves.
 * A screen reader hears [label], which stays the same, and the state.
 */
@Composable
fun SwitchButton(on: Boolean, off: String, onText: String, label: String, onChange: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier
            .pill(Variant.Secondary, small = false)
            .toggleable(on, role = Role.Switch, onValueChange = onChange)
            .semantics { contentDescription = label }
            .padding(horizontal = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        Icon(if (on) Icons.Default.Check else Icons.Default.Add, contentDescription = null, tint = if (on) Ow.Accent else Ow.Ink, modifier = Modifier.size(16.dp))
        Box(Modifier.clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
            for ((text, shows) in listOf(off to !on, onText to on)) {
                Text(text, Modifier.alpha(if (shows) 1f else 0f), color = Ow.Ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            }
        }
    }
}

/** Round icon button: muted, the accent when [active]. */
@Composable
fun OwIconButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    enabled: Boolean = true,
    size: Dp = 40.dp,
    iconSize: Dp = 20.dp,
    tint: Color? = null,
    background: Color = Color.Transparent,
) {
    Box(
        modifier
            .size(size)
            .clip(CircleShape)
            .background(background)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label }
            .alpha(if (enabled) 1f else 0.4f),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = tint ?: if (active) Ow.Accent else Ow.Muted, modifier = Modifier.size(iconSize))
    }
}

@Composable
private fun DownloadMark(here: State<Boolean>, label: String?) {
    if (here.value) Icon(Icons.Default.DownloadDone, label, tint = Ow.Accent, modifier = Modifier.size(14.dp))
}

/** The web's Sparkle: the star of a similar song. The three stars of `AutoAwesome` are Enhance's. */
val SimilarIcon: ImageVector by lazy {
    ImageVector.Builder("Similar", 24.dp, 24.dp, 24f, 24f).addPath(
        addPathNodes("M12 3l2 6.5L20.5 12 14 14.5 12 21l-2-6.5L3.5 12 10 9.5z"),
        stroke = SolidColor(Color.Black),
        strokeLineWidth = 2f,
        strokeLineJoin = StrokeJoin.Round,
    ).build()
}

/** The round accent play button. */
@Composable
fun PlayButton(playing: Boolean, label: String, onClick: () -> Unit, modifier: Modifier = Modifier, size: Dp = 56.dp) {
    Box(
        modifier
            .size(size)
            .shadow(8.dp, CircleShape)
            .clip(CircleShape)
            .background(Ow.Accent)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            if (playing) Icons.Default.Pause else Icons.Default.PlayArrow,
            contentDescription = null,
            tint = Color.Black,
            modifier = Modifier.size(size * 0.5f),
        )
    }
}

// --- Tabs, chips, badges ----------------------------------------------------------------------

data class TabItem<T>(val id: T, val label: String, val count: Int? = null)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun <T> Tabs(tabs: List<TabItem<T>>, selected: T, onSelect: (T) -> Unit, modifier: Modifier = Modifier) {
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        tabs.forEach { Tab(it, it.id == selected, onSelect) }
    }
}

/**
 * [Tabs] on one line that scrolls, so what is below keeps its place on a narrow phone and with large
 * text. The selected one is in sight.
 */
@Composable
fun <T> TabLine(tabs: List<TabItem<T>>, selected: T, onSelect: (T) -> Unit, modifier: Modifier = Modifier, scroll: ScrollState = rememberScrollState()) {
    var at by remember { mutableStateOf<IntRange?>(null) }
    val pad = with(LocalDensity.current) { PagePad.roundToPx() }
    LaunchedEffect(at, scroll.viewportSize) {
        val (start, end) = at?.let { it.first to it.last + 2 * pad } ?: return@LaunchedEffect
        val width = scroll.viewportSize
        if (width == 0) return@LaunchedEffect
        if (start < scroll.value || end - start > width) scroll.animateScrollTo(start) else if (end > scroll.value + width) scroll.animateScrollTo(end - width)
    }
    Row(
        modifier.fillMaxWidth().horizontalScroll(scroll).selectableGroup().padding(horizontal = PagePad, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        tabs.forEach { tab ->
            val on = tab.id == selected
            val place = Modifier.onPlaced { at = it.positionInParent().x.roundToInt().let { x -> x..x + it.size.width } }
            Tab(tab, on, onSelect, if (on) place else Modifier)
        }
    }
}

@Composable
private fun <T> Tab(tab: TabItem<T>, on: Boolean, onSelect: (T) -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier
            .height(32.dp)
            .clip(CircleShape)
            .background(if (on) Ow.Ink else Ow.Raised)
            .selectable(on, role = Role.Tab) { onSelect(tab.id) }
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val fg = if (on) Color.Black else Ow.Ink
        Text(tab.label, color = fg, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        tab.count?.let { Text("  $it", color = fg.copy(alpha = 0.6f), fontSize = 13.sp, fontWeight = FontWeight.SemiBold) }
    }
}

@Composable
fun OwChip(selected: Boolean, onClick: () -> Unit, content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier
            .height(32.dp)
            .clip(CircleShape)
            .background(if (selected) Ow.Accent else Ow.Card)
            .border(1.dp, if (selected) Ow.Accent else Ow.Line, CircleShape)
            .clickable(role = Role.Checkbox, onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        CompositionLocalProvider(LocalContentColor provides if (selected) Color.Black else Ow.Ink) { content() }
    }
}

/** Small rounded label, e.g. "New" or "Fuzzy". */
@Composable
fun Badge(text: String, accent: Boolean = false) {
    Text(
        text,
        fontSize = 11.sp,
        fontWeight = if (accent) FontWeight.Bold else FontWeight.Normal,
        color = if (accent) Ow.Accent else Ow.Muted,
        modifier = Modifier
            .clip(CircleShape)
            .background(if (accent) Ow.AccentSoft else Ow.Raised)
            .padding(horizontal = 8.dp, vertical = 2.dp),
    )
}

// --- States ---------------------------------------------------------------------------------------

@Composable
fun Spinner(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().padding(vertical = 64.dp), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(Modifier.size(24.dp), color = Ow.Muted, strokeWidth = 2.dp)
    }
}

@Composable
fun Empty(title: String, modifier: Modifier = Modifier, icon: ImageVector? = null, body: String? = null, action: (@Composable () -> Unit)? = null) {
    Column(
        modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 64.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        icon?.let { Icon(it, contentDescription = null, tint = Ow.Faint, modifier = Modifier.size(48.dp).padding(bottom = 4.dp)) }
        if (icon != null) Spacer(Modifier.height(12.dp))
        Text(title, fontSize = 18.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
        body?.let {
            Text(it, fontSize = 14.sp, color = Ow.Muted, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 4.dp).widthIn(max = 420.dp))
        }
        action?.let {
            Spacer(Modifier.height(20.dp))
            it()
        }
    }
}

@Composable
fun ErrorText(error: String?, modifier: Modifier = Modifier) {
    if (error.isNullOrBlank()) return
    Text(error, color = Ow.Danger, fontSize = 14.sp, modifier = modifier)
}

/** In place of the songs, or below those that are there. */
@Composable
fun LoadFailed(error: String?, retry: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ErrorText(error)
        OwButton("Try again", retry, small = true)
    }
}

@Composable
fun SectionHeader(title: String, modifier: Modifier = Modifier, action: (@Composable () -> Unit)? = null) {
    Row(
        modifier.fillMaxWidth().padding(bottom = 12.dp),
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(title, style = androidx.compose.material3.MaterialTheme.typography.headlineMedium, modifier = Modifier.weight(1f, fill = false).semantics { heading() })
        action?.invoke()
    }
}

@Composable
fun PageTitle(title: String, modifier: Modifier = Modifier, subtitle: String? = null, action: (@Composable () -> Unit)? = null) {
    Column(modifier.fillMaxWidth().padding(horizontal = PagePad).padding(top = 8.dp, bottom = 24.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = androidx.compose.material3.MaterialTheme.typography.headlineLarge, modifier = Modifier.weight(1f))
            action?.invoke()
        }
        subtitle?.let { Text(it, fontSize = 14.sp, color = Ow.Muted, modifier = Modifier.padding(top = 4.dp)) }
    }
}

/** Space for the shell's top bar, as a page's first item. */
@Composable
fun TopSpacer() = Spacer(Modifier.height(LocalTopInset.current))

/** Rounded card like the web's `rounded-xl bg-card p-6`. */
@Composable
fun CardBox(title: String, modifier: Modifier = Modifier, hint: String? = null, action: (@Composable () -> Unit)? = null, content: @Composable () -> Unit) {
    Column(
        modifier
            .fillMaxWidth()
            .padding(horizontal = PagePad)
            .padding(bottom = 24.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Ow.Card)
            .padding(20.dp),
    ) {
        Text(title, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        hint?.let { Text(it, fontSize = 14.sp, color = Ow.Muted, modifier = Modifier.padding(top = 4.dp)) }
        action?.let {
            Spacer(Modifier.height(12.dp))
            it()
        }
        Spacer(Modifier.height(16.dp))
        content()
    }
}

// --- Inputs ---------------------------------------------------------------------------------------

@Composable
fun SwitchRow(title: String, on: Boolean, modifier: Modifier = Modifier, hint: String? = null, onChange: (Boolean) -> Unit) {
    Row(
        modifier
            .fillMaxWidth()
            .toggleable(on, role = Role.Switch, onValueChange = onChange)
            .heightIn(min = 48.dp)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium, fontSize = 14.sp)
            if (hint != null) Text(hint, fontSize = 12.sp, color = Ow.Muted)
        }
        Switch(on, onCheckedChange = null)
    }
}

@Composable
fun OwTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    placeholder: String? = null,
    hint: String? = null,
    password: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
    imeAction: ImeAction = ImeAction.Done,
    onDone: (() -> Unit)? = null,
) {
    Column(modifier) {
        label?.let { Text(it, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(bottom = 6.dp)) }
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = TextStyle(color = Ow.Ink, fontSize = 15.sp),
            cursorBrush = SolidColor(Ow.Accent),
            visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions = KeyboardOptions(keyboardType = if (password) KeyboardType.Password else keyboardType, imeAction = imeAction),
            keyboardActions = KeyboardActions(onDone = { onDone?.invoke() }, onSearch = { onDone?.invoke() }, onGo = { onDone?.invoke() }),
            modifier = Modifier.fillMaxWidth(),
            decorationBox = { inner -> FieldFrame(value.isEmpty(), placeholder, inner) },
        )
        hint?.let { Text(it, fontSize = 12.sp, color = Ow.Muted, modifier = Modifier.padding(top = 4.dp)) }
    }
}

/** A field for one line, whose whole text can be selected when it opens. */
@Composable
fun OwTextField(value: TextFieldValue, onValueChange: (TextFieldValue) -> Unit, label: String, modifier: Modifier = Modifier, onDone: () -> Unit) {
    Column {
        Text(label, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(bottom = 6.dp).clearAndSetSemantics {})
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = TextStyle(color = Ow.Ink, fontSize = 15.sp),
            cursorBrush = SolidColor(Ow.Accent),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { onDone() }),
            modifier = modifier.fillMaxWidth().semantics { contentDescription = label },
            decorationBox = { inner -> FieldFrame(value.text.isEmpty(), null, inner) },
        )
    }
}

@Composable
private fun FieldFrame(empty: Boolean, placeholder: String?, field: @Composable () -> Unit) {
    Box(
        Modifier
            .fillMaxWidth()
            .height(44.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(Ow.Card)
            .border(1.dp, Ow.Line, RoundedCornerShape(6.dp))
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (empty && placeholder != null) Text(placeholder, color = Ow.Faint, fontSize = 15.sp, maxLines = 1)
        field()
    }
}

/** Pill search field with a leading icon and a clear button. */
@Composable
fun SearchField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    height: Dp = 48.dp,
    shape: Shape = CircleShape,
    /** For a screen reader, when the placeholder does not tell enough. */
    label: String? = null,
    /** The search key of the keyboard. */
    onSearch: (() -> Unit)? = null,
) {
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        textStyle = TextStyle(color = Ow.Ink, fontSize = 15.sp),
        cursorBrush = SolidColor(Ow.Accent),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = if (onSearch != null) KeyboardActions(onSearch = { onSearch() }) else KeyboardActions.Default,
        modifier = modifier.fillMaxWidth().then(if (label != null) Modifier.semantics { contentDescription = label } else Modifier),
        decorationBox = { inner ->
            Row(
                Modifier.fillMaxWidth().height(height).clip(shape).background(Ow.Raised).padding(start = 16.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(icon, contentDescription = null, tint = Ow.Muted, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(12.dp))
                Box(Modifier.weight(1f)) {
                    if (value.isEmpty()) Text(placeholder, color = Ow.Faint, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    inner()
                }
                if (value.isNotEmpty()) {
                    OwIconButton(Icons.Default.Close, "Clear search", { onValueChange("") }, size = 32.dp, iconSize = 16.dp)
                }
            }
        },
    )
}

// --- Dialogs --------------------------------------------------------------------------------------

/** The web's modal: raised card with a title, a close button, a scrolling body and a footer. */
@Composable
fun OwDialog(
    title: String,
    onDismiss: () -> Unit,
    footer: (@Composable RowScope.() -> Unit)? = null,
    /** False for a body with a list that scrolls by itself. */
    scrolls: Boolean = true,
    content: @Composable () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier
                .padding(16.dp)
                .fillMaxWidth()
                .widthIn(max = 640.dp)
                .heightIn(max = 720.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Ow.Raised),
        ) {
            Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp, top = 16.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(title, fontSize = 20.sp, fontWeight = FontWeight.Bold, maxLines = 4, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).semantics { heading() })
                OwIconButton(Icons.Default.Close, "Close", onDismiss)
            }
            val scroll = if (scrolls) Modifier.verticalScroll(rememberScrollState()) else Modifier
            Column(Modifier.weight(1f, fill = false).then(scroll).padding(horizontal = 24.dp, vertical = 12.dp)) {
                content()
            }
            footer?.let {
                Row(
                    Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                    content = it,
                )
            }
        }
    }
}

/** Yes/no question, like the web's `confirm()`. */
@Composable
fun ConfirmDialog(text: String, confirm: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    OwDialog(
        title = "Are you sure?",
        onDismiss = onDismiss,
        footer = {
            OwButton("Cancel", onDismiss, variant = Variant.Ghost)
            OwButton(confirm, { onDismiss(); onConfirm() }, variant = Variant.Danger)
        },
    ) {
        Text(text, fontSize = 15.sp)
    }
}

// --- Media ----------------------------------------------------------------------------------------

/** Animated bars for the track that is playing. */
@Composable
fun Equalizer(paused: Boolean, modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "eq")
    Row(modifier.height(14.dp), horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.Bottom) {
        listOf(0, 180, 360).forEach { delayMs ->
            val scale by transition.animateFloat(
                initialValue = 0.3f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(tween(450, delayMillis = delayMs), RepeatMode.Reverse),
                label = "bar",
            )
            Box(
                Modifier
                    .width(3.dp)
                    .fillMaxHeight()
                    .graphicsLayer {
                        scaleY = if (paused) 0.4f else scale
                        transformOrigin = TransformOrigin(0.5f, 1f)
                    }
                    .clip(RoundedCornerShape(1.dp))
                    .background(Ow.Accent),
            )
        }
    }
}

/**
 * A grid of [columns] cards inside a LazyColumn, like the web's CardGrid (cards carry their own
 * 12dp padding, so the rows sit 4dp from the screen edge).
 */
fun <T> LazyListScope.cardGrid(items: List<T>, key: (T) -> Any, columns: Int = 2, content: @Composable (T) -> Unit) {
    items(items.chunked(columns), key = { row -> row.joinToString("|") { key(it).toString() } }) { row ->
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
            row.forEach { Box(Modifier.weight(1f)) { content(it) } }
            repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
}

/** Square card: artwork, a title and a subtitle. */
@Composable
fun MediaCard(
    art: String?,
    name: String,
    subtitle: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    highlight: Boolean = false,
    shape: Shape = RoundedCornerShape(6.dp),
    /** For a screen reader, when the name does not tell what it is. */
    description: String? = null,
    /** In place of [art]. */
    artwork: (@Composable () -> Unit)? = null,
    /** It cannot play now. */
    isAway: Boolean = false,
    /** A card that is as high as those beside it has room for so many lines below its name. */
    minLines: Int = 1,
    /** What the text below the name leads to, when that is not where the card does. */
    onSubtitle: (() -> Unit)? = null,
    overlay: @Composable (androidx.compose.foundation.layout.BoxScope.() -> Unit)? = null,
    footer: (@Composable () -> Unit)? = null,
) {
    // Large text needs more lines to say the same.
    val isLarge = minLines > 1 && LocalDensity.current.fontScale >= LARGE_TEXT
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .then(if (description != null) Modifier.semantics { contentDescription = description } else Modifier)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box {
            Box(Modifier.alpha(if (isAway) 0.35f else 1f)) {
                artwork?.invoke() ?: Art(art, name, Modifier.fillMaxWidth().aspectSquare().shadow(8.dp, shape), shape)
            }
            overlay?.invoke(this)
        }
        Column {
            Text(
                name,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp,
                color = if (highlight) Ow.Accent else if (isAway) Ow.Muted else Ow.Ink,
                maxLines = if (isLarge) 2 else 1,
                overflow = TextOverflow.Ellipsis,
            )
            subtitle?.let {
                Text(
                    it,
                    fontSize = 13.sp,
                    color = Ow.Muted,
                    minLines = minLines,
                    maxLines = if (isLarge) 4 else 2,
                    overflow = TextOverflow.Ellipsis,
                    textDecoration = if (onSubtitle != null) TextDecoration.Underline else null,
                    modifier = if (onSubtitle != null) Modifier.clickable(role = Role.Button, onClick = onSubtitle) else Modifier,
                )
            }
        }
        footer?.invoke()
    }
}

/** From this font size on, cards have more lines and pages fewer columns. */
const val LARGE_TEXT = 1.3f

fun Modifier.aspectSquare() = aspectRatio(1f)

/**
 * One track row: number, [cover], title and [subtitle], then [trailing]. The bars of a [current] song
 * take the place of the number, or lie over the cover of a row without one.
 *
 * With [onClick] the row is a button that says [clickLabel]. It lies under the text, so the artist
 * links and the buttons of the row stay on their own, for a finger and for TalkBack. [subtitle] gets
 * the padding that makes its links reach down to the edge of the row, to be easier to hit.
 *
 * With a [menu] the row ends with its button, and a long press opens it.
 */
@Composable
fun TrackRow(
    title: String,
    subtitle: @Composable (PaddingValues) -> Unit,
    cover: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    index: Int? = null,
    current: Boolean = false,
    playing: Boolean = false,
    /** Lists leave this song out. */
    banned: Boolean = false,
    /** The song, for the mark of those that are on the phone. */
    trackId: String? = null,
    onClick: (() -> Unit)? = null,
    clickLabel: String = "Play $title",
    menu: SongMenuTarget? = null,
    onMenu: () -> Unit = {},
    /** Where it is, as "3 of 12", and what can be done with it, for TalkBack. */
    place: String? = null,
    actions: List<CustomAccessibilityAction> = emptyList(),
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    val opened = rememberSongMenu()
    if (opened.open != null) LaunchedEffect(Unit) { onMenu() }
    val hold = menu?.takeUnless { it.isEmpty }
    // Read only where it is drawn and said: the row is not drawn anew for it.
    val here = trackId?.let(LocalDownloadMarks.current::of)
    val downloaded = stringResource(R.string.download_mark)
    // Such a row keeps its place, and says why nothing plays.
    val isAway = here != null && LocalWhy.current.value != null && !here.value
    val awayMark = stringResource(R.string.offline_song_mark)
    val awayText = stringResource(R.string.offline_song_away)
    val player = LocalPlayer.current
    val pad = if (onClick != null) 12.dp else 8.dp
    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(if (current) Ow.Raised.copy(alpha = 0.5f) else Color.Transparent)
            .padding(end = if (hold != null) 4.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) {
            if (onClick != null) {
                Box(
                    Modifier.matchParentSize().combinedClickable(
                        role = Role.Button,
                        onLongClickLabel = "open the menu",
                        onLongClick = hold?.let { { opened.open = it } },
                        onClick = { if (isAway && !current) player.say(awayText) else onClick() },
                    ).semantics {
                        contentDescription = clickLabel
                        val state = listOfNotNull(if (!current) null else if (playing) "Playing" else "Paused", place, downloaded.takeIf { here?.value == true }, awayMark.takeIf { isAway })
                        if (state.isNotEmpty()) stateDescription = state.joinToString()
                        if (actions.isNotEmpty()) customActions = actions
                    },
                )
            } else if (hold != null) {
                Box(Modifier.matchParentSize().onHold { opened.open = hold })
            }
            Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                if (index != null) {
                    // "100" in large text is wider.
                    Box(Modifier.widthIn(min = 32.dp)) {
                        if (current) Equalizer(paused = !playing) else Text("$index", color = Ow.Muted, fontSize = 14.sp, maxLines = 1)
                    }
                }
                Box(contentAlignment = Alignment.Center) {
                    Box(Modifier.alpha(if (isAway) 0.35f else 1f)) { cover() }
                    if (index == null && current) {
                        Box(Modifier.matchParentSize().clip(RoundedCornerShape(6.dp)).background(Color.Black.copy(alpha = 0.6f)))
                        Equalizer(paused = !playing)
                    }
                }
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Row(Modifier.padding(top = pad), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            title,
                            fontWeight = FontWeight.Medium,
                            fontSize = 14.sp,
                            // As its artists: still easy to read.
                            color = if (current) Ow.Accent else if (isAway) Ow.Muted else Ow.Ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            // The button says it already.
                            modifier = Modifier.weight(1f, fill = false).alpha(if (banned && !isAway) 0.5f else 1f)
                                .then(if (onClick != null) Modifier.clearAndSetSemantics {} else if (isAway) Modifier.semantics { stateDescription = awayMark } else Modifier),
                        )
                        if (banned) Icon(Icons.Default.Block, "Never plays", tint = Ow.Muted, modifier = Modifier.size(14.dp))
                        // The button says it already.
                        if (here != null) DownloadMark(here, if (onClick == null) downloaded else null)
                    }
                    subtitle(PaddingValues(bottom = pad))
                }
            }
        }
        trailing?.invoke(this)
        if (hold != null) SongMenu(hold, state = opened)
    }
}

/** A long press on something that does nothing when it is tapped. TalkBack has the menu's button. */
@Composable
fun Modifier.onHold(action: () -> Unit): Modifier {
    val haptic = LocalHapticFeedback.current
    val held by rememberUpdatedState(action)
    return pointerInput(Unit) {
        detectTapGestures(
            onLongPress = {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                held()
            },
        )
    }
}

/** Big page header with artwork and a gradient taken from it; [actions] sit on the fading colour below. */
@Composable
fun HeroHeader(
    color: Color,
    art: @Composable () -> Unit,
    kind: String,
    title: String,
    /** Less for a very long title. */
    titleSize: TextUnit = 36.sp,
    meta: (@Composable () -> Unit)? = null,
    actions: (@Composable RowScope.() -> Unit)? = null,
) {
    Column(Modifier.fillMaxWidth()) {
        Column(
            Modifier
                .fillMaxWidth()
                .background(Brush.verticalGradient(0f to color, 0.7f to color.copy(alpha = 0.35f), 1f to color.copy(alpha = 0.18f)))
                .padding(top = LocalTopInset.current + 32.dp, bottom = 24.dp, start = PagePad, end = PagePad),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.width(176.dp).shadow(24.dp, RoundedCornerShape(6.dp))) { art() }
            Spacer(Modifier.height(24.dp))
            Text(kind, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Text(
                title,
                fontSize = titleSize,
                lineHeight = titleSize * 1.1f,
                fontWeight = FontWeight.Black,
                letterSpacing = (-0.9).sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp).semantics { heading() },
            )
            meta?.let {
                Box(Modifier.padding(top = 12.dp)) {
                    CompositionLocalProvider(LocalContentColor provides Ow.Ink.copy(alpha = 0.8f)) { it() }
                }
            }
        }
        if (actions != null) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(color.copy(alpha = 0.18f), Color.Transparent)))
                    .padding(horizontal = PagePad, vertical = 24.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                content = actions,
            )
        }
    }
}

/** Card-surface outline used by dashed placeholders. */
val DashedBorder = BorderStroke(1.dp, Ow.Line)

/** Percent of [part] in [whole], rounded. */
fun percent(part: Int, whole: Int): Int = if (whole > 0) (part * 100.0 / whole).roundToInt() else 0
