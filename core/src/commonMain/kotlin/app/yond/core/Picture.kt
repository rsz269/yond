package app.yond.core

import kotlinx.serialization.json.JsonObject

/**
 * A picture on the daemon's computer: the [blob] of the conversation, or else the file at [path]. Files change, so
 * [occasion] tells when it was mentioned.
 */
data class Picture(val blob: String? = null, val path: String? = null, val occasion: String = "") {
    /** To show, if it is a file. */
    val name: String get() = clean(path.orEmpty().trimEnd('/').substringAfterLast('/'))

    companion object {
        private val extensions = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp")

        fun isPicture(path: String) = path.substringAfterLast('.', "").lowercase() in extensions

        /** The pictures that [blocks] of a message link to, on the daemon's computer and not elsewhere. */
        fun linked(blocks: List<Block>, message: Message): List<Picture> = blocks.flatMap(::texts).flatMap { it.spans }.mapNotNull { span ->
            val url = span.url?.takeIf { span.style == Style.LINK && isPicture(it) } ?: return@mapNotNull null
            val isFile = url.startsWith("file://")
            if (!isFile && SCHEME.containsMatchIn(url)) return@mapNotNull null
            val path = if (isFile) url.removePrefix("file://") else url
            Picture(path = decode(path), occasion = message.messageId.orEmpty())
        }.distinct()

        private val SCHEME = Regex("^([A-Za-z][A-Za-z0-9+.-]*:|//)")

        private fun texts(block: Block): List<Styled> = when (block) {
            is Block.Paragraph -> listOf(block.text)
            is Block.Heading -> listOf(block.text)
            is Block.Table -> block.rows.flatten()
            is Block.Code, is Block.Rule -> emptyList()
        }

        /** With `%20` and the like as what they stand for. */
        private fun decode(path: String): String {
            if ('%' !in path) return path
            val bytes = path.encodeToByteArray()
            val result = ByteArray(bytes.size)
            var size = 0
            var i = 0
            while (i < bytes.size) {
                val code = if (bytes[i] == '%'.code.toByte() && i + 2 < bytes.size) bytes.decodeToString(i + 1, i + 3).takeIf { it.length == 2 && '+' !in it && '-' !in it }?.toIntOrNull(16) else null
                result[size++] = code?.toByte() ?: bytes[i]
                i += if (code != null) 3 else 1
            }
            return result.decodeToString(0, size)
        }

        internal fun of(content: JsonObject?): Picture? =
            if (content.text("type") == "image") content.obj("_meta").text("blob")?.let { Picture(blob = it) } else null
    }
}

/** A picture to send. */
class Attachment(val mimeType: String, val data: ByteArray)
