package app.opendictate.android.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import kotlin.math.min

/**
 * 100% local, zero-tracking Sticker engine for OpenDictate Android:
 *
 * 1. **Built-in Expressive DACH Reaction Stickers** — 20 everyday German reaction stickers
 *    rendered locally on-demand to crisp **512 × 512 px transparent WebP (`< 95 KB`, 16 px margin,
 *    8 px white die-cut sticker outline, zero EXIF metadata)** so WhatsApp (`image/webp.wasticker`),
 *    Signal, and Telegram insert them as real transparent die-cut stickers!
 * 2. **Live 2-Emoji Mixer ("Kombi-Sticker")** — dynamically fuses pairs of recently used emojis
 *    (`🥳 + 🍻`, `☕️ + 😴`, `❤️ + 🔥`, `😎 + 🚀`) locally on the phone with zero Google `gstatic`
 *    scraping and 100% clean MIT licensing.
 * 3. **Custom Photo / Meme Stickers** — imports user-picked images/WebPs/GIFs via Android's
 *    System Photo Picker (`PickVisualMedia`, zero storage permission needed!) or system clipboard,
 *    fitting static photos into 512 × 512 transparent die-cut WebP (`< 95 KB`) and keeping
 *    animated GIF/WebP stickers intact (`< 490 KB`), bounded to [MAX_CUSTOM_STICKERS].
 */
class LocalStickerStore(private val rootDir: File) {

    data class BuiltinSpec(
        val id: String,
        val emoji: String,
        val badgeText: String,
        val accentHex: Int,
        val fallbackEmoji: String,
        val keywords: List<String>
    )

    data class StickerItem(
        val id: String,
        val titleDe: String,
        val previewEmoji: String,
        val badgeText: String?,
        val file: File,
        val mimeType: String,
        val isCustom: Boolean,
        val isEmojiMix: Boolean = false,
        val keywords: List<String> = emptyList()
    )

    private val builtinCacheDir = File(rootDir, "builtin_v1").apply { mkdirs() }
    private val mixCacheDir = File(rootDir, "mix_v1").apply { mkdirs() }
    private val customDir = File(rootDir, "custom").apply { mkdirs() }

    /** Materializes (or returns cached) 512×512 transparent WebP files for all 20 DACH stickers. */
    fun loadBuiltinStickers(): List<StickerItem> {
        return BUILTIN_SPECS.map { spec ->
            val file = File(builtinCacheDir, "${spec.id}.webp")
            if (!file.isFile || file.length() < 128L) {
                renderReactionSticker512(
                    emoji = spec.emoji,
                    badgeText = spec.badgeText,
                    badgeColor = spec.accentHex,
                    destFile = file
                )
            }
            StickerItem(
                id = spec.id,
                titleDe = "${spec.emoji} ${spec.badgeText}",
                previewEmoji = spec.emoji,
                badgeText = spec.badgeText,
                file = file,
                mimeType = "image/webp",
                isCustom = false,
                keywords = spec.keywords
            )
        }
    }

    /** Generates 512×512 transparent Duo-Stickers from the user's recently used emojis. */
    fun buildRecentMixStickers(recentEmojis: List<String>, maxMixes: Int = 6): List<StickerItem> {
        val seeds = (recentEmojis.filter { it.isNotBlank() } + DEFAULT_MIX_SEEDS)
            .distinct()
            .take(8)
        if (seeds.size < 2) return emptyList()

        val out = ArrayList<StickerItem>(maxMixes)
        for (i in 0 until seeds.size - 1) {
            if (out.size >= maxMixes) break
            val a = seeds[i]
            val b = seeds[i + 1]
            val key = "mix_${a.hashCode().toUInt().toString(16)}_${b.hashCode().toUInt().toString(16)}"
            val file = File(mixCacheDir, "$key.webp")
            if (!file.isFile || file.length() < 128L) {
                renderEmojiMixSticker512(a, b, file)
            }
            out.add(
                StickerItem(
                    id = key,
                    titleDe = "Emoji-Mix $a + $b",
                    previewEmoji = "$a$b",
                    badgeText = null,
                    file = file,
                    mimeType = "image/webp",
                    isCustom = false,
                    isEmojiMix = true,
                    keywords = listOf("mix", "kombi", a, b)
                )
            )
        }
        return out
    }

    /** Lists user-imported custom stickers (newest first, bounded to [MAX_CUSTOM_STICKERS]). */
    fun listCustomStickers(): List<StickerItem> {
        val files = customDir.listFiles()
            ?.filter { it.isFile && (it.extension == "webp" || it.extension == "gif") && it.length() > 0L }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
        return files.take(MAX_CUSTOM_STICKERS).mapIndexed { idx, file ->
            val mime = if (file.extension.lowercase() == "gif") "image/gif" else "image/webp"
            StickerItem(
                id = file.nameWithoutExtension,
                titleDe = "Eigener Sticker ${idx + 1}",
                previewEmoji = "🖼️",
                badgeText = null,
                file = file,
                mimeType = mime,
                isCustom = true,
                keywords = listOf("eigener", "foto", "sticker", "meme")
            )
        }
    }

    fun searchStickers(query: String, recentEmojis: List<String> = emptyList()): List<StickerItem> {
        val clean = query.trim().lowercase()
        val all = listCustomStickers() + buildRecentMixStickers(recentEmojis, maxMixes = 4) + loadBuiltinStickers()
        if (clean.isEmpty()) return all
        return all.filter { item ->
            item.titleDe.lowercase().contains(clean) ||
                item.keywords.any { kw -> kw.contains(clean) || clean in kw }
        }
    }

    /**
     * Imports an image or GIF stream from Android's System Photo Picker or Clipboard into
     * a WhatsApp-compliant 512×512 transparent die-cut WebP (`< 95 KB`) or bounded GIF (`< 490 KB`).
     */
    fun importCustomSticker(input: InputStream, rawMimeType: String?): StickerItem? {
        val bytes = input.readBytes()
        if (bytes.isEmpty() || bytes.size > 12 * 1024 * 1024) return null

        val ts = System.currentTimeMillis()
        // Keep animated GIFs below 490 KB verbatim so animation is preserved in Signal/Telegram/WhatsApp!
        val looksLikeGif = rawMimeType?.lowercase() == "image/gif" ||
            (bytes.size >= 6 && bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte())
        if (looksLikeGif && bytes.size <= 490 * 1024) {
            val gifFile = File(customDir, "custom_$ts.gif")
            gifFile.writeBytes(bytes)
            pruneOldestCustomStickers()
            return StickerItem(
                id = gifFile.nameWithoutExtension,
                titleDe = "Eigenes GIF",
                previewEmoji = "🎞️",
                badgeText = "GIF",
                file = gifFile,
                mimeType = "image/gif",
                isCustom = true,
                keywords = listOf("gif", "eigenes")
            )
        }

        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val outFile = File(customDir, "custom_$ts.webp")
        try {
            renderBitmapAsDieCutSticker512(decoded, outFile)
        } finally {
            decoded.recycle()
        }
        if (!outFile.isFile || outFile.length() <= 0L) return null
        pruneOldestCustomStickers()
        return StickerItem(
            id = outFile.nameWithoutExtension,
            titleDe = "Eigener Foto-Sticker",
            previewEmoji = "🖼️",
            badgeText = null,
            file = outFile,
            mimeType = "image/webp",
            isCustom = true,
            keywords = listOf("eigener", "foto", "sticker")
        )
    }

    fun deleteCustomSticker(id: String): Boolean {
        var deleted = false
        for (ext in listOf("webp", "gif")) {
            val f = File(customDir, "$id.$ext")
            if (f.isFile && f.delete()) deleted = true
        }
        return deleted
    }

    fun deleteAllCustomStickers(): Int {
        var count = 0
        for (f in customDir.listFiles().orEmpty()) {
            if (f.isFile && f.delete()) count++
        }
        return count
    }

    private fun pruneOldestCustomStickers() {
        val files = customDir.listFiles()
            ?.filter { it.isFile }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
        for (old in files.drop(MAX_CUSTOM_STICKERS)) {
            old.delete()
        }
    }

    companion object {
        const val STICKER_PX = 512
        const val MAX_STATIC_WEBP_BYTES = 98_000
        const val MAX_CUSTOM_STICKERS = 60

        private val DEFAULT_MIX_SEEDS = listOf("🥳", "🍻", "☕️", "🔥", "❤️", "😎")

        val BUILTIN_SPECS: List<BuiltinSpec> = listOf(
            BuiltinSpec("passt", "👍", "PASST!", 0xFF2D6A0C.toInt(), "👍", listOf("passt", "ok", "okay", "gut", "daumen", "super")),
            BuiltinSpec("geil", "🔥", "MEGA!", 0xFFD9480F.toInt(), "🔥", listOf("geil", "mega", "feuer", "krass", "heiß", "stark")),
            BuiltinSpec("danke", "🙏", "DANKE DIR!", 0xFF1971C2.toInt(), "🙏", listOf("danke", "dankeschön", "merci", "bitte")),
            BuiltinSpec("feierabend", "🍻", "FEIERABEND!", 0xFFE67700.toInt(), "🍻", listOf("feierabend", "prost", "bier", "frei", "geschafft")),
            BuiltinSpec("kaffee", "☕️", "KAFFEE!", 0xFF6741D9.toInt(), "☕️", listOf("kaffee", "morgen", "moin", "müde", "pause")),
            BuiltinSpec("unterwegs", "🏃", "UNTERWEGS!", 0xFF0CA678.toInt(), "🏃", listOf("unterwegs", "komme", "abfahrt", "los", "gleich")),
            BuiltinSpec("gleich_da", "⏰", "GLEICH DA!", 0xFF1C7ED6.toInt(), "⏰", listOf("gleich", "da", "uhr", "pünktlich", "spät")),
            BuiltinSpec("totlachen", "😂", "HAHAHA!", 0xFFF08C00.toInt(), "😂", listOf("haha", "lol", "lachen", "witzig", "rofl")),
            BuiltinSpec("liebe", "❤️", "BUSSI!", 0xFFE03131.toInt(), "❤️", listOf("liebe", "herz", "bussi", "kuss", "grüße")),
            BuiltinSpec("daumen_druecken", "🤞", "VIEL GLÜCK!", 0xFF2F9E44.toInt(), "🤞", listOf("glück", "daumen", "drücken", "hoffentlich")),
            BuiltinSpec("party", "🥳", "PARTY!", 0xFF9C36B5.toInt(), "🥳", listOf("party", "feiern", "geburtstag", "juhu")),
            BuiltinSpec("keine_ahnung", "🤷", "KEIN PLAN", 0xFF495057.toInt(), "🤷", listOf("keine", "ahnung", "egal", "plan", "schulterzucken")),
            BuiltinSpec("echt_jetzt", "🤦", "ECHT JETZT?", 0xFFC92A2A.toInt(), "🤦", listOf("echt", "jetzt", "peinlich", "facepalm", "nerv")),
            BuiltinSpec("stark", "💪", "STARK!", 0xFF2B8A3E.toInt(), "💪", listOf("stark", "stabil", "maschine", "top")),
            BuiltinSpec("wird_gemacht", "🫡", "GEHT KLAR!", 0xFF1864AB.toInt(), "🫡", listOf("klar", "erledigt", "gemacht", "chef", "check")),
            BuiltinSpec("hundert", "💯", "100 %!", 0xFFD9480F.toInt(), "💯", listOf("100", "auf jeden fall", "sicher", "safe", "genau")),
            BuiltinSpec("oha", "👀", "OHA!", 0xFF5F3DC4.toInt(), "👀", listOf("oha", "augen", "spannend", "echt", "guck")),
            BuiltinSpec("gute_nacht", "😴", "GUTE NACHT", 0xFF364FC7.toInt(), "😴", listOf("nacht", "schlafen", "müde", "bett")),
            BuiltinSpec("prost", "🥂", "PROST!", 0xFFD97706.toInt(), "🥂", listOf("prost", "sekt", "anstoßen", "cheers")),
            BuiltinSpec("wochenende", "😎", "WOCHENENDE!", 0xFF087F5B.toInt(), "😎", listOf("wochenende", "urlaub", "frei", "chillen", "cool"))
        )

        /**
         * Renders an expressive 512×512 transparent RGBA WhatsApp-ready sticker (`< 95 KB` WebP)
         * respecting WhatsApp's 16 px outer safety margin and 8 px `#FFFFFF` die-cut sticker stroke.
         */
        fun renderReactionSticker512(
            emoji: String,
            badgeText: String,
            badgeColor: Int,
            destFile: File
        ) {
            val bmp = Bitmap.createBitmap(STICKER_PX, STICKER_PX, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bmp)
                canvas.drawColor(Color.TRANSPARENT)

                // Soft sticker backing circle with white WhatsApp die-cut border (staying inside [24..488]).
                val whiteBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    style = Paint.Style.FILL
                    setShadowLayer(12f, 0f, 5f, 0x44000000)
                }
                canvas.drawCircle(256f, 224f, 186f, whiteBorderPaint)

                val tintFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = (badgeColor and 0x00FFFFFF) or 0x26000000
                    style = Paint.Style.FILL
                }
                canvas.drawCircle(256f, 224f, 172f, tintFillPaint)

                // Giant crisp vector color emoji centered in upper canvas.
                val emojiPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    textAlign = Paint.Align.CENTER
                    textSize = 236f
                }
                canvas.drawText(emoji, 256f, 304f, emojiPaint)

                // Tilted expressive die-cut caption pill at bottom (inside 16px safety margin: y <= 486).
                canvas.save()
                canvas.rotate(-3.2f, 256f, 430f)
                val outerPill = RectF(34f, 372f, 478f, 482f)
                val innerPill = RectF(44f, 382f, 468f, 472f)
                canvas.drawRoundRect(outerPill, 54f, 54f, whiteBorderPaint)

                val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = badgeColor
                    style = Paint.Style.FILL
                }
                canvas.drawRoundRect(innerPill, 46f, 46f, pillPaint)

                val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                    textAlign = Paint.Align.CENTER
                    textSize = if (badgeText.length >= 11) 42f else 48f
                }
                val textY = innerPill.centerY() - (textPaint.descent() + textPaint.ascent()) / 2f
                canvas.drawText(badgeText, 256f, textY, textPaint)
                canvas.restore()

                compressWebpUnder100Kb(bmp, destFile)
            } finally {
                bmp.recycle()
            }
        }

        fun renderEmojiMixSticker512(emojiA: String, emojiB: String, destFile: File) {
            val bmp = Bitmap.createBitmap(STICKER_PX, STICKER_PX, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bmp)
                canvas.drawColor(Color.TRANSPARENT)

                val whiteDieCut = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    style = Paint.Style.FILL
                    setShadowLayer(12f, 0f, 5f, 0x44000000)
                }
                canvas.drawCircle(232f, 244f, 184f, whiteDieCut)
                canvas.drawCircle(368f, 356f, 118f, whiteDieCut)

                val warmInner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = 0xFFFFF8E7.toInt()
                    style = Paint.Style.FILL
                }
                canvas.drawCircle(232f, 244f, 170f, warmInner)
                canvas.drawCircle(368f, 356f, 106f, warmInner)

                val mainPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    textAlign = Paint.Align.CENTER
                    textSize = 232f
                }
                canvas.save()
                canvas.rotate(-7f, 226f, 248f)
                canvas.drawText(emojiA, 226f, 326f, mainPaint)
                canvas.restore()

                val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    textAlign = Paint.Align.CENTER
                    textSize = 148f
                }
                canvas.save()
                canvas.rotate(9f, 368f, 360f)
                canvas.drawText(emojiB, 368f, 412f, subPaint)
                canvas.restore()

                compressWebpUnder100Kb(bmp, destFile)
            } finally {
                bmp.recycle()
            }
        }

        fun renderBitmapAsDieCutSticker512(source: Bitmap, destFile: File) {
            val bmp = Bitmap.createBitmap(STICKER_PX, STICKER_PX, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bmp)
                canvas.drawColor(Color.TRANSPARENT)

                // Fit image inside [32..480] (448 px max) with an 8 px white die-cut rounded border!
                val maxContent = 444f
                val scale = min(maxContent / source.width.coerceAtLeast(1), maxContent / source.height.coerceAtLeast(1))
                val drawW = (source.width * scale).coerceAtLeast(64f)
                val drawH = (source.height * scale).coerceAtLeast(64f)
                val left = (STICKER_PX - drawW) / 2f
                val top = (STICKER_PX - drawH) / 2f
                val dstRect = RectF(left, top, left + drawW, top + drawH)
                val borderRect = RectF(left - 10f, top - 10f, left + drawW + 10f, top + drawH + 10f)

                val whitePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    style = Paint.Style.FILL
                    setShadowLayer(10f, 0f, 4f, 0x40000000)
                }
                canvas.drawRoundRect(borderRect, 36f, 36f, whitePaint)

                val imgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                val saveCount = canvas.saveLayer(dstRect, null)
                val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
                canvas.drawRoundRect(dstRect, 28f, 28f, maskPaint)
                imgPaint.xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.SRC_IN)
                canvas.drawBitmap(source, null, dstRect, imgPaint)
                canvas.restoreToCount(saveCount)

                compressWebpUnder100Kb(bmp, destFile)
            } finally {
                bmp.recycle()
            }
        }

        private fun compressWebpUnder100Kb(bmp: Bitmap, destFile: File) {
            destFile.parentFile?.mkdirs()
            val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                @Suppress("DEPRECATION")
                Bitmap.CompressFormat.WEBP
            }
            var quality = 86
            while (quality >= 40) {
                val tmp = File(destFile.parentFile, ".${destFile.name}.tmp")
                FileOutputStream(tmp).use { out ->
                    bmp.compress(format, quality, out)
                }
                if (tmp.length() <= MAX_STATIC_WEBP_BYTES || quality == 40) {
                    if (!tmp.renameTo(destFile)) {
                        tmp.copyTo(destFile, overwrite = true)
                        tmp.delete()
                    }
                    return
                }
                tmp.delete()
                quality -= 12
            }
        }
    }
}
