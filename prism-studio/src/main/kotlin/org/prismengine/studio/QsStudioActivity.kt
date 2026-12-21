// SPDX-License-Identifier: Apache-2.0
package org.prismengine.studio

import android.content.Intent
import android.database.ContentObserver
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.prismengine.bridge.PrismSystemBridge
import org.prismengine.core.BaselineMd3eArchetype
import org.prismengine.core.resolvePrismColorScheme
import org.prismengine.qs.AuroraQsContract
import org.prismengine.runtime.PrismThemePublication
import org.prismengine.runtime.SystemGlassSpec

/**
 * Standalone WYSIWYG Quick Settings Studio launched via [AuroraQsContract.ACTION_QS_STUDIO].
 *
 * Unifies:
 * - Curated Prism QS presets (Stock A17, Mist Frosted, Prism Liquid Glass, iOS Fusion)
 * - MistOS 17 / Axion Compose QS layout, panel mode, header, sliders, blur, and image fill picker
 * - RisingOS Compose QS Widgets embedded inside `AxQsMixedGrid` (toggle, span, reorder, pager)
 * - Prism surface material, active/inactive tile radii, rim glow, and Recoil spring physics
 */
class QsStudioActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bridge = PrismSystemBridge(applicationContext)
        setContent {
            QsStudioRoot(
                bridge = bridge,
                onClose = { finish() },
            )
        }
    }
}

private enum class QsStudioTab(val label: String, val glyph: String) {
    PRESETS("预设与材质", "✦"),
    LAYOUT("布局与滑块", "⊞"),
    WIDGETS("Rising 小组件", "◫"),
    MEDIA_MOTION("媒体与动效", "◈"),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QsStudioRoot(
    bridge: PrismSystemBridge,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val updates = remember(context.applicationContext) {
        PrismThemePublication.observe(context.applicationContext)
    }
    var snapshot by remember { mutableStateOf(updates.current) }
    DisposableEffect(updates) {
        val unsubscribe = updates.subscribe { snapshot = it }
        onDispose { unsubscribe() }
    }
    val archetype = remember(snapshot, context.packageName) {
        snapshot.archetype(context.packageName)
    }
    val appearance = remember(archetype) {
        runCatching { archetype.appearance }.getOrDefault(BaselineMd3eArchetype.appearance)
    }
    val prismColors = resolvePrismColorScheme(appearance)

    var config by remember { mutableStateOf(AuroraQsContract.read(context.contentResolver)) }
    var glass by remember { mutableStateOf(SystemGlassSpec()) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var activeTab by rememberSaveable { mutableStateOf(QsStudioTab.PRESETS) }

    val imageFillPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            AuroraQsContract.writeSecureString(context, AuroraQsContract.KEY_AX_QS_IMAGE_FILL_URI, uri.toString())
            AuroraQsContract.writeSecureBool(context, AuroraQsContract.KEY_AX_QS_IMAGE_FILL_ENABLED, true)
            config = AuroraQsContract.read(context.contentResolver)
            statusMessage = "已应用 MistOS 激活磁贴与滑块自定义贴图"
        }
    }

    LaunchedEffect(bridge) {
        glass = withContext(Dispatchers.IO) {
            runCatching { bridge.readActiveGlass() }.getOrDefault(SystemGlassSpec())
        }
    }

    DisposableEffect(context.applicationContext) {
        val cr = context.applicationContext.contentResolver
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                config = AuroraQsContract.read(cr)
            }
        }
        AuroraQsContract.ALL_SECURE_KEYS.forEach { key ->
            cr.registerContentObserver(Settings.Secure.getUriFor(key), false, observer)
        }
        AuroraQsContract.ALL_SYSTEM_KEYS.forEach { key ->
            cr.registerContentObserver(Settings.System.getUriFor(key), false, observer)
        }
        onDispose { cr.unregisterContentObserver(observer) }
    }

    fun refreshConfig(message: String? = null) {
        config = AuroraQsContract.read(context.contentResolver)
        if (message != null) statusMessage = message
    }

    fun persistGlassAsync(spec: SystemGlassSpec) {
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { bridge.writeActiveGlass(spec) }.getOrDefault(false)
            }
            statusMessage = if (ok) "Prism 液态玻璃参数已同步" else "预览已更新（写入需系统权限）"
        }
    }

    MaterialTheme(colorScheme = prismColors) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .imePadding(),
            ) {
                // Header Bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "控制中心工坊 · QS Studio",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "MistOS 17 · RisingOS MixedGrid 小组件 · Prism 引擎",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    TextButton(onClick = onClose) {
                        Text("完成")
                    }
                }

                // Live Preview Stage
                QsPreviewStage(
                    config = config,
                    glass = glass,
                    accentColor = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                )

                if (statusMessage != null) {
                    Text(
                        text = statusMessage.orEmpty(),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
                    )
                } else {
                    Spacer(Modifier.height(8.dp))
                }

                // Tab Strip
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    QsStudioTab.entries.forEach { tab ->
                        FilterChip(
                            selected = activeTab == tab,
                            onClick = { activeTab = tab },
                            label = { Text("${tab.glyph} ${tab.label}") },
                        )
                    }
                }

                Spacer(Modifier.height(8.dp))

                // Tab Content
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    when (activeTab) {
                        QsStudioTab.PRESETS -> PresetsAndSurfacePanel(
                            config = config,
                            glass = glass,
                            onPreset = { preset ->
                                AuroraQsContract.applyPreset(context, preset)
                                refreshConfig("已应用预设：${presetLabel(preset)}")
                            },
                            onQsStyle = { style ->
                                AuroraQsContract.writeSecureInt(context, AuroraQsContract.KEY_AX_QS_STYLE, style)
                                refreshConfig()
                            },
                            onSurfaceMaterial = { material ->
                                AuroraQsContract.writeSecureString(context, AuroraQsContract.KEY_PRISM_SURFACE_MATERIAL, material)
                                AuroraQsContract.writeSecureString(context, AuroraQsContract.KEY_PRISM_PRESET, "custom")
                                refreshConfig()
                            },
                            onBlurPct = { pct ->
                                AuroraQsContract.writeSecureInt(context, AuroraQsContract.KEY_SYSTEM_BLUR_RADIUS_PCT, pct)
                                config = config.copy(blurRadiusPct = pct)
                            },
                            onRimGlowPct = { pct ->
                                AuroraQsContract.writeSecureInt(context, AuroraQsContract.KEY_PRISM_RIM_GLOW_PCT, pct)
                                config = config.copy(rimGlowPct = pct)
                            },
                            onTileRadiusActive = { dp ->
                                AuroraQsContract.writeSecureInt(context, AuroraQsContract.KEY_PRISM_TILE_RADIUS_ACTIVE, dp)
                                config = config.copy(tileRadiusActiveDp = dp)
                            },
                            onTileRadiusInactive = { dp ->
                                AuroraQsContract.writeSecureInt(context, AuroraQsContract.KEY_PRISM_TILE_RADIUS_INACTIVE, dp)
                                config = config.copy(tileRadiusInactiveDp = dp)
                            },
                            onImageFillToggle = { enabled ->
                                AuroraQsContract.writeSecureBool(context, AuroraQsContract.KEY_AX_QS_IMAGE_FILL_ENABLED, enabled)
                                config = config.copy(imageFillEnabled = enabled)
                            },
                            onPickImageFill = {
                                imageFillPicker.launch(arrayOf("image/*"))
                            },
                            onClearImageFill = {
                                AuroraQsContract.writeSecureString(context, AuroraQsContract.KEY_AX_QS_IMAGE_FILL_URI, "")
                                AuroraQsContract.writeSecureBool(context, AuroraQsContract.KEY_AX_QS_IMAGE_FILL_ENABLED, false)
                                refreshConfig("已清除自定义贴图")
                            },
                            onGlassQsToggle = { enabled ->
                                val next = glass.copy(enabled = if (enabled) true else glass.enabled, qs = enabled)
                                glass = next
                                persistGlassAsync(next)
                            },
                            onResetAll = {
                                AuroraQsContract.resetToDefaults(context)
                                refreshConfig("已恢复全部控制中心默认配置")
                            },
                        )

                        QsStudioTab.LAYOUT -> LayoutAndSlidersPanel(
                            config = config,
                            onPanelMode = { mode ->
                                AuroraQsContract.writeSecureInt(context, AuroraQsContract.KEY_AX_QS_PANEL_MODE, mode)
                                config = config.copy(panelMode = mode)
                            },
                            onLeftSide = { left ->
                                AuroraQsContract.writeSecureBool(context, AuroraQsContract.KEY_AX_QS_QUICK_PANEL_ON_LEFT, left)
                                config = config.copy(quickPanelOnLeft = left)
                            },
                            onQsColumns = { cols ->
                                AuroraQsContract.writeSecureInt(context, AuroraQsContract.KEY_AX_QS_TILE_COLUMNS, cols)
                                config = config.copy(qsTileColumns = cols)
                            },
                            onQsRows = { rows ->
                                AuroraQsContract.writeSecureInt(context, AuroraQsContract.KEY_AX_QS_TILE_ROWS, rows)
                                config = config.copy(qsTileRows = rows)
                            },
                            onHeaderMargin = { dp ->
                                AuroraQsContract.writeSecureInt(context, AuroraQsContract.KEY_AX_QS_HEADER_TOP_MARGIN, dp)
                                config = config.copy(headerTopMarginDp = dp)
                            },
                            onShowLabels = { show ->
                                AuroraQsContract.writeSecureBool(context, AuroraQsContract.KEY_AX_QS_SHOW_TILE_LABELS, show)
                                config = config.copy(showTileLabels = show)
                            },
                            onShowWeather = { show ->
                                AuroraQsContract.writeSecureBool(context, AuroraQsContract.KEY_AX_QS_SHOW_WEATHER, show)
                                config = config.copy(showWeather = show)
                            },
                            onShowDataUsage = { show ->
                                AuroraQsContract.writeSecureBool(context, AuroraQsContract.KEY_AX_QS_SHOW_DATA_USAGE, show)
                                config = config.copy(showDataUsage = show)
                            },
                            onBrightnessStyle = { style ->
                                AuroraQsContract.writeSecureInt(context, AuroraQsContract.KEY_AX_QS_BRIGHTNESS_SLIDER_STYLE, style)
                                config = config.copy(brightnessSliderStyle = style)
                            },
                            onVolumeStyle = { style ->
                                AuroraQsContract.writeSecureInt(context, AuroraQsContract.KEY_AX_QS_VOLUME_SLIDER_STYLE, style)
                                config = config.copy(volumeSliderStyle = style)
                            },
                            onResetGrid = {
                                AuroraQsContract.resetGridLayout(context)
                                statusMessage = "已重置 AxQsMixedGrid 排序与跨度"
                            },
                        )

                        QsStudioTab.WIDGETS -> RisingWidgetsPanel(
                            config = config,
                            onEnabled = { enabled ->
                                AuroraQsContract.writeSecureBool(context, AuroraQsContract.KEY_WIDGETS_ENABLED, enabled)
                                config = config.copy(widgetsEnabled = enabled)
                            },
                            onPagerEnabled = { enabled ->
                                AuroraQsContract.writeSecureBool(context, AuroraQsContract.KEY_WIDGETS_PAGER_ENABLED, enabled)
                                config = config.copy(widgetsPagerEnabled = enabled)
                            },
                            onPagerIndicator = { enabled ->
                                AuroraQsContract.writeSecureBool(context, AuroraQsContract.KEY_WIDGETS_PAGER_INDICATOR, enabled)
                                config = config.copy(widgetsPagerIndicator = enabled)
                            },
                            onShareImageFill = { enabled ->
                                AuroraQsContract.writeSecureBool(context, AuroraQsContract.KEY_WIDGETS_SHARE_IMAGE_FILL, enabled)
                                config = config.copy(widgetsShareImageFill = enabled)
                            },
                            onWidgetRadius = { dp ->
                                AuroraQsContract.writeSecureInt(context, AuroraQsContract.KEY_PRISM_WIDGET_RADIUS, dp)
                                config = config.copy(widgetRadiusDp = dp)
                            },
                            onUpdateSpecs = { specs ->
                                val serialized = AuroraQsContract.serializeWidgetSpecs(specs)
                                AuroraQsContract.writeSecureString(context, AuroraQsContract.KEY_WIDGETS_SPECS, serialized)
                                config = config.copy(widgetSpecs = specs)
                            },
                        )

                        QsStudioTab.MEDIA_MOTION -> MediaAndMotionPanel(
                            config = config,
                            onSeekbarStyle = { style ->
                                AuroraQsContract.writeSystemInt(context, AuroraQsContract.KEY_MEDIA_SEEKBAR_STYLE, style)
                                config = config.copy(mediaSeekbarStyle = style)
                            },
                            onCosShaders = { enabled ->
                                AuroraQsContract.writeSecureBool(context, AuroraQsContract.KEY_AX_QS_COS_LIGHT_SHADERS, enabled)
                                config = config.copy(cosLightShaders = enabled)
                            },
                            onTileAnim = { anim ->
                                AuroraQsContract.writeSecureString(context, AuroraQsContract.KEY_PRISM_TILE_TOGGLE_ANIM, anim)
                                config = config.copy(tileToggleAnim = anim)
                            },
                            onRecoilStiffness = { stiffness ->
                                AuroraQsContract.writeSecureInt(context, AuroraQsContract.KEY_PRISM_RECOIL_STIFFNESS, stiffness)
                                config = config.copy(recoilStiffness = stiffness)
                            },
                            onRecoilDamping = { dampingX100 ->
                                AuroraQsContract.writeSecureInt(context, AuroraQsContract.KEY_PRISM_RECOIL_DAMPING_X100, dampingX100)
                                config = config.copy(recoilDampingX100 = dampingX100)
                            },
                        )
                    }
                    Spacer(Modifier.height(20.dp))
                }
            }
        }
    }
}

@Composable
private fun QsPreviewStage(
    config: AuroraQsContract.Config,
    glass: SystemGlassSpec,
    accentColor: Color,
    modifier: Modifier = Modifier,
) {
    val stageShape = RoundedCornerShape(26.dp)
    val activeShape = RoundedCornerShape(config.tileRadiusActiveDp.dp)
    val inactiveShape = RoundedCornerShape(config.tileRadiusInactiveDp.dp)
    val widgetShape = RoundedCornerShape(config.widgetRadiusDp.dp)
    val rimAlpha = (config.rimGlowIntensity * 0.55f).coerceIn(0f, 0.7f)
    val surfaceAlpha = when (config.surfaceMaterial) {
        "liquid_glass" -> 0.22f
        "mist_frosted" -> 0.28f
        "frosted_outline" -> 0.14f
        else -> 0.34f
    }

    Box(
        modifier = modifier
            .clip(stageShape)
            .background(
                Brush.linearGradient(
                    listOf(Color(0xFF151E34), Color(0xFF221A3D), Color(0xFF122738)),
                ),
            )
            .border(1.dp, Color.White.copy(alpha = 0.18f + rimAlpha * 0.4f), stageShape)
            .padding(14.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = buildString {
                        append(if (config.isSeparateMode) "分离控制中心" else "一体化面板")
                        if (config.showWeather) append(" · 22°C 晴")
                        if (config.showDataUsage) append(" · 1.2 GB")
                    },
                    color = Color.White.copy(alpha = 0.88f),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "模糊 ${config.blurRadiusPct}% · ${surfaceLabel(config.surfaceMaterial)}",
                    color = Color.White.copy(alpha = 0.65f),
                    fontSize = 10.sp,
                )
            }

            if (config.widgetsEnabled && config.widgetSpecs.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    config.widgetSpecs.take(2).forEachIndexed { idx, spec ->
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(62.dp)
                                .clip(widgetShape)
                                .background(
                                    if (idx == 0 && config.imageFillEnabled && config.widgetsShareImageFill) {
                                        Brush.linearGradient(listOf(accentColor, Color(0xFF7B61FF)))
                                    } else {
                                        Brush.linearGradient(
                                            listOf(
                                                Color.White.copy(alpha = surfaceAlpha),
                                                Color.White.copy(alpha = surfaceAlpha * 0.65f),
                                            ),
                                        )
                                    },
                                )
                                .border(1.dp, Color.White.copy(alpha = 0.2f + rimAlpha), widgetShape)
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                        ) {
                            Column(verticalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxSize()) {
                                Text(
                                    text = "${widgetLabel(spec.id)} (${spec.spanTag})",
                                    color = Color.White,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = if (spec.id == "media") {
                                        "进度条：${seekbarLabel(config.mediaSeekbarStyle)}"
                                    } else if (glass.enabled && glass.qs) {
                                        "Prism 液态玻璃"
                                    } else {
                                        "AxQsMixedGrid 控件"
                                    },
                                    color = Color.White.copy(alpha = 0.72f),
                                    fontSize = 10.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
                if (config.widgetsPagerEnabled && config.widgetsPagerIndicator) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        repeat(3) { dot ->
                            Box(
                                modifier = Modifier
                                    .padding(horizontal = 3.dp)
                                    .size(if (dot == 0) 6.dp else 4.dp)
                                    .clip(CircleShape)
                                    .background(Color.White.copy(alpha = if (dot == 0) 0.9f else 0.35f)),
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val samples = listOf("Wi-Fi" to true, "蓝牙" to true, "手电筒" to false, "勿扰" to false)
                samples.take(config.qsTileColumns.coerceIn(2, 4)).forEach { (title, active) ->
                    val shape = if (active) activeShape else inactiveShape
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(44.dp)
                            .clip(shape)
                            .background(
                                if (active) {
                                    if (config.imageFillEnabled) {
                                        Brush.linearGradient(listOf(accentColor, Color(0xFF00C2FF)))
                                    } else {
                                        Brush.linearGradient(listOf(accentColor, accentColor.copy(alpha = 0.85f)))
                                    }
                                } else {
                                    Brush.linearGradient(
                                        listOf(
                                            Color.White.copy(alpha = surfaceAlpha),
                                            Color.White.copy(alpha = surfaceAlpha),
                                        ),
                                    )
                                },
                            )
                            .border(1.dp, Color.White.copy(alpha = if (active) 0.35f + rimAlpha else 0.16f), shape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (config.showTileLabels) title else title.take(1),
                            color = Color.White,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PresetsAndSurfacePanel(
    config: AuroraQsContract.Config,
    glass: SystemGlassSpec,
    onPreset: (String) -> Unit,
    onQsStyle: (Int) -> Unit,
    onSurfaceMaterial: (String) -> Unit,
    onBlurPct: (Int) -> Unit,
    onRimGlowPct: (Int) -> Unit,
    onTileRadiusActive: (Int) -> Unit,
    onTileRadiusInactive: (Int) -> Unit,
    onImageFillToggle: (Boolean) -> Unit,
    onPickImageFill: () -> Unit,
    onClearImageFill: () -> Unit,
    onGlassQsToggle: (Boolean) -> Unit,
    onResetAll: () -> Unit,
) {
    QsSectionCard("一键风格预设") {
        QsChipRow(
            options = AuroraQsContract.PRISM_PRESETS,
            selected = config.prismPreset,
            labelOf = ::presetLabel,
            onSelect = onPreset,
        )
        QsToggleRow(
            title = "启用 MistOS / Axion 自定义 Compose QS",
            subtitle = "关闭后回退至 Android 17 原生控制中心",
            checked = config.isCustomQsEnabled,
            onCheckedChange = { onQsStyle(if (it) 1 else 0) },
        )
    }

    QsSectionCard("Prism 表面材质与液态玻璃") {
        QsChipRow(
            options = AuroraQsContract.SURFACE_MATERIALS,
            selected = config.surfaceMaterial,
            labelOf = ::surfaceLabel,
            onSelect = onSurfaceMaterial,
        )
        QsToggleRow(
            title = "同步开启 Prism 全局 QS 液态玻璃（glass.json）",
            subtitle = "由 Prism AGSL RuntimeShader 统一渲染折射与高光",
            checked = glass.enabled && glass.qs,
            onCheckedChange = onGlassQsToggle,
        )
        QsToggleRow(
            title = "激活磁贴与滑块自定义图片填充（MistOS）",
            subtitle = if (config.imageFillUri.isNotBlank()) "已设置贴图，自动计算前景反差色" else "用自选图片替代主色填充激活态磁贴与滑块",
            checked = config.imageFillEnabled,
            onCheckedChange = onImageFillToggle,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = onPickImageFill,
                modifier = Modifier.weight(1f),
            ) {
                Text("选择填充图片")
            }
            OutlinedButton(
                onClick = onClearImageFill,
                enabled = config.imageFillUri.isNotBlank(),
                modifier = Modifier.weight(1f),
            ) {
                Text("清除贴图")
            }
        }
        QsIntSliderRow("QS 背景模糊半径", "${config.blurRadiusPct}%", config.blurRadiusPct, 0..100, onBlurPct)
        QsIntSliderRow("方向性发光描边强度", "${config.rimGlowPct}%", config.rimGlowPct, 0..100, onRimGlowPct)
        QsIntSliderRow("激活磁贴圆角", "${config.tileRadiusActiveDp} dp", config.tileRadiusActiveDp, 8..32, onTileRadiusActive)
        QsIntSliderRow("未激活磁贴圆角", "${config.tileRadiusInactiveDp} dp", config.tileRadiusInactiveDp, 8..32, onTileRadiusInactive)
        OutlinedButton(onClick = onResetAll, modifier = Modifier.fillMaxWidth()) {
            Text("↺ 恢复全部控制中心默认配置")
        }
    }
}

@Composable
private fun LayoutAndSlidersPanel(
    config: AuroraQsContract.Config,
    onPanelMode: (Int) -> Unit,
    onLeftSide: (Boolean) -> Unit,
    onQsColumns: (Int) -> Unit,
    onQsRows: (Int) -> Unit,
    onHeaderMargin: (Int) -> Unit,
    onShowLabels: (Boolean) -> Unit,
    onShowWeather: (Boolean) -> Unit,
    onShowDataUsage: (Boolean) -> Unit,
    onBrightnessStyle: (Int) -> Unit,
    onVolumeStyle: (Int) -> Unit,
    onResetGrid: () -> Unit,
) {
    QsSectionCard("面板模式与网格（MistOS 17）") {
        QsToggleRow(
            title = "分离式控制中心（Separate Mode）",
            subtitle = "左右侧分别下拉通知中心与控制中心",
            checked = config.isSeparateMode,
            onCheckedChange = { onPanelMode(if (it) 1 else 0) },
        )
        if (config.isSeparateMode) {
            QsToggleRow(
                title = "左侧下拉唤出控制中心",
                subtitle = "默认右侧下拉唤出控制中心",
                checked = config.quickPanelOnLeft,
                onCheckedChange = onLeftSide,
            )
        }
        QsIntSliderRow("展开列数", "${config.qsTileColumns} 列", config.qsTileColumns, 2..6, onQsColumns)
        QsIntSliderRow("展开行数", "${config.qsTileRows} 行", config.qsTileRows, 2..6, onQsRows)
        QsIntSliderRow("Header 顶部边距", "${config.headerTopMarginDp} dp", config.headerTopMarginDp, 0..40, onHeaderMargin)
        QsToggleRow("显示磁贴文字标签", "隐藏后呈现更紧凑的纯图标矩阵", config.showTileLabels, onShowLabels)
        QsToggleRow("Header 显示天气", "复用 OmniJaws 天气源", config.showWeather, onShowWeather)
        QsToggleRow("Header 显示当日流量", "实时显示移动数据/Wi-Fi 消耗", config.showDataUsage, onShowDataUsage)
    }

    QsSectionCard("垂直滑块与布局重置") {
        QsToggleRow(
            title = "亮度滑块使用 Platform 风格",
            subtitle = "关闭时使用 Material 3 Expressive 风格",
            checked = config.brightnessSliderStyle == 1,
            onCheckedChange = { onBrightnessStyle(if (it) 1 else 0) },
        )
        QsToggleRow(
            title = "音量滑块使用 Platform 风格",
            subtitle = "关闭时使用 Material 3 Expressive 风格",
            checked = config.volumeSliderStyle == 1,
            onCheckedChange = { onVolumeStyle(if (it) 1 else 0) },
        )
        OutlinedButton(onClick = onResetGrid, modifier = Modifier.fillMaxWidth()) {
            Text("重置 AxQsMixedGrid 排序与跨度")
        }
    }
}

@Composable
private fun RisingWidgetsPanel(
    config: AuroraQsContract.Config,
    onEnabled: (Boolean) -> Unit,
    onPagerEnabled: (Boolean) -> Unit,
    onPagerIndicator: (Boolean) -> Unit,
    onShareImageFill: (Boolean) -> Unit,
    onWidgetRadius: (Int) -> Unit,
    onUpdateSpecs: (List<AuroraQsContract.WidgetSpec>) -> Unit,
) {
    QsSectionCard("RisingOS Compose 小组件（AxQsMixedGrid 原生融合）") {
        QsToggleRow(
            title = "启用 RisingOS 小组件",
            subtitle = "作为一等 Compose 控件加入 AxQsMixedGrid，支持拖拽与跨度缩放",
            checked = config.widgetsEnabled,
            onCheckedChange = onEnabled,
        )
        QsToggleRow(
            title = "启用卡片槽位横向翻页（Pager）",
            subtitle = "同一区域内左右滑动切换音乐、天气与快捷工具页",
            checked = config.widgetsPagerEnabled,
            onCheckedChange = onPagerEnabled,
        )
        QsToggleRow(
            title = "显示翻页圆点指示器",
            subtitle = "在翻页小组件底部显示动态页码指示",
            checked = config.widgetsPagerIndicator,
            onCheckedChange = onPagerIndicator,
        )
        QsToggleRow(
            title = "小组件同步继承 MistOS 图片填充",
            subtitle = "激活态小组件按钮与媒体高亮共享自定义贴图",
            checked = config.widgetsShareImageFill,
            onCheckedChange = onShareImageFill,
        )
        QsIntSliderRow("小组件圆角半径", "${config.widgetRadiusDp} dp", config.widgetRadiusDp, 12..36, onWidgetRadius)
    }

    QsSectionCard("已启用小组件与跨度编排") {
        AuroraQsContract.WIDGET_CATALOG.forEach { widgetId ->
            val current = config.widgetSpecs.firstOrNull { it.id == widgetId }
            val isEnabled = current != null
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = widgetLabel(widgetId),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Switch(
                        checked = isEnabled,
                        onCheckedChange = { checked ->
                            val next = if (checked) {
                                val defSpan = AuroraQsContract.defaultSpanFor(widgetId).split('x')
                                config.widgetSpecs + AuroraQsContract.WidgetSpec(
                                    id = widgetId,
                                    colSpan = defSpan[0].toInt(),
                                    rowSpan = defSpan[1].toInt(),
                                )
                            } else {
                                config.widgetSpecs.filterNot { it.id == widgetId }
                            }
                            onUpdateSpecs(next)
                        },
                    )
                }
                if (current != null) {
                    QsChipRow(
                        options = AuroraQsContract.WIDGET_SPANS,
                        selected = current.spanTag,
                        labelOf = { it },
                        onSelect = { span ->
                            val dims = span.split('x')
                            val next = config.widgetSpecs.map { item ->
                                if (item.id == widgetId) {
                                    item.copy(colSpan = dims[0].toInt(), rowSpan = dims[1].toInt())
                                } else {
                                    item
                                }
                            }
                            onUpdateSpecs(next)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun MediaAndMotionPanel(
    config: AuroraQsContract.Config,
    onSeekbarStyle: (Int) -> Unit,
    onCosShaders: (Boolean) -> Unit,
    onTileAnim: (String) -> Unit,
    onRecoilStiffness: (Int) -> Unit,
    onRecoilDamping: (Int) -> Unit,
) {
    QsSectionCard("媒体进度条与 Shader 光影（MistOS / Lunaris）") {
        Text("媒体进度条样式（实时热切换）", style = MaterialTheme.typography.labelLarge)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AuroraQsContract.MEDIA_SEEKBAR_STYLES.forEach { style ->
                FilterChip(
                    selected = config.mediaSeekbarStyle == style,
                    onClick = { onSeekbarStyle(style) },
                    label = { Text(seekbarLabel(style)) },
                )
            }
        }
        QsToggleRow(
            title = "COS 状态扫光与媒体涟漪 Shader",
            subtitle = "由 LightShaders 驱动媒体卡片与状态切换光影",
            checked = config.cosLightShaders,
            onCheckedChange = onCosShaders,
        )
    }

    QsSectionCard("Axion Recoil 弹簧与磁贴点击动效") {
        Text("磁贴切换动效", style = MaterialTheme.typography.labelLarge)
        QsChipRow(
            options = AuroraQsContract.TILE_TOGGLE_ANIMS,
            selected = config.tileToggleAnim,
            labelOf = ::tileAnimLabel,
            onSelect = onTileAnim,
        )
        QsIntSliderRow("Recoil 弹簧刚度", "${config.recoilStiffness}", config.recoilStiffness, 150..900, onRecoilStiffness)
        QsIntSliderRow(
            label = "Recoil 阻尼比",
            valueText = String.format(Locale.US, "%.2f", config.recoilDampingRatio),
            value = config.recoilDampingX100,
            range = 50..100,
            onValueChange = onRecoilDamping,
        )
    }
}

@Composable
private fun QsSectionCard(
    title: String,
    content: @Composable () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            content()
        }
    }
}

@Composable
private fun QsToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun QsIntSliderRow(
    label: String,
    valueText: String,
    value: Int,
    range: IntRange,
    onValueChange: (Int) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            Text(valueText, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
        Slider(
            value = value.coerceIn(range.first, range.last).toFloat(),
            onValueChange = { onValueChange(it.roundToInt().coerceIn(range.first, range.last)) },
            valueRange = range.first.toFloat()..range.last.toFloat(),
        )
    }
}

@Composable
private fun QsChipRow(
    options: List<String>,
    selected: String,
    labelOf: (String) -> String,
    onSelect: (String) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        options.forEach { id ->
            FilterChip(
                selected = selected == id,
                onClick = { onSelect(id) },
                label = { Text(labelOf(id)) },
            )
        }
    }
}

private fun presetLabel(id: String): String = when (id) {
    "stock_a17" -> "原生 A17"
    "mist_frosted" -> "Mist 磨砂"
    "prism_liquid_glass" -> "Prism 液态玻璃"
    "ios_fusion" -> "iOS 融合"
    "custom" -> "自定义"
    else -> id
}

private fun surfaceLabel(id: String): String = when (id) {
    "m3_expressive" -> "M3 Expressive"
    "liquid_glass" -> "液态玻璃"
    "mist_frosted" -> "Mist 磨砂"
    "frosted_outline" -> "描边磨砂"
    else -> id
}

private fun seekbarLabel(style: Int): String = when (style) {
    0 -> "默认"
    1 -> "Waveform"
    2 -> "Glowing 发光"
    3 -> "Gradient Wave"
    4 -> "COS"
    else -> "默认"
}

private fun tileAnimLabel(id: String): String = when (id) {
    "none" -> "无"
    "bounce" -> "弹性缩放"
    "prism_ripple" -> "Prism 涟漪"
    "flip" -> "翻转"
    "rotate" -> "旋转"
    else -> id
}

private fun widgetLabel(id: String): String = when (id) {
    "media" -> "迷你媒体卡片"
    "connectivity" -> "连接性矩阵"
    "weather" -> "OmniJaws 天气"
    "access" -> "快捷工具条"
    "memory" -> "内存清理"
    "sliders" -> "复合滑块卡"
    else -> id
}
