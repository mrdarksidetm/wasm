package com.mrdartsidetm.wasm.ui.theme

import android.content.Context
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Central registry of emoji font packs:
 * - [WHATSAPP] (`2.26.8.72`) is the sole bundled emoji pack to keep APK size minimal.
 * - [FACEBOOK] and [IOS] are fetched internally from GitHub on demand and added as active options once downloaded.
 * - [CUSTOM] lets users import any `.ttf` / `.ttc` / `.otf` emoji font from device storage.
 * - [SYSTEM] uses the Android OS emoji font.
 */
enum class EmojiPackOption(
    val id: String,
    val displayName: String,
    val bundledAssetPath: String?,
    val bundledVersion: String,
    val description: String,
    val downloadUrl: String? = null,
    val fallbackDownloadUrl: String? = null,
    val approxSizeLabel: String? = null
) {
    WHATSAPP(
        id = "whatsapp",
        displayName = "WhatsApp Emojis",
        bundledAssetPath = "fonts/whatsapp_emoji.ttf",
        bundledVersion = "2.26.8.72",
        description = "Bundled default WhatsApp emoji set"
    ),
    FACEBOOK(
        id = "facebook",
        displayName = "Facebook Emojis",
        bundledAssetPath = null,
        bundledVersion = "16.0",
        description = "Facebook & Messenger emoji style",
        downloadUrl = "https://raw.githubusercontent.com/mrdarksidetm/wasm/v0.12.0/app/src/main/assets/fonts/facebook_emoji.ttf",
        approxSizeLabel = "37.6 MB"
    ),
    IOS(
        id = "ios",
        displayName = "iOS Emojis",
        bundledAssetPath = null,
        bundledVersion = "26.4",
        description = "Apple-style glossy emoji glyphs",
        downloadUrl = "https://raw.githubusercontent.com/mrdarksidetm/wasm/v0.12.0/app/src/main/assets/fonts/ios_emoji.ttf",
        fallbackDownloadUrl = "https://raw.githubusercontent.com/mrdarksidetm/assests/main/Emojis/iOS%2026.4.ttf",
        approxSizeLabel = "30.0 MB"
    ),
    CUSTOM(
        id = "custom",
        displayName = "Custom Emoji",
        bundledAssetPath = null,
        bundledVersion = "Device .ttf",
        description = "Imported from device storage"
    ),
    SYSTEM(
        id = "system",
        displayName = "System Default",
        bundledAssetPath = null,
        bundledVersion = "Android OS",
        description = "Use device built-in emoji font"
    );

    companion object {
        val DEFAULT: EmojiPackOption = WHATSAPP

        fun fromId(id: String): EmojiPackOption =
            values().firstOrNull { it.id == id } ?: DEFAULT
    }
}

data class EmojiInstallResult(
    val pack: EmojiPackOption,
    val label: String,
    val sizeBytes: Long
)

object EmojiFontManager {

    private const val EMOJI_OVERRIDES_DIR = "emoji_packs"

    @Volatile
    private var cachedKey: String? = null

    @Volatile
    private var cachedPlatformFamily: Any? = null

    fun isValidFontHeader(headerBytes: ByteArray): Boolean {
        if (headerBytes.size < 4) return false
        val b0 = headerBytes[0].toInt() and 0xFF
        val b1 = headerBytes[1].toInt() and 0xFF
        val b2 = headerBytes[2].toInt() and 0xFF
        val b3 = headerBytes[3].toInt() and 0xFF

        val isSfntTrueType = (b0 == 0x00 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00)
        val isOpenTypeCff = (b0 == 'O'.code && b1 == 'T'.code && b2 == 'T'.code && b3 == 'O'.code)
        val isAppleTrue = (b0 == 't'.code && b1 == 'r'.code && b2 == 'u'.code && b3 == 'e'.code)
        val isCollection = (b0 == 't'.code && b1 == 't'.code && b2 == 'c'.code && b3 == 'f'.code)
        return isSfntTrueType || isOpenTypeCff || isAppleTrue || isCollection
    }

    fun overrideFileForPack(context: Context, packId: String): File {
        val dir = File(context.filesDir, EMOJI_OVERRIDES_DIR)
        return File(dir, "${packId}_override.ttf")
    }

    fun hasOverride(context: Context, packId: String): Boolean {
        val f = overrideFileForPack(context, packId)
        return f.exists() && f.length() > 1024L
    }

    fun isPackInstalled(context: Context, pack: EmojiPackOption): Boolean =
        pack.bundledAssetPath != null || pack == EmojiPackOption.SYSTEM || hasOverride(context, pack.id)

    fun installedSizeBytes(context: Context, packId: String): Long =
        overrideFileForPack(context, packId).takeIf { it.exists() && it.length() > 1024L }?.length() ?: 0L

    @Synchronized
    fun invalidateCache() {
        cachedKey = null
        cachedPlatformFamily = null
    }

    /**
     * Validates a staged font file against SFNT/OpenType magic headers and the Android font parser,
     * then atomically promotes it to [destFile]. Shared by device imports and GitHub downloads.
     */
    fun validateAndPromoteFontFile(tempFile: File, destFile: File): Result<Long> {
        if (tempFile.length() < 1024L) {
            tempFile.delete()
            return Result.failure(IllegalArgumentException("Font file is too small to be valid."))
        }

        val header = ByteArray(4)
        FileInputStream(tempFile).use { it.read(header) }
        if (!isValidFontHeader(header)) {
            tempFile.delete()
            return Result.failure(IllegalArgumentException("Unsupported font format. Please choose a valid .ttf / .otf font."))
        }

        val loadOk = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val font = android.graphics.fonts.Font.Builder(tempFile).build()
                android.graphics.fonts.FontFamily.Builder(font).build()
                true
            } else {
                Typeface.createFromFile(tempFile) != null
            }
        } catch (_: Throwable) {
            false
        }
        if (!loadOk) {
            tempFile.delete()
            return Result.failure(IllegalArgumentException("Android could not parse this emoji font file."))
        }

        if (destFile.exists()) destFile.delete()
        if (!tempFile.renameTo(destFile)) {
            tempFile.copyTo(destFile, overwrite = true)
            tempFile.delete()
        }

        invalidateCache()
        return Result.success(destFile.length())
    }

    /**
     * Validates and installs an updated or custom `.ttf` / `.ttc` / `.otf` emoji font from device storage.
     */
    fun installUpdatedEmojiFont(
        context: Context,
        pack: EmojiPackOption,
        uri: Uri,
        sourceDisplayName: String?
    ): Result<EmojiInstallResult> {
        return try {
            val dir = File(context.filesDir, EMOJI_OVERRIDES_DIR).apply { mkdirs() }
            val tempFile = File(dir, "${pack.id}_staging_${System.currentTimeMillis()}.ttf")

            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tempFile).use { output ->
                    input.copyTo(output)
                }
            } ?: return Result.failure(IllegalStateException("Could not read selected font file."))

            val destFile = overrideFileForPack(context, pack.id)
            val promoted = validateAndPromoteFontFile(tempFile, destFile)
            val finalSize = promoted.getOrElse { return Result.failure(it) }

            val cleanLabel = sourceDisplayName
                ?.substringAfterLast('/')
                ?.removeSuffix(".ttf")
                ?.removeSuffix(".TTF")
                ?.removeSuffix(".otf")
                ?.removeSuffix(".OTF")
                ?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: "Custom TTF"

            Result.success(
                EmojiInstallResult(
                    pack = pack,
                    label = cleanLabel,
                    sizeBytes = finalSize
                )
            )
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    /**
     * Downloads [pack] directly from GitHub (`raw.githubusercontent.com`), validates the font binary,
     * and installs it into internal storage so it activates immediately without reinstalling the APK.
     */
    fun downloadEmojiPackFromGitHub(
        context: Context,
        pack: EmojiPackOption,
        onProgress: (Float?) -> Unit = {}
    ): Result<EmojiInstallResult> {
        val urls = listOfNotNull(pack.downloadUrl, pack.fallbackDownloadUrl)
        if (urls.isEmpty()) {
            return Result.failure(IllegalArgumentException("${pack.displayName} has no download URL."))
        }

        val dir = File(context.filesDir, EMOJI_OVERRIDES_DIR).apply { mkdirs() }
        var lastError: Throwable? = null

        for (urlStr in urls) {
            val tempFile = File(dir, "${pack.id}_dl_${System.currentTimeMillis()}.ttf")
            var conn: HttpURLConnection? = null
            try {
                onProgress(null)
                conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "Wasm-Android")
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("GitHub returned HTTP $code")
                }

                val totalBytes = conn.contentLengthLong
                var downloaded = 0L
                val buffer = ByteArray(32 * 1024)
                conn.inputStream.use { input ->
                    FileOutputStream(tempFile).use { output ->
                        while (true) {
                            if (Thread.currentThread().isInterrupted) {
                                throw InterruptedException("Download cancelled")
                            }
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            if (totalBytes > 0L) {
                                onProgress((downloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f))
                            }
                        }
                    }
                }

                val destFile = overrideFileForPack(context, pack.id)
                val promoted = validateAndPromoteFontFile(tempFile, destFile)
                val finalSize = promoted.getOrElse { throw it }

                return Result.success(
                    EmojiInstallResult(
                        pack = pack,
                        label = "v${pack.bundledVersion}",
                        sizeBytes = finalSize
                    )
                )
            } catch (t: Throwable) {
                tempFile.delete()
                lastError = t
            } finally {
                conn?.disconnect()
            }
        }

        return Result.failure(lastError ?: IllegalStateException("Failed to download ${pack.displayName}."))
    }

    fun clearPackOverride(context: Context, pack: EmojiPackOption) {
        runCatching {
            val f = overrideFileForPack(context, pack.id)
            if (f.exists()) f.delete()
        }
        invalidateCache()
    }

    /**
     * Loads and caches the platform `android.graphics.fonts.FontFamily` for the active emoji pack
     * so sliding GSF axes or recomposing typography reuses the bitmap TTF in memory.
     */
    fun getCachedPlatformEmojiFamily(
        context: Context,
        emojiPackId: String,
        emojiRevision: Int
    ): android.graphics.fonts.FontFamily? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val pack = EmojiPackOption.fromId(emojiPackId)
        val overrideFile = overrideFileForPack(context, pack.id).takeIf { it.exists() && it.length() > 1024L }

        if (pack == EmojiPackOption.SYSTEM && overrideFile == null) {
            return null
        }

        val cacheKey = "${pack.id}|${overrideFile?.absolutePath ?: pack.bundledAssetPath}|rev=$emojiRevision"
        val existing = cachedPlatformFamily
        if (cachedKey == cacheKey && existing is android.graphics.fonts.FontFamily) {
            return existing
        }

        return synchronized(this) {
            val again = cachedPlatformFamily
            if (cachedKey == cacheKey && again is android.graphics.fonts.FontFamily) {
                return@synchronized again
            }
            val built = try {
                val font = when {
                    overrideFile != null -> android.graphics.fonts.Font.Builder(overrideFile).build()
                    pack.bundledAssetPath != null -> android.graphics.fonts.Font.Builder(context.assets, pack.bundledAssetPath).build()
                    else -> null
                }
                font?.let { android.graphics.fonts.FontFamily.Builder(it).build() }
            } catch (_: Throwable) {
                null
            }
            if (built != null) {
                cachedKey = cacheKey
                cachedPlatformFamily = built
            }
            built
        }
    }
}
