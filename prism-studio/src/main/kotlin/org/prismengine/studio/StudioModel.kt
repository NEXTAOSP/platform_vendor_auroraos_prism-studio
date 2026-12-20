// SPDX-License-Identifier: Apache-2.0
package org.prismengine.studio

import android.app.Application
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import org.prismengine.bridge.PrismSystemBridge
import org.prismengine.importers.MtzToPrismConverter
import org.prismengine.runtime.*

private const val MAX_IMPORT_BYTES = 128L * 1024 * 1024
private const val TAG = "PrismStudio"
private const val BASELINE_ASSET = "md3-expressive.prism"
private const val NEKOHA_ASSET = "nekoha-shizuku.prism"

internal enum class MixSource { Default, Imported }

internal data class StudioState(
    val snapshot: PackSnapshot = PackSnapshot(),
    val ready: Boolean = false,
    val message: String? = null,
    val importReport: String? = null,
    val mixDonor: PrismPack? = null,
    val glass: SystemGlassSpec = SystemGlassSpec(),
    val motion: SystemMotionSpec = SystemMotionSpec(),
    val volumePanel: SystemVolumePanelSpec = SystemVolumePanelSpec(),
    val powerMenu: SystemPowerMenuSpec = SystemPowerMenuSpec(),
    val batteryBar: SystemBatteryBarSpec = SystemBatteryBarSpec(),
    val cutoutRing: SystemCutoutRingSpec = SystemCutoutRingSpec(),
    val dynamicBar: SystemDynamicBarSpec = SystemDynamicBarSpec(),
)

internal class StudioModel(private val app: Application) : AndroidViewModel(app) {
    private val session = PackSession(PrismThemePublication.sessionDirectory(app))
    private val systemBridge = PrismSystemBridge(app)
    private val imports = File(app.cacheDir, "prism-import")
    private val settings = app.getSharedPreferences("studio", 0)
    private val writes = Mutex()
    private val mutableState = MutableStateFlow(StudioState())
    val state = mutableState.asStateFlow()
    private var subscription: PackSubscription? = null
    private var baseline: PrismPack? = null
    private var bridgeWarning: String? = null
    private val bridgeJson = Json { encodeDefaults = true }
    private val dirtySystemOverrides = mutableSetOf<String>()

    var section: String
        get() = settings.getString("section", "themes") ?: "themes"
        set(value) { settings.edit().putString("section", value).apply() }

    init {
        run("启动") {
            baseline = app.assets.open(BASELINE_ASSET).use { PackIo.import(it, imports) }
            subscription = PackSubscription(session) {
                viewModelScope.launch {
                    writes.withLock {
                        val latest = withContext(Dispatchers.IO) { session.load() }
                        val existing = mutableState.value
                        val previous = existing.snapshot
                        if (!latest.matches(previous) &&
                            !(latest.pack == null && latest.diagnostic == null && previous.diagnostic != null)) {
                            mutableState.value = existing.copy(snapshot = latest)
                        }
                    }
                }
            }
            val loaded = session.load()
            val seeded = if (loaded.pack == null && loaded.diagnostic == null && baseline != null) {
                publish(session.activate(requireNotNull(baseline)))
            } else {
                loaded
            }
            StudioState(
                snapshot = seeded,
                ready = true,
                glass = systemBridge.readActiveGlass(),
                motion = systemBridge.readActiveMotion(),
                volumePanel = systemBridge.readActiveVolumePanel(),
                powerMenu = systemBridge.readActivePowerMenu(),
                batteryBar = systemBridge.readActiveBatteryBar(),
                cutoutRing = systemBridge.readActiveCutoutRing(),
                dynamicBar = systemBridge.readActiveDynamicBar(),
            )
        }
    }

    fun updateGlass(transform: (SystemGlassSpec) -> SystemGlassSpec) = run("更新液态玻璃") { current ->
        val next = transform(current.glass)
        if (next == current.glass) return@run current
        val ok = systemBridge.writeActiveGlass(next)
        if (ok) dirtySystemOverrides += "glass"
        current.copy(
            glass = next,
            message = if (ok) "液态玻璃参数已实时生效" else "写入 glass.json 失败（请检查系统权限）",
        )
    }

    fun resetGlass() = updateGlass { SystemGlassSpec() }

    fun applyBundledNekoha() = run("应用内置「猫羽雫」主题") { current ->
        val pack = app.assets.open(NEKOHA_ASSET).use { PackIo.import(it, imports) }
        dirtySystemOverrides.clear()
        val activated = publish(session.activate(pack))
        current.copy(
            snapshot = activated,
            importReport = null,
            message = bridgeWarning ?: "已应用内置主题：${pack.manifest.name}",
        ).withReloadedBridge()
    }

    fun applyBundledWin10Metro() = applyBundledThemeDirectory("win10-metro", "Windows 10 Mobile · Metro")

    fun applyBundledColorOsLiquidGlass() = applyBundledThemeDirectory("coloros-liquid-glass", "ColorOS · 真液态玻璃")

    private fun applyBundledThemeDirectory(dirName: String, label: String) = run("应用内置「$label」主题") { current ->
        val archiveBytes = packAssetDirectoryToZip(dirName)
        val pack = ByteArrayInputStream(archiveBytes).use { PackIo.import(it, imports) }
        dirtySystemOverrides.clear()
        val activated = publish(session.activate(pack))
        current.copy(
            snapshot = activated,
            importReport = null,
            message = bridgeWarning ?: "已应用内置主题：${pack.manifest.name}",
        ).withReloadedBridge()
    }

    private fun packAssetDirectoryToZip(rootDir: String): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            fun walk(assetPath: String, relPrefix: String) {
                val children = app.assets.list(assetPath)?.sorted().orEmpty()
                if (children.isEmpty()) {
                    val bytes = app.assets.open(assetPath).use { it.readBytes() }
                    zos.putNextEntry(ZipEntry(relPrefix).apply { time = 0L })
                    zos.write(bytes)
                    zos.closeEntry()
                } else {
                    for (child in children) {
                        val nextAsset = "$assetPath/$child"
                        val nextRel = if (relPrefix.isEmpty()) child else "$relPrefix/$child"
                        walk(nextAsset, nextRel)
                    }
                }
            }
            walk(rootDir, "")
        }
        return baos.toByteArray()
    }

    fun updateFluidClock(transform: (SystemFluidClockMotionSpec) -> SystemFluidClockMotionSpec) =
        run("更新连贯时钟动画") { current ->
            val nextFc = transform(current.motion.fluidClock)
            if (nextFc == current.motion.fluidClock) return@run current
            val nextMotion = current.motion.copy(fluidClock = nextFc)
            val ok = systemBridge.writeActiveMotion(nextMotion)
            if (ok) dirtySystemOverrides += "motion"
            current.copy(
                motion = nextMotion,
                message = if (ok) "连贯时钟动画参数已实时生效" else "写入 motion.json 失败（请检查系统权限）",
            )
        }

    fun resetFluidClock() = updateFluidClock { SystemFluidClockMotionSpec() }

    fun updateVolumePanel(transform: (SystemVolumePanelSpec) -> SystemVolumePanelSpec) =
        run("更新音量面板") { current ->
            val next = transform(current.volumePanel)
            if (next == current.volumePanel) return@run current
            val ok = systemBridge.writeActiveVolumePanel(next)
            if (ok) dirtySystemOverrides += "volume_panel"
            current.copy(
                volumePanel = next,
                message = if (ok) "音量面板 Prism 参数已实时生效" else "写入 volume_panel.json 失败",
            )
        }

    fun resetVolumePanel() = updateVolumePanel { SystemVolumePanelSpec() }

    fun updatePowerMenu(transform: (SystemPowerMenuSpec) -> SystemPowerMenuSpec) =
        run("更新电源菜单") { current ->
            val next = transform(current.powerMenu)
            if (next == current.powerMenu) return@run current
            val ok = systemBridge.writeActivePowerMenu(next)
            if (ok) dirtySystemOverrides += "power_menu"
            current.copy(
                powerMenu = next,
                message = if (ok) "电源菜单 Prism 参数已实时生效" else "写入 power_menu.json 失败",
            )
        }

    fun resetPowerMenu() = updatePowerMenu { SystemPowerMenuSpec() }

    fun updateBatteryBar(transform: (SystemBatteryBarSpec) -> SystemBatteryBarSpec) =
        run("更新顶部电量条") { current ->
            val next = transform(current.batteryBar)
            if (next == current.batteryBar) return@run current
            val ok = systemBridge.writeActiveBatteryBar(next)
            if (ok) dirtySystemOverrides += "battery_bar"
            current.copy(
                batteryBar = next,
                message = if (ok) "顶部电量条 Prism 参数已实时生效" else "写入 battery_bar.json 失败",
            )
        }

    fun resetBatteryBar() = updateBatteryBar { SystemBatteryBarSpec() }

    fun updateCutoutRing(transform: (SystemCutoutRingSpec) -> SystemCutoutRingSpec) =
        run("更新镜头环") { current ->
            val next = transform(current.cutoutRing)
            if (next == current.cutoutRing) return@run current
            val ok = systemBridge.writeActiveCutoutRing(next)
            if (ok) dirtySystemOverrides += "cutout_ring"
            current.copy(
                cutoutRing = next,
                message = if (ok) "镜头环 Prism 参数已实时生效" else "写入 cutout_ring.json 失败",
            )
        }

    fun resetCutoutRing() = updateCutoutRing { SystemCutoutRingSpec() }

    fun updateDynamicBar(transform: (SystemDynamicBarSpec) -> SystemDynamicBarSpec) =
        run("更新动态栏") { current ->
            val next = transform(current.dynamicBar)
            if (next == current.dynamicBar) return@run current
            val ok = systemBridge.writeActiveDynamicBar(next)
            if (ok) dirtySystemOverrides += "dynamic_bar"
            current.copy(
                dynamicBar = next,
                message = if (ok) "动态栏 Prism 参数已实时生效" else "写入 dynamic_bar.json 失败",
            )
        }

    fun resetDynamicBar() = updateDynamicBar { SystemDynamicBarSpec() }

    fun baseline() = run("恢复默认") {
        dirtySystemOverrides.clear()
        it.copy(
            snapshot = publish(session.activate(requireNotNull(baseline))),
            message = status("已启用 MD3 Expressive"),
            importReport = null,
        ).withReloadedBridge()
    }

    fun loadMixDonor(uri: Uri) = run("读取混搭来源") {
        val source = requireNotNull(app.contentResolver.openInputStream(uri)) { "无法打开主题包" }
        val donor = source.use { PackIo.import(it, imports) }
        it.copy(mixDonor = donor, message = "已读取 ${donor.manifest.name}，请选择要应用的单项")
    }

    fun mix(component: ThemeComponent, source: MixSource) = run("混搭主题") {
        val current = it.snapshot.pack ?: requireNotNull(baseline)
        val donor = requireNotNull(when (source) {
            MixSource.Default -> baseline
            MixSource.Imported -> it.mixDonor
        })
        val mixed = mergeLiveOverrides(current.withComponentFrom(component, donor), it)
        it.copy(
            snapshot = publish(session.activate(mixed)),
            message = status("已应用 ${donor.manifest.name} 的${componentLabel(component)}"),
            importReport = null,
        ).withReloadedBridge()
    }

    fun edit(pack: String, id: String, value: JsonPrimitive?) = run("保存属性") {
        val current = it.snapshot.pack
        if (current == null || current.manifest.id != pack) return@run it
        if (value != null && current.value(id) == value) return@run it
        val updated = mergeLiveOverrides(
            if (value == null) current.resetProperty(id) else current.withProperty(id, value),
            it,
        )
        it.copy(snapshot = publish(session.activate(updated)), message = bridgeWarning).withReloadedBridge()
    }

    fun import(uri: Uri) = run("导入主题") {
        imports.mkdirs()
        val staged = File.createTempFile("prism-pick-", ".tmp", imports)
        val convertedOut = File.createTempFile("prism-mtz-", ".prism", imports)
        try {
            val source = requireNotNull(app.contentResolver.openInputStream(uri)) { "无法打开文件" }
            source.use { input ->
                staged.outputStream().use { out ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var total = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        require(total <= MAX_IMPORT_BYTES) {
                            "导入文件超过 ${MAX_IMPORT_BYTES / (1024 * 1024)} MiB"
                        }
                        out.write(buffer, 0, count)
                    }
                }
            }
            if (MtzToPrismConverter.isMtzArchive(staged)) {
                val converted = MtzToPrismConverter.convertFile(staged, convertedOut)
                dirtySystemOverrides.clear()
                val active = publish(session.activate(converted.pack))
                it.copy(
                    snapshot = active,
                    message = status("已转换小米主题 ${converted.pack.manifest.name}"),
                    importReport = converted.report.summaryText(),
                ).withReloadedBridge()
            } else {
                val pack = staged.inputStream().use { PackIo.import(it, imports) }
                dirtySystemOverrides.clear()
                val loaded = publish(session.activate(pack))
                it.copy(
                    snapshot = loaded,
                    message = status("已导入 ${pack.manifest.name}"),
                    importReport = null,
                ).withReloadedBridge()
            }
        } finally {
            staged.delete()
            convertedOut.delete()
        }
    }

    /** Imports a global icon set ZIP into the active pack (`system/icons.json` + bitmaps). */
    fun importSystemIcons(uri: Uri) = run("导入系统图标") { current ->
        val pack = current.snapshot.pack ?: requireNotNull(baseline)
        val input = requireNotNull(app.contentResolver.openInputStream(uri)) { "无法打开图标包" }
        val set = input.use { SystemIconSetImporter.read(it) }
        val updated = mergeLiveOverrides(pack.withSystemIcons(set.spec, set.resources), current)
        current.copy(
            snapshot = publish(session.activate(updated)),
            message = status("已导入系统图标：系统 ${set.spec.system.size} · 桌面 ${set.spec.launcher.size}"),
            importReport = set.report.joinToString("\n"),
        ).withReloadedBridge()
    }

    /** Drops the global icon set so every system drawable / launcher icon falls back to stock. */
    fun clearSystemIcons() = run("清除系统图标") { current ->
        val pack = current.snapshot.pack ?: requireNotNull(baseline)
        val updated = mergeLiveOverrides(pack.withoutSystemIcons(), current)
        current.copy(
            snapshot = publish(session.activate(updated)),
            message = status("已恢复原生系统图标"),
            importReport = null,
        ).withReloadedBridge()
    }

    private fun mergeLiveOverrides(pack: PrismPack, state: StudioState): PrismPack {
        if (dirtySystemOverrides.isEmpty()) return pack
        var result = pack
        for (doc in dirtySystemOverrides) {
            val encoded = when (doc) {
                "glass" -> bridgeJson.encodeToJsonElement(SystemGlassSpec.serializer(), state.glass).jsonObject
                "motion" -> bridgeJson.encodeToJsonElement(SystemMotionSpec.serializer(), state.motion).jsonObject
                "volume_panel" -> bridgeJson.encodeToJsonElement(SystemVolumePanelSpec.serializer(), state.volumePanel).jsonObject
                "power_menu" -> bridgeJson.encodeToJsonElement(SystemPowerMenuSpec.serializer(), state.powerMenu).jsonObject
                "battery_bar" -> bridgeJson.encodeToJsonElement(SystemBatteryBarSpec.serializer(), state.batteryBar).jsonObject
                "cutout_ring" -> bridgeJson.encodeToJsonElement(SystemCutoutRingSpec.serializer(), state.cutoutRing).jsonObject
                "dynamic_bar" -> bridgeJson.encodeToJsonElement(SystemDynamicBarSpec.serializer(), state.dynamicBar).jsonObject
                else -> null
            } ?: continue
            result = runCatching { result.withSystemDoc(doc, encoded) }.getOrDefault(result)
        }
        return result
    }

    private fun StudioState.withReloadedBridge(): StudioState = copy(
        glass = systemBridge.readActiveGlass(),
        motion = systemBridge.readActiveMotion(),
        volumePanel = systemBridge.readActiveVolumePanel(),
        powerMenu = systemBridge.readActivePowerMenu(),
        batteryBar = systemBridge.readActiveBatteryBar(),
        cutoutRing = systemBridge.readActiveCutoutRing(),
        dynamicBar = systemBridge.readActiveDynamicBar(),
    )

    private fun publish(snapshot: PackSnapshot): PackSnapshot {
        val pack = snapshot.pack
        val warnings = runCatching {
            if (pack != null) systemBridge.apply(pack).warnings else systemBridge.restoreDefaults().warnings
        }.getOrElse { failure ->
            Log.e(TAG, "Unable to apply system theme assets", failure)
            listOf("系统资源应用失败：${failure.message ?: failure.javaClass.simpleName}")
        }
        bridgeWarning = warnings.takeIf { it.isNotEmpty() }?.joinToString("；")
        if (bridgeWarning != null) Log.w(TAG, "Prism system bridge: $bridgeWarning")
        app.contentResolver.notifyChange(PrismThemePublication.activeUri, null, 0)
        return snapshot
    }

    private fun status(base: String): String = bridgeWarning?.let { "$base · $it" } ?: base

    fun export(uri: Uri) = run("导出主题") {
        val pack = mergeLiveOverrides(it.snapshot.pack ?: requireNotNull(baseline), it)
        val output = requireNotNull(app.contentResolver.openOutputStream(uri, "wt")) { "无法写入文件" }
        output.use { stream -> PackIo.export(pack, stream) }
        it.copy(message = "已导出 ${pack.manifest.name}")
    }

    private fun run(action: String, update: (StudioState) -> StudioState) {
        viewModelScope.launch {
            writes.withLock {
                val current = mutableState.value
                mutableState.value = try {
                    withContext(Dispatchers.IO) { update(current) }
                } catch (failure: Exception) {
                    if (failure is kotlinx.coroutines.CancellationException) throw failure
                    Log.e(TAG, "$action failed", failure)
                    current.copy(message = "${action}失败 · ${failure.message ?: failure.javaClass.simpleName}")
                }
            }
        }
    }

    override fun onCleared() {
        subscription?.close()
    }
}

internal fun componentLabel(component: ThemeComponent): String = when (component) {
    ThemeComponent.Layout -> "布局"
    ThemeComponent.Motion -> "动效"
    ThemeComponent.Appearance -> "外观"
}
