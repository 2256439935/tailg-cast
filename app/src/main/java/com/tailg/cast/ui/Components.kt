package com.tailg.cast.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SelectableChipColors
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.tailg.cast.CarQr
import com.tailg.cast.ui.theme.TailgTheme

@Composable
fun SectionCard(
    title: String,
    subtitle: String? = null,
    icon: ImageVector? = null,
    iconPainter: Painter? = null,
    helpText: String? = null,
    action: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    var showHelp by remember { mutableStateOf(false) }
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (iconPainter != null || icon != null) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                        modifier = Modifier
                            .padding(end = 10.dp)
                            .size(32.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            when {
                                iconPainter != null -> Icon(
                                    painter = iconPainter,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp),
                                )
                                icon != null -> Icon(
                                    imageVector = icon,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    val hasHelp = !helpText.isNullOrBlank()
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = if (hasHelp) {
                            Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable { showHelp = true }
                        } else {
                            Modifier
                        },
                    ) {
                        Text(
                            title,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 16.sp,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (hasHelp) {
                            Box(
                                modifier = Modifier.size(26.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    Icons.Filled.Info,
                                    contentDescription = "说明",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }
                    if (!subtitle.isNullOrBlank()) {
                        Text(
                            subtitle,
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (action != null) {
                    Box(Modifier.padding(start = 8.dp)) {
                        action()
                    }
                }
            }
            content()
        }
    }
    if (showHelp && !helpText.isNullOrBlank()) {
        AlertDialog(
            onDismissRequest = { showHelp = false },
            title = { Text(title) },
            text = { Text(helpText, fontSize = 13.sp, lineHeight = 20.sp) },
            confirmButton = {
                TextButton(onClick = { showHelp = false }) { Text("知道了") }
            },
        )
    }
}

@Composable
fun StatusLine(name: String, state: String, ok: Boolean, warn: Boolean = false) {
    val c = TailgTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val dotColor = when {
            warn -> c.warn
            ok -> c.ok
            else -> c.mutedDot
        }
        Box(
            Modifier
                .size(8.dp)
                .background(dotColor, CircleShape),
        )
        Text(
            name,
            modifier = Modifier
                .padding(start = 10.dp)
                .weight(1f),
            fontSize = 14.sp,
        )
        Text(
            state,
            fontSize = 12.sp,
            color = when {
                warn -> c.warnText
                ok -> c.okText
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
    }
}

@Composable
fun InfoLine(label: String, value: String, copyable: Boolean = false) {
    val ctx = LocalContext.current
    val canCopy = copyable && value.isNotBlank() && value != "—"
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (canCopy) {
                    Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable { copyToClipboard(ctx, label, value) }
                        .padding(vertical = 2.dp)
                } else {
                    Modifier
                },
            ),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            fontSize = 13.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = 12.dp),
        )
        Text(
            value.ifBlank { "—" },
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
fun StatTile(
    label: String,
    value: String,
    unit: String = "",
    modifier: Modifier = Modifier,
    valueMuted: Boolean = false,
    showChevron: Boolean = true,
    onClick: (() -> Unit)? = null,
) {
    val content: @Composable () -> Unit = {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(label, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (onClick != null && showChevron) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "详情",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Icon(
                            Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = "查看${label}详情",
                            modifier = Modifier.size(14.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    value,
                    fontSize = if (valueMuted) 15.sp else 22.sp,
                    fontWeight = if (valueMuted) FontWeight.Medium else FontWeight.SemiBold,
                    color = if (valueMuted) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    modifier = if (valueMuted) Modifier.padding(top = 4.dp, bottom = 2.dp) else Modifier,
                )
                if (unit.isNotBlank() && value != "—" && !valueMuted) {
                    Text(
                        unit,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(start = 3.dp, bottom = 3.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
    if (onClick != null) {
        Surface(
            onClick = onClick,
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.28f)),
            modifier = modifier,
            content = content,
        )
    } else {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = modifier,
            content = content,
        )
    }
}

@Composable
private fun styledFilterChipColors(): SelectableChipColors = FilterChipDefaults.filterChipColors(
    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
)

@Composable
private fun styledFilterChipBorder(selected: Boolean): BorderStroke =
    FilterChipDefaults.filterChipBorder(
        enabled = true,
        selected = selected,
        borderColor = MaterialTheme.colorScheme.outlineVariant,
        selectedBorderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.55f),
        borderWidth = 1.dp,
        selectedBorderWidth = 1.dp,
    )

@Composable
fun ChipRow(
    options: List<String>,
    selected: String?,
    modifier: Modifier = Modifier,
    onSelect: (String) -> Unit,
) {
    Row(
        modifier = modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        options.forEach { option ->
            val isSelected = option == selected
            FilterChip(
                selected = isSelected,
                onClick = { onSelect(option) },
                label = { Text(option, fontSize = 13.sp, maxLines = 1) },
                colors = styledFilterChipColors(),
                border = styledFilterChipBorder(isSelected),
            )
        }
    }
}

/** 自动换行的筛选块，选项多时比横向滚动更容易看到全部。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChipFlow(
    options: List<String>,
    selected: String?,
    onSelect: (String) -> Unit,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        options.forEach { option ->
            val isSelected = option == selected
            FilterChip(
                selected = isSelected,
                onClick = { onSelect(option) },
                label = { Text(option, fontSize = 13.sp) },
                colors = styledFilterChipColors(),
                border = styledFilterChipBorder(isSelected),
            )
        }
    }
}

@Composable
fun ChipGrid(
    options: List<String>,
    selected: String?,
    columns: Int = 3,
    onSelect: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        options.chunked(columns).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { option ->
                    val isSelected = option == selected
                    FilterChip(
                        selected = isSelected,
                        onClick = { onSelect(option) },
                        label = {
                            Text(
                                option,
                                fontSize = 13.sp,
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        },
                        colors = styledFilterChipColors(),
                        border = styledFilterChipBorder(isSelected),
                        modifier = Modifier.weight(1f),
                    )
                }
                repeat(columns - row.size) {
                    Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
fun SettingField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String = "",
    password: Boolean = false,
    number: Boolean = false,
    decimal: Boolean = false,
    modifier: Modifier = Modifier.fillMaxWidth(),
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label, fontSize = 12.sp) },
        placeholder = { Text(placeholder, fontSize = 13.sp) },
        singleLine = true,
        visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = when {
            decimal -> KeyboardOptions(keyboardType = KeyboardType.Decimal)
            number -> KeyboardOptions(keyboardType = KeyboardType.Number)
            else -> KeyboardOptions.Default
        },
        modifier = modifier,
    )
}

@Composable
fun EmptyHint(text: String) {
    Text(
        text,
        fontSize = 12.sp,
        lineHeight = 18.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** 通用详情弹窗：标题 + 可滚动内容 + 关闭。次要设置都塞进这里，主页只留入口。 */
@Composable
fun DetailDialog(
    title: String,
    onClose: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                content = content,
            )
        },
        confirmButton = {
            TextButton(onClick = onClose) { Text("关闭") }
        },
    )
}

/** 次要功能的入口行，点开弹窗或二级页。 */
@Composable
fun ActionRow(
    title: String,
    subtitle: String = "",
    icon: ImageVector? = null,
    iconPainter: Painter? = null,
    badge: String? = null,
    badgeTone: PillTone = PillTone.Neutral,
    subtitleMaxLines: Int = 2,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.72f),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            when {
                iconPainter != null -> Icon(
                    painter = iconPainter,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .padding(end = 10.dp)
                        .size(20.dp),
                )
                icon != null -> Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .padding(end = 10.dp)
                        .size(20.dp),
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                if (subtitle.isNotBlank()) {
                    Text(
                        subtitle,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        maxLines = subtitleMaxLines,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (!badge.isNullOrBlank()) {
                StatusPill(
                    badge,
                    badgeTone,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
            Icon(
                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                modifier = Modifier
                    .padding(start = 6.dp)
                    .size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** 带图标的紧凑操作瓷砖，用于远控与车机控制网格。 */
@Composable
fun QuickTileButton(
    label: String,
    icon: ImageVector? = null,
    iconPainter: Painter? = null,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    tone: PillTone = PillTone.Info,
    onClick: () -> Unit,
) {
    val c = TailgTheme.colors
    val bg = if (enabled) {
        when (tone) {
            PillTone.Ok -> c.okContainer
            PillTone.Warn -> c.warnContainer
            PillTone.Bad -> c.badContainer
            PillTone.Info -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f)
            PillTone.Neutral -> MaterialTheme.colorScheme.surfaceVariant
        }
    } else {
        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
    }
    val fg = if (enabled) {
        when (tone) {
            PillTone.Ok -> c.okText
            PillTone.Warn -> c.warnText
            PillTone.Bad -> c.badText
            PillTone.Info -> MaterialTheme.colorScheme.onPrimaryContainer
            PillTone.Neutral -> MaterialTheme.colorScheme.onSurface
        }
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
    }
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = bg,
        modifier = modifier
            .height(54.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        ) {
            when {
                iconPainter != null -> Icon(
                    painter = iconPainter,
                    contentDescription = null,
                    tint = fg,
                    modifier = Modifier.size(18.dp),
                )
                icon != null -> Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = fg,
                    modifier = Modifier.size(18.dp),
                )
            }
            Text(
                label,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = fg,
                maxLines = 1,
            )
        }
    }
}

enum class PillTone { Ok, Warn, Bad, Info, Neutral }

@Composable
fun StatusPill(
    text: String,
    tone: PillTone = PillTone.Neutral,
    modifier: Modifier = Modifier,
) {
    val c = TailgTheme.colors
    val fg = when (tone) {
        PillTone.Ok -> c.okText
        PillTone.Warn -> c.warnText
        PillTone.Bad -> c.badText
        PillTone.Info -> MaterialTheme.colorScheme.primary
        PillTone.Neutral -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val bg = when (tone) {
        PillTone.Ok -> c.okContainer
        PillTone.Warn -> c.warnContainer
        PillTone.Bad -> c.badContainer
        PillTone.Info -> MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
        PillTone.Neutral -> MaterialTheme.colorScheme.surfaceVariant
    }
    Surface(shape = RoundedCornerShape(50), color = bg, modifier = modifier) {
        Text(
            text,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = fg,
        )
    }
}

/**
 * 自适应信息网格：短字段按列排布，长编码（如车架号、ICCID、整车编码）自动独占整行避免断行。
 */
@Composable
fun InfoGrid(
    items: List<Pair<String, String>>,
    columns: Int = 2,
    copyable: Boolean = false,
) {
    if (items.isEmpty()) return
    val ctx = LocalContext.current
    val rows = remember(items, columns) {
        val out = mutableListOf<List<Pair<String, String>>>()
        val buf = mutableListOf<Pair<String, String>>()
        for (item in items) {
            if (item.second.length > 16 || columns <= 1) {
                if (buf.isNotEmpty()) {
                    out += buf.toList()
                    buf.clear()
                }
                out += listOf(item)
            } else {
                buf += item
                if (buf.size == columns) {
                    out += buf.toList()
                    buf.clear()
                }
            }
        }
        if (buf.isNotEmpty()) out += buf.toList()
        out
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        rows.forEach { row ->
            val isLongFullRow = row.size == 1 && row[0].second.length > 16
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                row.forEach { (label, value) ->
                    val canCopy = copyable && value.isNotBlank() && value != "—"
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .then(
                                if (canCopy) {
                                    Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .clickable { copyToClipboard(ctx, label, value) }
                                        .padding(vertical = 2.dp)
                                } else {
                                    Modifier
                                },
                            ),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            label,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            value.ifBlank { "—" },
                            fontSize = 13.sp,
                            lineHeight = 18.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
                if (!isLongFullRow) {
                    repeat(columns - row.size) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

fun copyToClipboard(ctx: Context, label: String, text: String) {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
    Toast.makeText(ctx, "已复制$label", Toast.LENGTH_SHORT).show()
}

@Composable
fun CarPairDialog(
    initialSsid: String,
    initialPass: String,
    onConnectCar: (String, String) -> Unit,
    onForgetWifi: () -> Unit,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    var ssid by remember(initialSsid) { mutableStateOf(initialSsid) }
    var pass by remember(initialPass) { mutableStateOf(initialPass) }

    val scanLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
        val text = result.contents
        if (text.isNullOrBlank()) return@rememberLauncherForActivityResult
        val info = CarQr.parse(text)
        if (info == null) {
            Toast.makeText(
                ctx,
                "这个二维码只有下载地址，没有 Wi-Fi 信息；请扫车机 Wi-Fi 页的二维码",
                Toast.LENGTH_LONG,
            ).show()
            return@rememberLauncherForActivityResult
        }
        ssid = info.ssid
        pass = info.password
        Toast.makeText(ctx, "已识别 ${info.ssid}，正在连接…", Toast.LENGTH_SHORT).show()
        onConnectCar(info.ssid, info.password)
        onDismiss()
    }
    val cameraPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            scanLauncher.launch(carQrScanOptions())
        } else {
            Toast.makeText(ctx, "需要相机权限才能扫码", Toast.LENGTH_SHORT).show()
        }
    }
    fun launchScan() {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            scanLauncher.launch(carQrScanOptions())
        } else {
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    DetailDialog("车机 Wi-Fi / 蓝牙配对", onClose = onDismiss) {
        FilledTonalButton(
            onClick = { launchScan() },
            modifier = Modifier
                .fillMaxWidth()
                .height(46.dp),
        ) { Text("扫车机二维码配对") }
        SettingField("热点 / 蓝牙名称", ssid, { ssid = it }, "TL_c37282ba633")
        SettingField("热点密码", pass, { pass = it }, "车机热点密码", password = true)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = {
                    onConnectCar(ssid.trim(), pass)
                    onDismiss()
                },
                modifier = Modifier
                    .weight(1f)
                    .height(46.dp),
            ) { Text("保存并连接") }
            FilledTonalButton(
                onClick = {
                    onForgetWifi()
                    onDismiss()
                },
                modifier = Modifier
                    .weight(1f)
                    .height(46.dp),
            ) { Text("忘记网络") }
        }
    }
}

private fun carQrScanOptions(): ScanOptions = ScanOptions().apply {
    setDesiredBarcodeFormats(ScanOptions.QR_CODE)
    setPrompt("对准车机屏幕上的二维码")
    setBeepEnabled(false)
    setOrientationLocked(false)
    setBarcodeImageEnabled(false)
}
