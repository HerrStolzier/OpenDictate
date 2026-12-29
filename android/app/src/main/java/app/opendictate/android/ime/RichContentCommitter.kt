package app.opendictate.android.ime

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.core.content.FileProvider
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import androidx.core.view.inputmethod.InputContentInfoCompat
import java.io.File

/**
 * Delivers Stickers (512×512 transparent WebP / `image/webp.wasticker`) and GIFs (`image/gif`)
 * directly into target Android apps (WhatsApp, Signal, Telegram, Google Messages, Instagram,
 * and OpenDictate's own live test box) via [InputConnectionCompat.commitContent].
 *
 * Includes WhatsApp's `image/webp.wasticker` negotiation so 512×512 transparent WebP stickers
 * arrive as genuine die-cut stickers rather than flattened white-box photos.
 */
object RichContentCommitter {

    const val MIME_WASTICKER = "image/webp.wasticker"
    const val MIME_WEBP = "image/webp"
    const val MIME_GIF = "image/gif"
    const val MIME_PNG = "image/png"

    private val WHATSAPP_PACKAGES = setOf("com.whatsapp", "com.whatsapp.w4b")

    enum class DeliveryOutcome {
        /** Accepted directly into the chat/editor via `InputConnectionCompat.commitContent`. */
        COMMITTED_DIRECT,
        /** Target field only accepts plain text; fallback emoji text was inserted instead. */
        INSERTED_FALLBACK_EMOJI,
        /** Target field rejected `commitContent`; image URI was copied to system clipboard. */
        COPIED_TO_CLIPBOARD,
        /** Delivery failed (missing file or inactive input connection). */
        FAILED
    }

    /**
     * Resolves the best MIME type accepted by [editorInfo] for a given media file.
     *
     * Crucial WhatsApp rule: when sending a 512×512 transparent `.webp` sticker into WhatsApp
     * (or any editor advertising `image/webp.wasticker`), `image/webp.wasticker` MUST be preferred
     * over generic `image/webp` so WhatsApp treats it as a transparent sticker instead of a flat photo.
     */
    fun negotiateMimeType(
        advertisedMimeTypes: Array<String>,
        packageName: String?,
        rawMimeType: String,
        isSticker512Webp: Boolean
    ): String? {
        if (isSticker512Webp && rawMimeType == MIME_WEBP) {
            val acceptsWaSticker = advertisedMimeTypes.any { mimeMatches(it, MIME_WASTICKER) }
            if (acceptsWaSticker) return MIME_WASTICKER
            if (packageName in WHATSAPP_PACKAGES && advertisedMimeTypes.any { mimeMatches(it, MIME_WEBP) }) {
                return MIME_WASTICKER
            }
        }
        if (advertisedMimeTypes.any { mimeMatches(it, rawMimeType) }) {
            return rawMimeType
        }
        return null
    }

    fun editorAcceptsRichImages(editorInfo: EditorInfo?): Boolean {
        if (editorInfo == null) return false
        val advertised = EditorInfoCompat.getContentMimeTypes(editorInfo)
        return advertised.any {
            mimeMatches(it, MIME_WEBP) ||
                mimeMatches(it, MIME_WASTICKER) ||
                mimeMatches(it, MIME_GIF) ||
                mimeMatches(it, MIME_PNG)
        }
    }

    fun commitMediaFile(
        context: Context,
        inputConnection: InputConnection?,
        editorInfo: EditorInfo?,
        mediaFile: File,
        rawMimeType: String,
        descriptionLabel: String,
        isSticker512Webp: Boolean = false,
        fallbackEmoji: String? = null
    ): DeliveryOutcome {
        if (!mediaFile.isFile || mediaFile.length() <= 0L) return DeliveryOutcome.FAILED
        val authority = "${context.packageName}.richcontent"
        val contentUri: Uri = runCatching {
            FileProvider.getUriForFile(context, authority, mediaFile)
        }.getOrNull() ?: return DeliveryOutcome.FAILED

        if (inputConnection != null && editorInfo != null) {
            val advertised = EditorInfoCompat.getContentMimeTypes(editorInfo)
            val chosenMime = negotiateMimeType(
                advertisedMimeTypes = advertised,
                packageName = editorInfo.packageName,
                rawMimeType = rawMimeType,
                isSticker512Webp = isSticker512Webp
            )
            if (chosenMime != null) {
                val mimeArray = if (chosenMime == MIME_WASTICKER) {
                    arrayOf(MIME_WASTICKER, MIME_WEBP)
                } else {
                    arrayOf(chosenMime)
                }
                val info = InputContentInfoCompat(
                    contentUri,
                    ClipDescription(descriptionLabel.ifBlank { "OpenDictate Media" }, mimeArray),
                    null
                )
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
                    InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION
                } else {
                    0
                }
                val committed = runCatching {
                    InputConnectionCompat.commitContent(inputConnection, editorInfo, info, flags, null)
                }.getOrDefault(false)
                if (committed) return DeliveryOutcome.COMMITTED_DIRECT
            }
        }

        // Plain-text-only field fallback: copy URI to clipboard, or insert matching reaction emoji.
        val cm = context.getSystemService(ClipboardManager::class.java)
        val copied = runCatching {
            if (cm != null) {
                val clip = ClipData.newUri(context.contentResolver, descriptionLabel, contentUri)
                cm.setPrimaryClip(clip)
                true
            } else {
                false
            }
        }.getOrDefault(false)
        if (copied) return DeliveryOutcome.COPIED_TO_CLIPBOARD

        if (!fallbackEmoji.isNullOrEmpty() && inputConnection != null) {
            inputConnection.commitText(fallbackEmoji, 1)
            return DeliveryOutcome.INSERTED_FALLBACK_EMOJI
        }
        return DeliveryOutcome.FAILED
    }

    internal fun mimeMatches(filter: String, target: String): Boolean {
        val f = filter.lowercase().trim()
        val t = target.lowercase().trim()
        if (f == "*/*" || f == t) return true
        val slashF = f.indexOf('/')
        val slashT = t.indexOf('/')
        if (slashF <= 0 || slashT <= 0) return false
        val typeF = f.substring(0, slashF)
        val subF = f.substring(slashF + 1)
        val typeT = t.substring(0, slashT)
        return typeF == typeT && subF == "*"
    }
}
