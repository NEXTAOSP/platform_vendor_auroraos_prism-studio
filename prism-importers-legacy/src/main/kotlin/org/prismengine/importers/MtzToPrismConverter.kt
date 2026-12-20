// SPDX-License-Identifier: Apache-2.0
package org.prismengine.importers

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.serialization.json.*
import org.prismengine.runtime.PackIo
import org.prismengine.runtime.PrismPack
import org.prismengine.runtime.sha256
import org.w3c.dom.Element

/**
 * Structured import report detailing mapped modules, per-app overrides, skipped encrypted
 * payloads, and unmapped legacy MIUI surfaces.
 */
data class MtzImportReport(
    val title: String,
    val author: String,
    val uiVersion: String,
    val parsedModules: List<String>,
    val overriddenApps: List<String>,
    val extractedResources: Int,
    val skippedEncrypted: List<String>,
    val unmappedModules: List<String>,
    val appliedFont: String? = null,
) {
    fun summaryText(): String = buildString {
        appendLine("主题：$title（作者：$author）")
        if (uiVersion.isNotBlank()) appendLine("MIUI/HyperOS UI 版本：$uiVersion")
        if (appliedFont != null) appendLine("已应用字体：$appliedFont")
        appendLine("已解析模块：${parsedModules.size} 个${if (parsedModules.isNotEmpty()) "（${parsedModules.joinToString("、")}）" else ""}")
        if (overriddenApps.isNotEmpty()) {
            appendLine("已生成单应用定向覆写：${overriddenApps.joinToString("、")}")
        }
        appendLine("已提取静态资源：$extractedResources 项")
        if (skippedEncrypted.isNotEmpty()) {
            appendLine("已跳过加密/非明文模块（不做 DRM 解密）：${skippedEncrypted.joinToString("、")}")
        }
        if (unmappedModules.isNotEmpty()) {
            appendLine("当前未映射的 MIUI 专有模块：${unmappedModules.joinToString("、")}")
        }
    }.trimEnd()
}

data class MtzConversionResult(
    val pack: PrismPack,
    val report: MtzImportReport,
)

/**
 * Converts plaintext MIUI/HyperOS `.mtz` archives into standard `.prism` packs.
 *
 * - Global framework modules (`framework-res`, `framework-miui-res`) map to root `tokens.json`.
 * - Per-app nested modules (e.g. `com.android.settings`, `com.android.contacts`) automatically
 *   compile into `apps/<packageName>/tokens.json` per-app overrides.
 * - Encrypted/non-ZIP payloads are never decrypted; they are skipped and reported transparently.
 */
object MtzToPrismConverter {
    private const val MAX_ARCHIVE_BYTES = 128 * 1024 * 1024L
    private const val MAX_ENTRY_BYTES = 8 * 1024 * 1024
    private const val MAX_FONT_BYTES = 16 * 1024 * 1024
    private const val MAX_BOOTANIM_BYTES = 32 * 1024 * 1024
    private const val MAX_ICONS_ZIP_BYTES = 48 * 1024 * 1024
    private const val MAX_RESOURCE_COUNT = 512
    private const val MAX_XML_BYTES = 512 * 1024

    private data class ExtractedFont(val originalName: String, val resourcePath: String, val size: Int)

    private val APP_PACKAGE_NAME = Regex("[a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z][a-zA-Z0-9_]*)+")
    private val GLOBAL_MODULES = setOf("framework-res", "framework-miui-res")
    private val UNMAPPED_KNOWN_MODULES = setOf(
        "lockscreen", "ringtone", "alarm", "notification",
    )

    private val ACCENT_KEYS = listOf(
        "accent", "primary", "highlight", "sliding_button_bar_on", "colorAccent", "miuix_appcompat_accent",
        "switch_on", "qs_tile_active", "button_bg", "checked",
    )
    private val BG_KEYS = listOf(
        "window_background", "background_color", "miuix_appcompat_window_bg", "activity_bg", "screen_bg",
    )
    private val SURFACE_KEYS = listOf(
        "preference_bg", "card_bg", "surface", "dialog_bg", "list_item_bg", "container_bg",
    )
    private val ON_SURFACE_KEYS = listOf(
        "primary_text", "title_color", "text_color_primary", "preference_primary_text",
    )
    private val ON_SURFACE_VARIANT_KEYS = listOf(
        "secondary_text", "summary_color", "text_color_secondary", "preference_secondary_text",
    )

    fun isMtzArchive(file: File): Boolean {
        if (!file.isFile || file.length() !in 22..MAX_ARCHIVE_BYTES) return false
        return runCatching {
            ZipFile(file).use { zip ->
                val names = zip.entries().asSequence().map { it.name }.toSet()
                if ("manifest.json" in names && "archetype.json" in names) return@use false
                "description.xml" in names ||
                    names.any {
                        it in GLOBAL_MODULES || it == "com.android.settings" || it == "icons" ||
                            it == "fonts" || it.startsWith("fonts/")
                    }
            }
        }.getOrDefault(false)
    }

    fun convert(input: InputStream, stagingDir: File): MtzConversionResult {
        stagingDir.mkdirs()
        val stagedMtz = File.createTempFile("prism-mtz-in-", ".mtz", stagingDir)
        val stagedPrism = File.createTempFile("prism-mtz-out-", ".prism", stagingDir)
        try {
            stagedMtz.outputStream().use { out ->
                val buf = ByteArray(16 * 1024)
                var total = 0L
                while (true) {
                    val read = input.read(buf)
                    if (read < 0) break
                    total += read
                    require(total <= MAX_ARCHIVE_BYTES) {
                        "MTZ archive exceeds ${MAX_ARCHIVE_BYTES / (1024 * 1024)} MiB limit"
                    }
                    out.write(buf, 0, read)
                }
            }
            return convertFile(stagedMtz, stagedPrism)
        } finally {
            stagedMtz.delete()
            stagedPrism.delete()
        }
    }

    fun convertFile(mtzFile: File, outPrismFile: File): MtzConversionResult {
        require(mtzFile.isFile && mtzFile.length() in 22..MAX_ARCHIVE_BYTES) { "Invalid MTZ file size" }
        var title = mtzFile.nameWithoutExtension.ifBlank { "Imported MIUI Theme" }
        var author = "MIUI Theme Author"
        var uiVersion = ""

        val globalLight = linkedMapOf<String, String>()
        val globalDark = linkedMapOf<String, String>()
        val perAppLight = linkedMapOf<String, MutableMap<String, String>>()
        val perAppDark = linkedMapOf<String, MutableMap<String, String>>()
        val resources = linkedMapOf<String, ByteArray>()
        val extractedFonts = mutableListOf<ExtractedFont>()
        val launcherIcons = linkedMapOf<String, String>()
        var homeWallpaper: String? = null
        var lockWallpaper: String? = null
        var bootAnimArchive: String? = null
        var udfpsIcon: String? = null
        var clockWidgetBg: String? = null
        val clockWidgetDigits = linkedMapOf<String, String>()
        val aodFrames = mutableListOf<String>()
        val aodDigits = linkedMapOf<String, String>()

        val parsedModules = mutableListOf<String>()
        val skippedEncrypted = mutableListOf<String>()
        val unmappedModules = mutableListOf<String>()

        ZipFile(mtzFile).use { zip ->
            zip.getEntry("description.xml")?.let { entry ->
                val xmlBytes = readBounded(zip.getInputStream(entry), MAX_XML_BYTES)
                val desc = parseDescriptionXml(xmlBytes)
                if (desc.title.isNotBlank()) title = desc.title
                if (desc.author.isNotBlank()) author = desc.author
                uiVersion = desc.uiVersion
            }

            val topEntries = zip.entries().asSequence().filter { !it.isDirectory }.toList()
            for (entry in topEntries) {
                val name = entry.name
                if (name == "description.xml" || name.startsWith("preview/") || name.startsWith("META-INF/")) continue

                // Direct static media inside fonts/, wallpaper/, or boots/
                if (name.startsWith("fonts/") || name.startsWith("wallpaper/") || name == "boots/bootanimation.zip") {
                    if (name == "boots/bootanimation.zip") {
                        val content = readBoundedOrNull(zip.getInputStream(entry), MAX_BOOTANIM_BYTES)
                        if (content != null && isZipPayload(content) && isSafeBootAnimationZip(content)) {
                            val resPath = "resources/${sha256(content)}.zip"
                            resources[resPath] = content
                            bootAnimArchive = resPath
                            parsedModules.add("boots/bootanimation.zip")
                        } else {
                            unmappedModules.add("boots/bootanimation.zip")
                        }
                        continue
                    }
                    val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                    val isFont = ext == "ttf" || ext == "otf"
                    val limit = if (isFont) MAX_FONT_BYTES else MAX_ENTRY_BYTES
                    if (ext in setOf("ttf", "otf", "png", "jpg", "webp") && resources.size < MAX_RESOURCE_COUNT) {
                        val content = readBoundedOrNull(zip.getInputStream(entry), limit)
                        if (content != null && isValidStaticMedia(content, ext)) {
                            val resPath = "resources/${sha256(content)}.$ext"
                            resources[resPath] = content
                            if (isFont) {
                                extractedFonts.add(ExtractedFont(name.substringAfterLast('/'), resPath, content.size))
                            } else if (name.startsWith("wallpaper/")) {
                                val lower = name.lowercase(Locale.ROOT)
                                if ("lock" in lower) lockWallpaper = resPath else homeWallpaper = resPath
                                parsedModules.add("wallpaper")
                            }
                        }
                    }
                    continue
                }

                // Skip nested paths that are not top-level module archives
                if ('/' in name) continue

                if (name in UNMAPPED_KNOWN_MODULES) {
                    unmappedModules.add(name)
                    continue
                }

                val isGlobal = name in GLOBAL_MODULES
                val isAppModule = APP_PACKAGE_NAME.matches(name)
                if (!isGlobal && !isAppModule && name !in setOf("icons", "fonts", "clock_2x4", "aod")) {
                    unmappedModules.add(name)
                    continue
                }

                val payloadLimit = when (name) {
                    "fonts" -> MAX_FONT_BYTES
                    "icons" -> MAX_ICONS_ZIP_BYTES
                    else -> MAX_ENTRY_BYTES
                }
                val payload = readBoundedOrNull(zip.getInputStream(entry), payloadLimit)
                if (payload == null) {
                    unmappedModules.add(name)
                    continue
                }
                if (!isZipPayload(payload)) {
                    skippedEncrypted.add(name)
                    continue
                }

                parsedModules.add(name)
                if (name == "icons") {
                    extractLauncherIcons(payload, resources, launcherIcons)
                    continue
                }
                if (name == "fonts") {
                    extractFontsModule(payload, resources, extractedFonts)
                    continue
                }
                if (name == "clock_2x4") {
                    clockWidgetBg = extractClockWidgetModule(payload, resources, clockWidgetDigits)
                    continue
                }
                if (name == "aod") {
                    extractAodModule(payload, resources, aodFrames, aodDigits)
                    continue
                }

                val lightColors = linkedMapOf<String, String>()
                val darkColors = linkedMapOf<String, String>()
                parseModuleZipColors(payload, lightColors, darkColors)
                if (name == "com.android.systemui" && udfpsIcon == null) {
                    udfpsIcon = extractUdfpsFromSystemUi(payload, resources)
                }

                if (isGlobal) {
                    globalLight.putAll(lightColors)
                    globalDark.putAll(darkColors)
                } else if (isAppModule && (lightColors.isNotEmpty() || darkColors.isNotEmpty())) {
                    perAppLight.getOrPut(name) { linkedMapOf() }.putAll(lightColors)
                    perAppDark.getOrPut(name) { linkedMapOf() }.putAll(darkColors)
                }
            }
        }

        // Fall back to first app module colors for global palette if framework modules were absent
        if (globalLight.isEmpty() && perAppLight.isNotEmpty()) {
            val fallback = perAppLight["com.android.settings"] ?: perAppLight.values.first()
            globalLight.putAll(fallback)
        }
        if (globalDark.isEmpty() && perAppDark.isNotEmpty()) {
            val fallback = perAppDark["com.android.settings"] ?: perAppDark.values.first()
            globalDark.putAll(fallback)
        }

        val systemDocs = linkedMapOf<String, JsonObject>()
        val extraCaps = linkedSetOf<String>()
        if (homeWallpaper != null || lockWallpaper != null) {
            extraCaps.add("system.wallpaper.v1")
            systemDocs["wallpaper"] = buildJsonObject {
                homeWallpaper?.let { put("home", it) }
                lockWallpaper?.let { put("lock", it) }
            }
        }
        if (launcherIcons.isNotEmpty()) {
            extraCaps.add("system.icons.v1")
            systemDocs["icons"] = buildJsonObject {
                putJsonObject("launcher") {
                    launcherIcons.forEach { (pkg, path) -> put(pkg, path) }
                }
            }
        }
        if (bootAnimArchive != null) {
            extraCaps.add("system.bootanimation.v1")
            systemDocs["bootanimation"] = buildJsonObject {
                put("archive", bootAnimArchive!!)
            }
        }
        if (udfpsIcon != null) {
            extraCaps.add("system.udfps.v1")
            systemDocs["udfps"] = buildJsonObject {
                put("icon", udfpsIcon!!)
                put("sizeDp", 64)
            }
        }
        if (clockWidgetBg != null || clockWidgetDigits.isNotEmpty()) {
            extraCaps.add("system.clock_widget.v1")
            systemDocs["clock_widget"] = buildJsonObject {
                clockWidgetBg?.let { put("background", it) }
                if (clockWidgetDigits.isNotEmpty()) {
                    putJsonObject("digitImages") {
                        clockWidgetDigits.forEach { (k, v) -> put(k, v) }
                    }
                }
            }
        }
        if (aodFrames.isNotEmpty() || aodDigits.isNotEmpty()) {
            extraCaps.add("system.aod.v1")
            systemDocs["aod"] = buildJsonObject {
                aodFrames.lastOrNull()?.let { put("image", it) }
                if (aodFrames.size >= 2) {
                    putJsonArray("animationFrames") { aodFrames.forEach { add(it) } }
                    put("frameDurationMs", 60)
                    put("loop", false)
                }
                if (aodDigits.isNotEmpty()) {
                    putJsonObject("clockDigits") {
                        aodDigits.forEach { (k, v) -> put(k, v) }
                    }
                }
            }
        }

        val packId = sanitizePackId(title)
        val manifestJson = buildJsonObject {
            put("id", packId)
            put("name", title.take(120))
            put("version", 1)
            put("engineMinVersion", 1)
            put("formatVersion", 1)
            putJsonArray("capabilities") {
                add("archetype.layout.v1")
                add("motion.vm.v1")
                add("editor.properties.v1")
                extraCaps.forEach { add(it) }
            }
            put("author", author.take(120))
            put("license", "Imported-Local-MTZ")
        }

        val primaryFont = selectPrimaryFont(extractedFonts)
        val fontSpec = primaryFont?.resourcePath.orEmpty()
        val globalTokens = buildTokensJson(globalLight, globalDark, fontSpec = fontSpec)
        val appOverrideJsons = linkedMapOf<String, JsonObject>()
        val allAppPkgs = (perAppLight.keys + perAppDark.keys).sorted()
        for (pkg in allAppPkgs) {
            val appLight = perAppLight[pkg].orEmpty()
            val appDark = perAppDark[pkg].orEmpty()
            if (appLight.isNotEmpty() || appDark.isNotEmpty()) {
                appOverrideJsons[pkg] = buildTokensJson(
                    appLight,
                    appDark,
                    fallbackSeed = globalTokens["seed"]?.jsonPrimitive?.content ?: "#0078D7",
                    fontSpec = fontSpec,
                )
            }
        }

        val propertiesJson = buildJsonArray {
            addJsonObject {
                put("id", "corner")
                put("label", "卡片圆角")
                put("target", "tokens.corner")
                put("type", "Number")
                put("default", 18)
                put("min", 0)
                put("max", 32)
                put("step", 2)
                put("unit", "dp")
                put("group", "外观")
            }
            addJsonObject {
                put("id", "accent")
                put("label", "主题强调色")
                put("target", "tokens.seed")
                put("type", "Color")
                put("default", globalTokens["seed"]?.jsonPrimitive?.content ?: "#0078D7")
                put("group", "外观")
            }
            if (primaryFont != null) {
                addJsonObject {
                    put("id", "font")
                    put("label", "主题字体")
                    put("target", "tokens.font")
                    put("type", "Choice")
                    put("default", primaryFont.resourcePath)
                    putJsonArray("options") {
                        add(primaryFont.resourcePath)
                        add("default")
                    }
                    put("group", "外观")
                }
            }
        }

        writePrismZip(
            destination = outPrismFile,
            manifest = manifestJson,
            archetype = defaultMiuiStyleArchetype(),
            motion = defaultMiuiStyleMotion(),
            tokens = globalTokens,
            properties = propertiesJson,
            appOverrides = appOverrideJsons,
            systemDocs = systemDocs,
            resources = resources,
        )

        val compiledPack = PackIo.read(outPrismFile)
        val report = MtzImportReport(
            title = title,
            author = author,
            uiVersion = uiVersion,
            parsedModules = parsedModules.distinct().sorted(),
            overriddenApps = appOverrideJsons.keys.toList(),
            extractedResources = resources.size,
            skippedEncrypted = skippedEncrypted.distinct().sorted(),
            unmappedModules = unmappedModules.distinct().sorted(),
            appliedFont = primaryFont?.originalName,
        )
        return MtzConversionResult(compiledPack, report)
    }

    private fun parseModuleZipColors(
        zipBytes: ByteArray,
        lightOut: MutableMap<String, String>,
        darkOut: MutableMap<String, String>,
    ) {
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val name = entry.name
                if (!entry.isDirectory && name.endsWith("theme_values.xml", ignoreCase = true)) {
                    val xml = readBoundedOrNull(zis, MAX_XML_BYTES) ?: continue
                    val target = if (name.contains("nightmode", ignoreCase = true) || name.contains("night/", ignoreCase = true)) {
                        darkOut
                    } else {
                        lightOut
                    }
                    parseThemeValuesXml(xml, target)
                }
            }
        }
    }

    private fun extractLauncherIcons(
        zipBytes: ByteArray,
        resources: MutableMap<String, ByteArray>,
        launcherOut: MutableMap<String, String>,
    ) {
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (resources.size < MAX_RESOURCE_COUNT && launcherOut.size < 256) {
                val entry = zis.nextEntry ?: break
                if (entry.isDirectory) continue
                val fileName = entry.name.substringAfterLast('/')
                val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
                if (ext !in setOf("png", "webp")) continue
                val pkg = fileName.substringBeforeLast('.')
                if (!APP_PACKAGE_NAME.matches(pkg)) continue
                val content = readBoundedOrNull(zis, 1024 * 1024) ?: continue
                if (isValidStaticMedia(content, ext)) {
                    val resPath = "resources/${sha256(content)}.$ext"
                    resources[resPath] = content
                    launcherOut[pkg] = resPath
                }
            }
        }
    }

    private fun extractClockWidgetModule(
        zipBytes: ByteArray,
        resources: MutableMap<String, ByteArray>,
        digitsOut: MutableMap<String, String>,
    ): String? {
        var bg: String? = null
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (resources.size < MAX_RESOURCE_COUNT) {
                val entry = zis.nextEntry ?: break
                if (entry.isDirectory) continue
                val fileName = entry.name.substringAfterLast('/')
                val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
                if (ext !in setOf("png", "jpg", "webp")) continue
                val content = readBoundedOrNull(zis, 2 * 1024 * 1024) ?: continue
                if (!isValidStaticMedia(content, ext)) continue
                val base = fileName.substringBeforeLast('.').lowercase(Locale.ROOT)
                val digitKey = when {
                    base.matches(Regex("(?:time_|d_)([0-9])")) -> base.last().toString()
                    base == "time_dot" || base == "d_dot" -> "colon"
                    else -> null
                }
                val resPath = "resources/${sha256(content)}.$ext"
                if (digitKey != null && ext in setOf("png", "webp")) {
                    resources[resPath] = content
                    digitsOut[digitKey] = resPath
                } else if (bg == null && (base == "1" || base == "bg" || base == "background")) {
                    resources[resPath] = content
                    bg = resPath
                }
            }
        }
        return bg
    }

    private fun extractAodModule(
        zipBytes: ByteArray,
        resources: MutableMap<String, ByteArray>,
        framesOut: MutableList<String>,
        digitsOut: MutableMap<String, String>,
    ) {
        val rawFrames = mutableListOf<Pair<Int, Pair<String, ByteArray>>>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.isDirectory) continue
                val fileName = entry.name.substringAfterLast('/')
                val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
                if (ext !in setOf("png", "jpg", "webp")) continue
                val content = readBoundedOrNull(zis, 1024 * 1024) ?: continue
                if (!isValidStaticMedia(content, ext)) continue
                val base = fileName.substringBeforeLast('.').lowercase(Locale.ROOT)
                val digitKey = when {
                    base.matches(Regex("(?:d_|time_)([0-9])")) -> base.last().toString()
                    base == "d_dot" || base == "time_dot" -> "colon"
                    else -> null
                }
                if (digitKey != null && ext in setOf("png", "webp") && resources.size < MAX_RESOURCE_COUNT) {
                    val resPath = "resources/${sha256(content)}.$ext"
                    resources[resPath] = content
                    digitsOut[digitKey] = resPath
                    continue
                }
                val frameMatch = Regex("bg_(\\d+)").matchEntire(base)
                if (frameMatch != null) {
                    rawFrames.add(frameMatch.groupValues[1].toInt() to (ext to content))
                }
            }
        }
        rawFrames.sortBy { it.first }
        if (rawFrames.isNotEmpty()) {
            val maxFrames = 36
            val step = (rawFrames.size.toFloat() / maxFrames).coerceAtLeast(1f)
            var idx = 0f
            while (idx.toInt() < rawFrames.size && framesOut.size < maxFrames && resources.size < MAX_RESOURCE_COUNT) {
                val (_, pair) = rawFrames[idx.toInt()]
                val (ext, bytes) = pair
                val resPath = "resources/${sha256(bytes)}.$ext"
                resources[resPath] = bytes
                framesOut.add(resPath)
                idx += step
            }
        }
    }

    private fun extractUdfpsFromSystemUi(
        zipBytes: ByteArray,
        resources: MutableMap<String, ByteArray>,
    ): String? {
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (resources.size < MAX_RESOURCE_COUNT) {
                val entry = zis.nextEntry ?: break
                if (entry.isDirectory) continue
                val fileName = entry.name.substringAfterLast('/').lowercase(Locale.ROOT)
                if (fileName == "finger_image_normal.png" || fileName == "finger_image_light.png") {
                    val content = readBoundedOrNull(zis, 512 * 1024) ?: continue
                    if (isValidStaticMedia(content, "png")) {
                        val resPath = "resources/${sha256(content)}.png"
                        resources[resPath] = content
                        return resPath
                    }
                }
            }
        }
        return null
    }

    private fun extractFontsModule(
        zipBytes: ByteArray,
        resources: MutableMap<String, ByteArray>,
        extractedFonts: MutableList<ExtractedFont>,
    ) {
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (resources.size < MAX_RESOURCE_COUNT) {
                val entry = zis.nextEntry ?: break
                if (entry.isDirectory) continue
                val ext = entry.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                if (ext != "ttf" && ext != "otf") continue
                val content = readBoundedOrNull(zis, MAX_FONT_BYTES) ?: continue
                if (isValidStaticMedia(content, ext)) {
                    val resPath = "resources/${sha256(content)}.$ext"
                    resources[resPath] = content
                    extractedFonts.add(ExtractedFont(entry.name.substringAfterLast('/'), resPath, content.size))
                }
            }
        }
    }

    private fun selectPrimaryFont(fonts: List<ExtractedFont>): ExtractedFont? {
        if (fonts.isEmpty()) return null
        return fonts.maxWithOrNull(
            compareBy<ExtractedFont>(
                { fontPriority(it.originalName) },
                { it.size },
            ),
        )
    }

    private fun fontPriority(name: String): Int {
        val lower = name.substringAfterLast('/').lowercase(Locale.ROOT)
        var score = 0
        if ("italic" in lower || "oblique" in lower) score -= 40
        if ("condensed" in lower || "mono" in lower || "bold" in lower || "light" in lower || "thin" in lower) score -= 15
        if ("regular" in lower || "normal" in lower || "fallback" in lower || "miui" in lower || "misans" in lower || "milan" in lower || "roboto" in lower) score += 20
        return score
    }

    private fun buildTokensJson(
        lightColors: Map<String, String>,
        darkColors: Map<String, String>,
        fallbackSeed: String = "#0078D7",
        fontSpec: String = "",
    ): JsonObject {
        val seed = pickColor(lightColors, ACCENT_KEYS)
            ?: pickColor(darkColors, ACCENT_KEYS)
            ?: lightColors.values.firstOrNull { !isNeutralGray(it) }
            ?: fallbackSeed
        return buildJsonObject {
            put("palette", "Seed")
            put("seed", seed)
            put("corner", 18)
            put("gap", 8)
            put("outerPadding", 14)
            put("label", "")
            put("showSectionHeading", true)
            if (fontSpec.isNotEmpty()) put("font", fontSpec)
            putJsonObject("roles") {
                pickColor(lightColors, ACCENT_KEYS)?.let { put("primary", it) }
                pickColor(lightColors, BG_KEYS)?.let { put("background", it) }
                pickColor(lightColors, SURFACE_KEYS)?.let { put("surface", it) }
                pickColor(lightColors, ON_SURFACE_KEYS)?.let { put("onSurface", it) }
                pickColor(lightColors, ON_SURFACE_VARIANT_KEYS)?.let { put("onSurfaceVariant", it) }
            }
            putJsonObject("darkRoles") {
                pickColor(darkColors, ACCENT_KEYS)?.let { put("primary", it) }
                pickColor(darkColors, BG_KEYS)?.let { put("background", it) }
                pickColor(darkColors, SURFACE_KEYS)?.let { put("surface", it) }
                pickColor(darkColors, ON_SURFACE_KEYS)?.let { put("onSurface", it) }
                pickColor(darkColors, ON_SURFACE_VARIANT_KEYS)?.let { put("onSurfaceVariant", it) }
            }
        }
    }

    private fun pickColor(colors: Map<String, String>, keywords: List<String>): String? {
        for (keyword in keywords) {
            val match = colors.entries.firstOrNull { it.key.contains(keyword, ignoreCase = true) }
            if (match != null) return match.value
        }
        return null
    }

    private fun isNeutralGray(hex: String): Boolean {
        val r = hex.substring(1, 3).toInt(16)
        val g = hex.substring(3, 5).toInt(16)
        val b = hex.substring(5, 7).toInt(16)
        val spread = maxOf(r, g, b) - minOf(r, g, b)
        return spread < 18
    }

    private data class DescInfo(val title: String, val author: String, val uiVersion: String)

    private fun parseDescriptionXml(xmlBytes: ByteArray): DescInfo {
        return runCatching {
            val doc = secureXmlBuilder().parse(ByteArrayInputStream(xmlBytes))
            fun tag(name: String): String = doc.getElementsByTagName(name).item(0)?.textContent?.trim().orEmpty()
            val title = tag("title").ifBlank { tag("name") }
            val author = tag("author").ifBlank { tag("designer") }
            val uiVersion = tag("uiVersion")
            DescInfo(title, author, uiVersion)
        }.getOrDefault(DescInfo("", "", ""))
    }

    private fun parseThemeValuesXml(xmlBytes: ByteArray, out: MutableMap<String, String>) {
        runCatching {
            val doc = secureXmlBuilder().parse(ByteArrayInputStream(xmlBytes))
            val nodes = doc.getElementsByTagName("color")
            for (i in 0 until nodes.length) {
                val el = nodes.item(i) as? Element ?: continue
                val key = el.getAttribute("name").trim()
                val raw = el.textContent?.trim().orEmpty()
                val rgb = normalizeOpaqueHex(raw)
                if (key.isNotEmpty() && rgb != null) {
                    out[key] = rgb
                }
            }
        }
    }

    private fun normalizeOpaqueHex(raw: String): String? {
        if (!raw.startsWith("#")) return null
        val hex = raw.drop(1)
        if (!hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
        return when (hex.length) {
            6 -> "#${hex.uppercase(Locale.ROOT)}"
            8 -> {
                val alpha = hex.substring(0, 2).toInt(16)
                if (alpha < 0x1A) null else "#${hex.substring(2).uppercase(Locale.ROOT)}"
            }
            3 -> {
                val expanded = hex.map { "$it$it" }.joinToString("")
                "#${expanded.uppercase(Locale.ROOT)}"
            }
            else -> null
        }
    }

    private fun secureXmlBuilder() = DocumentBuilderFactory.newInstance().apply {
        runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        isExpandEntityReferences = false
    }.newDocumentBuilder()

    private fun isZipPayload(bytes: ByteArray): Boolean =
        bytes.size >= 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte() &&
            (bytes[2] == 0x03.toByte() || bytes[2] == 0x05.toByte())

    private fun isValidStaticMedia(content: ByteArray, ext: String): Boolean {
        fun at(index: Int) = content.getOrNull(index)?.toInt()?.and(255)
        fun sig(index: Int, vararg values: Int) = values.indices.all { at(index + it) == values[it] }
        return when (ext) {
            "png" -> sig(0, 137, 80, 78, 71, 13, 10, 26, 10)
            "jpg" -> sig(0, 255, 216, 255)
            "webp" -> sig(0, 82, 73, 70, 70) && sig(8, 87, 69, 66, 80)
            "ttf" -> sig(0, 0, 1, 0, 0) || sig(0, 116, 114, 117, 101) || sig(0, 79, 84, 84, 79)
            "otf" -> sig(0, 79, 84, 84, 79) || sig(0, 0, 1, 0, 0)
            else -> false
        }
    }

    private fun sanitizePackId(title: String): String {
        val ascii = title.lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
            .take(48)
        return if (ascii.isNotEmpty() && ascii.first() in 'a'..'z') "mtz-$ascii" else "mtz-imported"
    }

    private fun readBounded(stream: InputStream, limit: Int): ByteArray =
        requireNotNull(readBoundedOrNull(stream, limit)) { "Entry exceeds size limit ($limit bytes)" }

    private fun readBoundedOrNull(stream: InputStream, limit: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val count = stream.read(buf)
            if (count < 0) break
            total += count
            if (total > limit) return null
            out.write(buf, 0, count)
        }
        return out.toByteArray()
    }

    private fun writePrismZip(
        destination: File,
        manifest: JsonObject,
        archetype: JsonObject,
        motion: JsonObject,
        tokens: JsonObject,
        properties: JsonArray,
        appOverrides: Map<String, JsonObject>,
        systemDocs: Map<String, JsonObject>,
        resources: Map<String, ByteArray>,
    ) {
        ZipOutputStream(destination.outputStream().buffered()).use { zip ->
            fun put(name: String, bytes: ByteArray) {
                zip.putNextEntry(ZipEntry(name).apply { time = 0 })
                zip.write(bytes)
                zip.closeEntry()
            }
            put("manifest.json", manifest.toString().toByteArray())
            put("archetype.json", archetype.toString().toByteArray())
            put("motion.json", motion.toString().toByteArray())
            put("tokens.json", tokens.toString().toByteArray())
            put("properties.json", properties.toString().toByteArray())
            appOverrides.toSortedMap().forEach { (pkg, obj) ->
                put("apps/$pkg/tokens.json", obj.toString().toByteArray())
            }
            systemDocs.toSortedMap().forEach { (doc, obj) ->
                put("system/$doc.json", obj.toString().toByteArray())
            }
            resources.toSortedMap().forEach { (path, bytes) ->
                put(path, bytes)
            }
        }
    }

    private fun defaultMiuiStyleArchetype(): JsonObject = buildJsonObject {
        put("shell", "floating_capsule")
        put("collection", "grouped_cards")
        put("controls", "expressive")
        put("overlays", "expressive")
        putJsonObject("slots") {
            put("Toggle", rowSlot(includeControl = true, includeValue = false))
            put("Action", rowSlot(includeControl = false, includeValue = true))
            put("Slider", columnControlSlot())
            put("Choice", columnControlSlot())
            put("Metric", rowSlot(includeControl = false, includeValue = true))
        }
    }

    private fun rowSlot(includeControl: Boolean, includeValue: Boolean): JsonObject = buildJsonObject {
        put("type", "Row")
        put("padding", 14)
        put("gap", 12)
        putJsonArray("children") {
            addJsonObject { put("type", "@icon"); put("size", 24) }
            addJsonObject {
                put("type", "Column")
                put("weight", 1)
                put("gap", 3)
                putJsonArray("children") {
                    addJsonObject { put("type", "@title") }
                    addJsonObject { put("type", "@subtitle") }
                    if (includeValue) addJsonObject { put("type", "@value") }
                    addJsonObject { put("type", "@metric") }
                }
            }
            if (includeControl) addJsonObject { put("type", "@control") }
        }
    }

    private fun columnControlSlot(): JsonObject = buildJsonObject {
        put("type", "Row")
        put("padding", 14)
        put("gap", 12)
        putJsonArray("children") {
            addJsonObject { put("type", "@icon"); put("size", 24) }
            addJsonObject {
                put("type", "Column")
                put("weight", 1)
                put("gap", 4)
                putJsonArray("children") {
                    addJsonObject { put("type", "@title") }
                    addJsonObject { put("type", "@subtitle") }
                    addJsonObject { put("type", "@control") }
                }
            }
        }
    }

    private fun defaultMiuiStyleMotion(): JsonObject = buildJsonObject {
        putJsonObject("functions") {
            put("mi_ease", "1 - pow(1 - t, 3)")
        }
        put("easing", "mi_ease")
        put("durationMs", 320)
        putJsonObject("channels") {
            put("ScaleX", "1 - .025 * press")
            put("ScaleY", "1 - .025 * press")
        }
    }

    private fun isSafeBootAnimationZip(content: ByteArray): Boolean {
        var hasDesc = false
        var entries = 0
        return runCatching {
            ZipInputStream(ByteArrayInputStream(content)).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    entries++
                    if (entries > 512) return false
                    val name = entry.name
                    if (name.startsWith("/") || name.contains("..")) return false
                    if (!entry.isDirectory) {
                        val lower = name.lowercase(Locale.ROOT)
                        if (lower == "desc.txt") {
                            hasDesc = true
                        } else {
                            val ok = lower.endsWith(".png") || lower.endsWith(".jpg") ||
                                lower.endsWith(".jpeg") || lower.endsWith(".webp") || lower.endsWith(".wav")
                            if (!ok) return false
                        }
                    }
                    zis.closeEntry()
                }
            }
            hasDesc && entries in 2..512
        }.getOrDefault(false)
    }
}
