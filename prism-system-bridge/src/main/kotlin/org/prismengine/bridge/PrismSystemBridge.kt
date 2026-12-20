// SPDX-License-Identifier: Apache-2.0
package org.prismengine.bridge

import android.app.WallpaperManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.fonts.FontManager
import android.media.RingtoneManager
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.Settings
import android.util.Log
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONObject
import org.prismengine.core.PaletteMode
import org.prismengine.core.PrismMd3eTheme
import org.prismengine.core.declaresOwnColors
import org.prismengine.runtime.PrismPack
import org.prismengine.runtime.PrismSystemConfig
import org.prismengine.runtime.SystemAodSpec
import org.prismengine.runtime.SystemAudioSpec
import org.prismengine.runtime.SystemBatteryBarSpec
import org.prismengine.runtime.SystemBootAnimationSpec
import org.prismengine.runtime.SystemClockWidgetSpec
import org.prismengine.runtime.SystemCutoutRingSpec
import org.prismengine.runtime.SystemDynamicBarSpec
import org.prismengine.runtime.SystemGlassSpec
import org.prismengine.runtime.SystemMotionSpec
import org.prismengine.runtime.SystemPowerMenuSpec
import org.prismengine.runtime.SystemVolumePanelSpec
import org.prismengine.runtime.SystemNotificationsSpec
import org.prismengine.runtime.SystemQsPanelSpec
import org.prismengine.runtime.SystemWallpaperSpec

data class BridgeApplyReport(
    val generation: Long,
    val stagedDir: File?,
    val fontApplied: Boolean = false,
    val audioApplied: Boolean = false,
    val wallpaperApplied: Boolean = false,
    val paletteApplied: Boolean = false,
    val systemStaging: Boolean = false,
    val warnings: List<String> = emptyList(),
)

/**
 * Privileged AOSP bridge that stages a `.prism` pack's system assets into a controlled read-only
 * directory (`/data/system/prism/active/` when writable, falling back to app files dir) and
 * dispatches font, audio, and wallpaper declarations to native Android system services.
 */
class PrismSystemBridge(private val context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { prettyPrint = true; encodeDefaults = true; ignoreUnknownKeys = true }

    fun readActiveGlass(): SystemGlassSpec {
        val root = resolveWritableRoot(mutableListOf()) ?: return SystemGlassSpec()
        val file = File(File(root, ACTIVE_SUBDIR), "glass.json")
        if (!file.isFile) return SystemGlassSpec()
        return runCatching {
            json.decodeFromString(SystemGlassSpec.serializer(), file.readText())
        }.getOrDefault(SystemGlassSpec())
    }

    fun writeActiveGlass(spec: SystemGlassSpec): Boolean =
        writeActiveJson("glass.json", json.encodeToString(spec))

    fun readActiveMotion(): SystemMotionSpec {
        val root = resolveWritableRoot(mutableListOf()) ?: return SystemMotionSpec()
        val file = File(File(root, ACTIVE_SUBDIR), "motion.json")
        if (!file.isFile) return SystemMotionSpec()
        return runCatching {
            json.decodeFromString(SystemMotionSpec.serializer(), file.readText())
        }.getOrDefault(SystemMotionSpec())
    }

    fun writeActiveMotion(spec: SystemMotionSpec): Boolean =
        writeActiveJson("motion.json", json.encodeToString(spec))

    fun readActiveVolumePanel(): SystemVolumePanelSpec {
        val root = resolveWritableRoot(mutableListOf()) ?: return SystemVolumePanelSpec()
        val file = File(File(root, ACTIVE_SUBDIR), "volume_panel.json")
        if (!file.isFile) return SystemVolumePanelSpec()
        return runCatching {
            json.decodeFromString(SystemVolumePanelSpec.serializer(), file.readText())
        }.getOrDefault(SystemVolumePanelSpec())
    }

    fun writeActiveVolumePanel(spec: SystemVolumePanelSpec): Boolean =
        writeActiveJson("volume_panel.json", json.encodeToString(spec))

    fun readActivePowerMenu(): SystemPowerMenuSpec {
        val root = resolveWritableRoot(mutableListOf()) ?: return SystemPowerMenuSpec()
        val file = File(File(root, ACTIVE_SUBDIR), "power_menu.json")
        if (!file.isFile) return SystemPowerMenuSpec()
        return runCatching {
            json.decodeFromString(SystemPowerMenuSpec.serializer(), file.readText())
        }.getOrDefault(SystemPowerMenuSpec())
    }

    fun writeActivePowerMenu(spec: SystemPowerMenuSpec): Boolean =
        writeActiveJson("power_menu.json", json.encodeToString(spec))

    fun readActiveBatteryBar(): SystemBatteryBarSpec {
        val root = resolveWritableRoot(mutableListOf()) ?: return SystemBatteryBarSpec()
        val file = File(File(root, ACTIVE_SUBDIR), "battery_bar.json")
        if (!file.isFile) return SystemBatteryBarSpec()
        return runCatching {
            json.decodeFromString(SystemBatteryBarSpec.serializer(), file.readText())
        }.getOrDefault(SystemBatteryBarSpec())
    }

    fun writeActiveBatteryBar(spec: SystemBatteryBarSpec): Boolean =
        writeActiveJson("battery_bar.json", json.encodeToString(spec))

    fun readActiveCutoutRing(): SystemCutoutRingSpec {
        val root = resolveWritableRoot(mutableListOf()) ?: return SystemCutoutRingSpec()
        val file = File(File(root, ACTIVE_SUBDIR), "cutout_ring.json")
        if (!file.isFile) return SystemCutoutRingSpec()
        return runCatching {
            json.decodeFromString(SystemCutoutRingSpec.serializer(), file.readText())
        }.getOrDefault(SystemCutoutRingSpec())
    }

    fun writeActiveCutoutRing(spec: SystemCutoutRingSpec): Boolean =
        writeActiveJson("cutout_ring.json", json.encodeToString(spec))

    fun readActiveDynamicBar(): SystemDynamicBarSpec {
        val root = resolveWritableRoot(mutableListOf()) ?: return SystemDynamicBarSpec()
        val file = File(File(root, ACTIVE_SUBDIR), "dynamic_bar.json")
        if (!file.isFile) return SystemDynamicBarSpec()
        return runCatching {
            json.decodeFromString(SystemDynamicBarSpec.serializer(), file.readText())
        }.getOrDefault(SystemDynamicBarSpec())
    }

    fun writeActiveDynamicBar(spec: SystemDynamicBarSpec): Boolean =
        writeActiveJson("dynamic_bar.json", json.encodeToString(spec))

    fun readActiveQsPanel(): SystemQsPanelSpec {
        val root = resolveWritableRoot(mutableListOf()) ?: return SystemQsPanelSpec()
        val file = File(File(root, ACTIVE_SUBDIR), "qs_panel.json")
        if (!file.isFile) return SystemQsPanelSpec()
        return runCatching {
            json.decodeFromString(SystemQsPanelSpec.serializer(), file.readText())
        }.getOrDefault(SystemQsPanelSpec())
    }

    fun writeActiveQsPanel(spec: SystemQsPanelSpec): Boolean =
        writeActiveJson("qs_panel.json", json.encodeToString(spec))

    fun readActiveNotifications(): SystemNotificationsSpec {
        val root = resolveWritableRoot(mutableListOf()) ?: return SystemNotificationsSpec()
        val file = File(File(root, ACTIVE_SUBDIR), "notifications.json")
        if (!file.isFile) return SystemNotificationsSpec()
        return runCatching {
            json.decodeFromString(SystemNotificationsSpec.serializer(), file.readText())
        }.getOrDefault(SystemNotificationsSpec())
    }

    fun writeActiveNotifications(spec: SystemNotificationsSpec): Boolean =
        writeActiveJson("notifications.json", json.encodeToString(spec))

    @Synchronized
    private fun writeActiveJson(fileName: String, content: String): Boolean {
        val warnings = mutableListOf<String>()
        val root = resolveWritableRoot(warnings) ?: return false
        val activeDir = File(root, ACTIVE_SUBDIR)
        if (!activeDir.isDirectory) {
            activeDir.mkdirs()
            activeDir.setReadable(true, false)
            activeDir.setExecutable(true, false)
        }
        val generation = nextGeneration()
        val tmp = File(activeDir, ".$fileName.tmp-$generation")
        val target = File(activeDir, fileName)
        return runCatching {
            writeWorldReadable(tmp, content.toByteArray())
            check(tmp.renameTo(target)) { "Failed to commit $fileName" }
            target.setReadable(true, false)
            writeWorldReadable(File(activeDir, GENERATION_FILE), generation.toString().toByteArray())
            writeWorldReadable(File(root, GENERATION_FILE), generation.toString().toByteArray())
            broadcastThemeChanged(generation)
            true
        }.getOrElse {
            Log.w(TAG, "Failed to update $fileName", it)
            tmp.delete()
            false
        }
    }

    @Synchronized
    fun apply(
        pack: PrismPack,
        applyWallpaper: Boolean = true,
    ): BridgeApplyReport {
        val warnings = mutableListOf<String>()
        val generation = nextGeneration()
        val stagedDir = stageSystemAssets(pack, generation, warnings)
        val systemStaging = stagedDir?.absolutePath?.startsWith(
            File(PrismSystemConfig.SYSTEM_ACTIVE_DIR).absolutePath,
        ) == true

        val fontApplied = applyFont(pack, warnings)
        val audioApplied = applyAudio(pack.systemTheme.audio, stagedDir, warnings)
        val wallpaperApplied = if (applyWallpaper) {
            applyWallpaper(pack, pack.systemTheme.wallpaper, warnings)
        } else {
            false
        }
        val paletteApplied = applySystemPalette(pack, warnings)

        broadcastThemeChanged(generation)
        return BridgeApplyReport(
            generation = generation,
            stagedDir = stagedDir,
            fontApplied = fontApplied,
            audioApplied = audioApplied,
            wallpaperApplied = wallpaperApplied,
            paletteApplied = paletteApplied,
            systemStaging = systemStaging,
            warnings = warnings,
        )
    }

    @Synchronized
    fun restoreDefaults(): BridgeApplyReport {
        val warnings = mutableListOf<String>()
        val generation = nextGeneration()

        val root = resolveWritableRoot(warnings)
        if (root != null) {
            val activeDir = File(root, ACTIVE_SUBDIR)
            if (activeDir.exists()) {
                val oldDir = File(root, ".active-old-$generation")
                if (oldDir.exists()) oldDir.deleteRecursively()
                if (activeDir.renameTo(oldDir)) {
                    oldDir.deleteRecursively()
                } else {
                    activeDir.deleteRecursively()
                }
            }
            writeWorldReadable(File(root, GENERATION_FILE), generation.toString().toByteArray())
        }

        restoreFont(warnings)
        restoreAudio(warnings)
        restoreWallpaper(warnings)
        restoreSystemPalette(warnings)
        broadcastThemeChanged(generation)

        return BridgeApplyReport(
            generation = generation,
            stagedDir = null,
            warnings = warnings,
        )
    }

    private fun resolveWritableRoot(warnings: MutableList<String>): File? {
        val systemRoot = File(PrismSystemConfig.SYSTEM_ACTIVE_DIR)
        if (systemRoot.isDirectory || systemRoot.mkdirs()) {
            if (systemRoot.canWrite()) {
                systemRoot.setReadable(true, false)
                systemRoot.setExecutable(true, false)
                return systemRoot
            }
        }
        warnings += "无法写入 ${PrismSystemConfig.SYSTEM_ACTIVE_DIR}（需要系统 UID 或 init 目录权限），系统级资源暂存到应用私有目录，系统进程无法读取"
        val fallback = File(appContext.filesDir, "prism-system")
        return if (fallback.isDirectory || fallback.mkdirs()) fallback else null
    }

    private fun stageSystemAssets(
        pack: PrismPack,
        generation: Long,
        warnings: MutableList<String>,
    ): File? {
        val root = resolveWritableRoot(warnings) ?: run {
            warnings += "Unable to access writable Prism staging directory"
            return null
        }
        val tmpDir = File(root, ".active-$generation")
        val targetDir = File(root, ACTIVE_SUBDIR)
        val oldDir = File(root, ".active-old-$generation")
        return runCatching {
            if (tmpDir.exists()) tmpDir.deleteRecursively()
            tmpDir.mkdirs()
            tmpDir.setReadable(true, false)
            tmpDir.setExecutable(true, false)

            val sys = pack.systemTheme

            // 1. Icons
            sys.icons?.let { icons ->
                val iconsDir = mkdirWorldReadable(File(tmpDir, "icons"))
                val sysMap = linkedMapOf<String, String>()
                icons.system.forEach { (key, resPath) ->
                    val name = copyResource(pack, resPath, iconsDir)
                    if (name != null) sysMap[key] = name
                }
                val launcherMap = linkedMapOf<String, String>()
                icons.launcher.forEach { (pkg, resPath) ->
                    val name = copyResource(pack, resPath, iconsDir)
                    if (name != null) launcherMap[pkg] = name
                }
                writeWorldReadable(File(iconsDir, "system_map.json"), json.encodeToString(sysMap).toByteArray())
                writeWorldReadable(File(iconsDir, "launcher_map.json"), json.encodeToString(launcherMap).toByteArray())
                if (icons.iconFrame != null || icons.iconBackgroundColor != null || icons.iconScale != 1f) {
                    val frameName = icons.iconFrame?.let { copyResource(pack, it, iconsDir) }
                    val frameJson = JSONObject().apply {
                        put("iconScale", icons.iconScale.toDouble())
                        if (frameName != null) put("iconFrame", frameName)
                        if (icons.iconBackgroundColor != null) put("iconBackgroundColor", icons.iconBackgroundColor)
                    }
                    writeWorldReadable(File(iconsDir, "frame.json"), frameJson.toString().toByteArray())
                }
            }

            // 2. Audio
            sys.audio?.let { audio ->
                val audioDir = mkdirWorldReadable(File(tmpDir, "audio"))
                val allPaths = linkedSetOf<String>()
                listOfNotNull(
                    audio.ringtone, audio.notification, audio.alarm,
                    audio.lock, audio.unlock, audio.trusted,
                    audio.charging, audio.wirelessCharging,
                ).forEach { allPaths += it }
                allPaths += audio.effects.values
                allPaths.forEach { copyResource(pack, it, audioDir) }

                val effectsMap = linkedMapOf<String, String>()
                audio.effects.forEach { (effectKey, resPath) ->
                    val fileName = resPath.substringAfterLast('/')
                    effectsMap[effectKey] = File(File(targetDir, "audio"), fileName).absolutePath
                }
                writeWorldReadable(File(audioDir, "effects.json"), json.encodeToString(effectsMap).toByteArray())
            }

            // 3. Haptics
            sys.haptics?.let { haptics ->
                writeWorldReadable(File(tmpDir, "haptics.json"), json.encodeToString(haptics).toByteArray())
            }

            // 4. QS Header
            sys.qsHeader?.let { qs ->
                val qsDir = mkdirWorldReadable(File(tmpDir, "qs_header"))
                qs.image?.let { copyResource(pack, it, qsDir) }
                qs.daylight.values.forEach { copyResource(pack, it, qsDir) }
                writeWorldReadable(File(qsDir, "config.json"), json.encodeToString(qs).toByteArray())
            }

            // 5. UDFPS
            sys.udfps?.let { udfps ->
                val udfpsDir = mkdirWorldReadable(File(tmpDir, "udfps"))
                udfps.icon?.let { copyResource(pack, it, udfpsDir) }
                udfps.animationFrames.forEach { copyResource(pack, it, udfpsDir) }
                writeWorldReadable(File(udfpsDir, "config.json"), json.encodeToString(udfps).toByteArray())
            }

            // 6. Lock screen presentation
            sys.lockscreen?.let { lockscreen ->
                writeWorldReadable(File(tmpDir, "lockscreen.json"), json.encodeToString(lockscreen).toByteArray())
                val clock = lockscreen.clock
                if (clock != null && (clock.digitImages.isNotEmpty() || clock.accentImage != null)) {
                    val lockDir = mkdirWorldReadable(File(tmpDir, "lockscreen"))
                    clock.digitImages.values.forEach { copyResource(pack, it, lockDir) }
                    clock.accentImage?.let { copyResource(pack, it, lockDir) }
                }
            }

            // 7. Wallpaper
            sys.wallpaper?.let { wp ->
                val wpDir = mkdirWorldReadable(File(tmpDir, "wallpaper"))
                wp.home?.let { copyResource(pack, it, wpDir) }
                wp.lock?.let { copyResource(pack, it, wpDir) }
            }

            // 8. Liquid glass optics
            sys.glass?.let { glass ->
                writeWorldReadable(File(tmpDir, "glass.json"), json.encodeToString(glass).toByteArray())
            }

            // 9. Programmable system motion (PixelMotionSuite primitives)
            sys.motion?.let { motion ->
                writeWorldReadable(File(tmpDir, "motion.json"), json.encodeToString(motion).toByteArray())
            }

            // 10. Multi-style volume panel
            sys.volumePanel?.let { vp ->
                writeWorldReadable(File(tmpDir, "volume_panel.json"), json.encodeToString(vp).toByteArray())
            }

            // 11. Customizable power menu
            sys.powerMenu?.let { pm ->
                writeWorldReadable(File(tmpDir, "power_menu.json"), json.encodeToString(pm).toByteArray())
            }

            // 12. Top battery bar
            sys.batteryBar?.let { bb ->
                writeWorldReadable(File(tmpDir, "battery_bar.json"), json.encodeToString(bb).toByteArray())
            }

            // 13. Cutout progress ring
            sys.cutoutRing?.let { cr ->
                writeWorldReadable(File(tmpDir, "cutout_ring.json"), json.encodeToString(cr).toByteArray())
            }

            // 14. Dynamic bar
            sys.dynamicBar?.let { db ->
                writeWorldReadable(File(tmpDir, "dynamic_bar.json"), json.encodeToString(db).toByteArray())
            }

            // 15. Boot animation (repackaged as ZIP_STORED for AOSP BootAnimation.cpp)
            sys.bootAnimation?.archive?.let { archivePath ->
                pack.resource(archivePath)?.let { rawZip ->
                    stageStoredBootAnimation(rawZip, File(tmpDir, "bootanimation.zip"))
                }
            }

            // 16. Always-on Display (AOD) graphic & animation
            sys.aod?.let { aod ->
                val aodDir = mkdirWorldReadable(File(tmpDir, "aod"))
                aod.image?.let { copyResource(pack, it, aodDir) }
                aod.animationFrames.forEach { copyResource(pack, it, aodDir) }
                aod.clockDigits.values.forEach { copyResource(pack, it, aodDir) }
                writeWorldReadable(File(aodDir, "config.json"), json.encodeToString(aod).toByteArray())
            }

            // 17. Desktop 4x2 clock widget
            sys.clockWidget?.let { widget ->
                val widgetDir = mkdirWorldReadable(File(tmpDir, "clock_widget"))
                widget.background?.let { copyResource(pack, it, widgetDir) }
                widget.digitImages.values.forEach { copyResource(pack, it, widgetDir) }
                writeWorldReadable(File(widgetDir, "config.json"), json.encodeToString(widget).toByteArray())
            }

            // 18. Extreme-customization Quick Settings panel & theme-embedded AGSL shaders
            sys.qsPanel?.let { qsPanel ->
                writeWorldReadable(File(tmpDir, "qs_panel.json"), json.encodeToString(qsPanel).toByteArray())
                val shaderPaths = listOfNotNull(
                    qsPanel.renderEngine.regionGlassShader,
                    qsPanel.renderEngine.cardSurfaceShader,
                    qsPanel.renderEngine.edgeSweepShader,
                )
                if (shaderPaths.isNotEmpty()) {
                    val shadersDir = mkdirWorldReadable(File(tmpDir, "shaders"))
                    shaderPaths.forEach { copyResource(pack, it, shadersDir) }
                }
            }

            // 19. Notification Shade customization & embedded glass shader
            sys.notifications?.let { notif ->
                writeWorldReadable(File(tmpDir, "notifications.json"), json.encodeToString(notif).toByteArray())
                notif.regionGlassShader?.let { shaderPath ->
                    val shadersDir = mkdirWorldReadable(File(tmpDir, "shaders"))
                    copyResource(pack, shaderPath, shadersDir)
                }
            }

            writeWorldReadable(File(tmpDir, GENERATION_FILE), generation.toString().toByteArray())

            if (oldDir.exists()) oldDir.deleteRecursively()
            if (targetDir.exists()) {
                check(targetDir.renameTo(oldDir)) { "Failed to rotate previous active directory" }
            }
            check(tmpDir.renameTo(targetDir)) { "Failed to commit staged active directory" }
            oldDir.deleteRecursively()
            writeWorldReadable(File(root, GENERATION_FILE), generation.toString().toByteArray())
            targetDir
        }.getOrElse { failure ->
            Log.w(TAG, "Failed to stage system theme assets", failure)
            tmpDir.deleteRecursively()
            warnings += "Staging failed: ${failure.message ?: failure.javaClass.simpleName}"
            null
        }
    }

    private fun applyFont(pack: PrismPack, warnings: MutableList<String>): Boolean {
        val fontSpec = pack.appearance.font.trim()
        if (fontSpec.isEmpty() || !fontSpec.startsWith("resources/")) {
            restoreFont(warnings)
            return false
        }
        val bytes = pack.resource(fontSpec) ?: return false
        val fontManager = appContext.getSystemService(FontManager::class.java) ?: return false
        val tempFile = File(appContext.cacheDir, "prism_system_font.ttf")
        return runCatching {
            tempFile.writeBytes(bytes)
            ParcelFileDescriptor.open(tempFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                val result = fontManager.installCustomFont(pfd)
                if (result != FontManager.RESULT_SUCCESS) {
                    warnings += "FontManager.installCustomFont returned $result"
                    false
                } else {
                    prefs.edit().putBoolean(KEY_FONT_OVERRIDDEN, true).apply()
                    true
                }
            }
        }.getOrElse { failure ->
            Log.w(TAG, "Failed to apply system font", failure)
            warnings += "Font apply failed: ${failure.message ?: failure.javaClass.simpleName}"
            false
        }.also {
            tempFile.delete()
        }
    }

    private fun restoreFont(warnings: MutableList<String>) {
        if (!prefs.getBoolean(KEY_FONT_OVERRIDDEN, false)) return
        val fontManager = appContext.getSystemService(FontManager::class.java) ?: return
        runCatching {
            val result = fontManager.clearCustomFont()
            if (result == FontManager.RESULT_SUCCESS) {
                prefs.edit().putBoolean(KEY_FONT_OVERRIDDEN, false).apply()
            } else {
                warnings += "FontManager.clearCustomFont returned $result"
            }
        }.onFailure { failure ->
            Log.w(TAG, "Failed to restore default font", failure)
            warnings += "Font restore failed: ${failure.message ?: failure.javaClass.simpleName}"
        }
    }

    private fun applyAudio(
        audio: SystemAudioSpec?,
        stagedDir: File?,
        warnings: MutableList<String>,
    ): Boolean {
        if (audio == null || stagedDir == null) {
            restoreAudio(warnings)
            return false
        }
        val audioDir = File(stagedDir, "audio")
        var anyApplied = false

        fun stagedPath(resPath: String?): File? {
            if (resPath == null) return null
            val f = File(audioDir, resPath.substringAfterLast('/'))
            return if (f.isFile) f else null
        }

        // Global UI sound keys (lock, unlock, trusted, charging)
        val globalPairs = listOf(
            Settings.Global.LOCK_SOUND to stagedPath(audio.lock),
            Settings.Global.UNLOCK_SOUND to stagedPath(audio.unlock),
            Settings.Global.TRUSTED_SOUND to stagedPath(audio.trusted),
            Settings.Global.WIRELESS_CHARGING_STARTED_SOUND to stagedPath(audio.wirelessCharging),
            KEY_CHARGING_STARTED_SOUND to stagedPath(audio.charging),
        )
        globalPairs.forEach { (key, file) ->
            if (file != null) {
                backupGlobalSettingIfNeeded(key)
                runCatching {
                    Settings.Global.putString(appContext.contentResolver, key, file.absolutePath)
                    anyApplied = true
                }.onFailure {
                    warnings += "Global audio key $key failed: ${it.message}"
                }
            }
        }

        // Ringtone / notification / alarm
        val ringtonePairs = listOf(
            RingtoneManager.TYPE_RINGTONE to stagedPath(audio.ringtone),
            RingtoneManager.TYPE_NOTIFICATION to stagedPath(audio.notification),
            RingtoneManager.TYPE_ALARM to stagedPath(audio.alarm),
        )
        ringtonePairs.forEach { (type, file) ->
            if (file != null) {
                backupRingtoneIfNeeded(type)
                runCatching {
                    RingtoneManager.setActualDefaultRingtoneUri(appContext, type, Uri.fromFile(file))
                    anyApplied = true
                }.onFailure {
                    warnings += "Ringtone type $type failed: ${it.message}"
                }
            }
        }

        return anyApplied
    }

    private fun restoreAudio(warnings: MutableList<String>) {
        val globalKeys = listOf(
            Settings.Global.LOCK_SOUND,
            Settings.Global.UNLOCK_SOUND,
            Settings.Global.TRUSTED_SOUND,
            Settings.Global.WIRELESS_CHARGING_STARTED_SOUND,
            KEY_CHARGING_STARTED_SOUND,
        )
        globalKeys.forEach { key ->
            val backupKey = "backup_global_$key"
            if (prefs.contains(backupKey)) {
                val original = prefs.getString(backupKey, null)
                runCatching {
                    Settings.Global.putString(appContext.contentResolver, key, original)
                    prefs.edit().remove(backupKey).apply()
                }.onFailure {
                    warnings += "Restore $key failed: ${it.message}"
                }
            }
        }
        val ringtoneTypes = listOf(
            RingtoneManager.TYPE_RINGTONE,
            RingtoneManager.TYPE_NOTIFICATION,
            RingtoneManager.TYPE_ALARM,
        )
        ringtoneTypes.forEach { type ->
            val backupKey = "backup_ringtone_$type"
            if (prefs.contains(backupKey)) {
                val original = prefs.getString(backupKey, null)?.let(Uri::parse)
                runCatching {
                    RingtoneManager.setActualDefaultRingtoneUri(appContext, type, original)
                    prefs.edit().remove(backupKey).apply()
                }.onFailure {
                    warnings += "Restore ringtone $type failed: ${it.message}"
                }
            }
        }
    }

    private fun applyWallpaper(
        pack: PrismPack,
        wallpaper: SystemWallpaperSpec?,
        warnings: MutableList<String>,
    ): Boolean {
        if (wallpaper == null) return false
        val wm = WallpaperManager.getInstance(appContext)
        var applied = false
        if (wallpaper.home != null || wallpaper.lock != null) backupWallpaperIfNeeded(warnings)
        wallpaper.home?.let { resPath ->
            val bytes = pack.resource(resPath)
            if (bytes != null) {
                runCatching {
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        ?: error("Failed to decode home wallpaper")
                    try {
                        wm.setBitmap(bmp, null, true, WallpaperManager.FLAG_SYSTEM)
                        applied = true
                    } finally {
                        bmp.recycle()
                    }
                }.onFailure { warnings += "Home wallpaper failed: ${it.message}" }
            }
        }
        wallpaper.lock?.let { resPath ->
            val bytes = pack.resource(resPath)
            if (bytes != null) {
                runCatching {
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        ?: error("Failed to decode lock wallpaper")
                    try {
                        wm.setBitmap(bmp, null, true, WallpaperManager.FLAG_LOCK)
                        applied = true
                    } finally {
                        bmp.recycle()
                    }
                }.onFailure { warnings += "Lock wallpaper failed: ${it.message}" }
            }
        }
        return applied
    }

    private fun backupWallpaperIfNeeded(warnings: MutableList<String>) {
        if (prefs.getBoolean(KEY_WALLPAPER_BACKED_UP, false)) return
        val manager = WallpaperManager.getInstance(appContext)
        val directory = File(appContext.filesDir, "prism-wallpaper")
        if (!directory.isDirectory && !directory.mkdirs()) {
            warnings += "无法创建壁纸备份目录"
            return
        }
        var backedUp = false
        listOf(
            WallpaperManager.FLAG_SYSTEM to "home.png",
            WallpaperManager.FLAG_LOCK to "lock.png",
        ).forEach { (flag, name) ->
            val bitmap = runCatching { manager.getBitmap(false, flag) }.getOrNull() ?: return@forEach
            runCatching {
                File(directory, name).outputStream().use {
                    bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                }
                backedUp = true
            }.onFailure {
                warnings += "壁纸备份失败（$name）：${it.message}"
            }
            bitmap.recycle()
        }
        if (backedUp) prefs.edit().putBoolean(KEY_WALLPAPER_BACKED_UP, true).apply()
    }

    private fun restoreWallpaper(warnings: MutableList<String>) {
        if (!prefs.getBoolean(KEY_WALLPAPER_BACKED_UP, false)) return
        val manager = WallpaperManager.getInstance(appContext)
        val directory = File(appContext.filesDir, "prism-wallpaper")
        var restored = true
        listOf(
            WallpaperManager.FLAG_SYSTEM to "home.png",
            WallpaperManager.FLAG_LOCK to "lock.png",
        ).forEach { (flag, name) ->
            val file = File(directory, name)
            if (!file.isFile) return@forEach
            runCatching {
                val bitmap = BitmapFactory.decodeFile(file.absolutePath)
                    ?: error("无法解码壁纸备份")
                try {
                    manager.setBitmap(bitmap, null, true, flag)
                } finally {
                    bitmap.recycle()
                }
            }.onFailure {
                restored = false
                warnings += "壁纸恢复失败（$name）：${it.message}"
            }
        }
        if (restored) {
            directory.deleteRecursively()
            prefs.edit().remove(KEY_WALLPAPER_BACKED_UP).apply()
        }
    }

    private fun backupGlobalSettingIfNeeded(key: String) {
        val backupKey = "backup_global_$key"
        if (!prefs.contains(backupKey)) {
            val current = Settings.Global.getString(appContext.contentResolver, key)
            prefs.edit().putString(backupKey, current).apply()
        }
    }

    private fun backupRingtoneIfNeeded(type: Int) {
        val backupKey = "backup_ringtone_$type"
        if (!prefs.contains(backupKey)) {
            val current = RingtoneManager.getActualDefaultRingtoneUri(appContext, type)?.toString()
            prefs.edit().putString(backupKey, current).apply()
        }
    }

    private fun stageStoredBootAnimation(rawZip: ByteArray, destFile: File) {
        ZipOutputStream(FileOutputStream(destFile).buffered()).use { zos ->
            zos.setMethod(ZipOutputStream.STORED)
            ZipInputStream(ByteArrayInputStream(rawZip)).use { zis ->
                while (true) {
                    val src = zis.nextEntry ?: break
                    val name = src.name
                    if (!src.isDirectory && !name.startsWith("/") && !name.contains("..")) {
                        val payload = zis.readBytes()
                        val crc = CRC32().apply { update(payload) }
                        val out = ZipEntry(name).apply {
                            method = ZipEntry.STORED
                            size = payload.size.toLong()
                            compressedSize = payload.size.toLong()
                            this.crc = crc.value
                            time = 0L
                        }
                        zos.putNextEntry(out)
                        zos.write(payload)
                        zos.closeEntry()
                    }
                    zis.closeEntry()
                }
            }
        }
        destFile.setReadable(true, false)
    }

    private fun copyResource(pack: PrismPack, resPath: String, destDir: File): String? {
        val bytes = pack.resource(resPath) ?: return null
        val fileName = resPath.substringAfterLast('/')
        writeWorldReadable(File(destDir, fileName), bytes)
        return fileName
    }

    private fun mkdirWorldReadable(dir: File): File {
        dir.mkdirs()
        dir.setReadable(true, false)
        dir.setExecutable(true, false)
        return dir
    }

    private fun writeWorldReadable(file: File, bytes: ByteArray) {
        file.writeBytes(bytes)
        file.setReadable(true, false)
    }

    private fun applySystemPalette(pack: PrismPack, warnings: MutableList<String>): Boolean {
        val appearance = pack.appearance
        if (!appearance.declaresOwnColors()) {
            restoreSystemPalette(warnings)
            return false
        }
        // Baseline mode always syncs Google's official Material 3 seed, never the pack's spare
        // "seed" field (which only has meaning for Seed/Exact/Oled).
        val argb = appearance.roles.primary
            ?: appearance.darkRoles.primary
            ?: if (appearance.palette == PaletteMode.Baseline) PrismMd3eTheme.BASELINE_SEED
            else appearance.seed
        val hex6 = String.format("%06x", argb.toInt() and 0x00FFFFFF)
        return runCatching {
            val current = Settings.Secure.getString(
                appContext.contentResolver,
                KEY_THEME_CUSTOMIZATION,
            )
            if (!prefs.getBoolean(KEY_PALETTE_BACKED_UP, false)) {
                prefs.edit()
                    .putBoolean(KEY_PALETTE_BACKED_UP, true)
                    .putString(KEY_PALETTE_BACKUP_VALUE, current)
                    .apply()
            }
            val jsonObj = if (!current.isNullOrBlank()) {
                runCatching { JSONObject(current) }.getOrElse { JSONObject() }
            } else {
                JSONObject()
            }
            jsonObj.put("android.theme.customization.color_source", "preset")
            jsonObj.put("android.theme.customization.system_palette", hex6)
            jsonObj.put("android.theme.customization.accent_color", hex6)
            jsonObj.put("android.theme.customization.theme_style", "TONAL_SPOT")
            jsonObj.put("android.theme.customization.color_both", "1")
            jsonObj.put("_applied_timestamp", System.currentTimeMillis())
            Settings.Secure.putString(
                appContext.contentResolver,
                KEY_THEME_CUSTOMIZATION,
                jsonObj.toString(),
            )
        }.getOrElse { err ->
            Log.w(TAG, "Failed to sync system Monet palette", err)
            warnings += "系统 Monet 配色同步失败：${err.message ?: err.javaClass.simpleName}"
            false
        }
    }

    private fun restoreSystemPalette(warnings: MutableList<String>) {
        if (!prefs.getBoolean(KEY_PALETTE_BACKED_UP, false)) return
        val backup = prefs.getString(KEY_PALETTE_BACKUP_VALUE, null)
        runCatching {
            val restored = if (!backup.isNullOrBlank()) {
                runCatching {
                    JSONObject(backup).apply {
                        put("_applied_timestamp", System.currentTimeMillis())
                    }.toString()
                }.getOrDefault(backup)
            } else {
                JSONObject().apply {
                    put("android.theme.customization.color_source", "home_wallpaper")
                    put("android.theme.customization.theme_style", "TONAL_SPOT")
                    put("android.theme.customization.color_both", "1")
                    put("_applied_timestamp", System.currentTimeMillis())
                }.toString()
            }
            Settings.Secure.putString(
                appContext.contentResolver,
                KEY_THEME_CUSTOMIZATION,
                restored,
            )
            prefs.edit()
                .remove(KEY_PALETTE_BACKED_UP)
                .remove(KEY_PALETTE_BACKUP_VALUE)
                .apply()
        }.onFailure { err ->
            Log.w(TAG, "Failed to restore system Monet palette", err)
            warnings += "恢复系统 Monet 配色失败：${err.message ?: err.javaClass.simpleName}"
        }
    }

    private fun nextGeneration(): Long {
        val next = prefs.getLong(KEY_GENERATION, 0L) + 1L
        prefs.edit().putLong(KEY_GENERATION, next).apply()
        return next
    }

    private fun broadcastThemeChanged(generation: Long) {
        runCatching {
            val intent = Intent(PrismSystemConfig.ACTION_THEME_CHANGED).apply {
                putExtra(EXTRA_GENERATION, generation)
            }
            appContext.sendBroadcast(intent)
        }.onFailure {
            Log.w(TAG, "Failed to broadcast THEME_CHANGED", it)
        }
    }

    companion object {
        private const val TAG = "PrismSystemBridge"
        private const val PREFS_NAME = "prism_system_bridge"
        private const val ACTIVE_SUBDIR = "active"
        private const val GENERATION_FILE = "generation.txt"
        private const val SYSTEM_FONT_FAMILY = "sans-serif"
        private const val KEY_GENERATION = "generation"
        private const val KEY_FONT_OVERRIDDEN = "font_overridden"
        private const val KEY_WALLPAPER_BACKED_UP = "wallpaper_backed_up"
        private const val KEY_PALETTE_BACKED_UP = "palette_backed_up"
        private const val KEY_PALETTE_BACKUP_VALUE = "palette_backup_value"
        private const val KEY_THEME_CUSTOMIZATION = "theme_customization_overlay_packages"
        private const val KEY_CHARGING_STARTED_SOUND = "charging_started_sound"
        const val EXTRA_GENERATION = "generation"
    }
}
