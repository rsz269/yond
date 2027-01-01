package app.yond.core

/** What `yondd pair` shows: where the daemon is, how to recognize it, and a code that works once. */
data class PairingLink(val host: String, val port: Int, val fingerprint: String, val code: String) {
    companion object {
        private const val PREFIX = "yond://pair?"
        private val ADDRESS = Regex("""(\[[0-9a-fA-F:.]+]|[A-Za-z0-9._-]+):(\d{1,5})""")
        private val FINGERPRINT = Regex("[0-9a-f]{64}")
        private val CODE = Regex("[A-Za-z0-9_-]+")

        fun parse(text: String): PairingLink? {
            val link = text.trim()
            if (!link.startsWith(PREFIX)) return null
            val params = link.removePrefix(PREFIX).split("&").associate {
                it.substringBefore("=") to (percentDecode(it.substringAfter("=", "")) ?: return null)
            }
            val (host, port) = ADDRESS.matchEntire(params["host"] ?: return null)?.destructured ?: return null
            return PairingLink(
                host = host.removeSurrounding("[", "]"),
                port = port.toInt().takeIf { it in 1..65535 } ?: return null,
                fingerprint = params["fp"]?.takeIf(FINGERPRINT::matches) ?: return null,
                code = params["code"]?.takeIf(CODE::matches) ?: return null,
            )
        }

        private fun percentDecode(text: String): String? {
            if ('%' !in text) return text
            val bytes = text.encodeToByteArray()
            val decoded = ByteArray(bytes.size)
            var length = 0
            var i = 0
            while (i < bytes.size) {
                if (bytes[i] == '%'.code.toByte()) {
                    if (i + 2 >= bytes.size) return null
                    decoded[length++] = bytes.decodeToString(i + 1, i + 3).toIntOrNull(16)?.toByte() ?: return null
                    i += 3
                } else {
                    decoded[length++] = bytes[i++]
                }
            }
            return decoded.decodeToString(0, length)
        }
    }
}
