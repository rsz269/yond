package app.yond.net

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Where to pair and the one-time code to do it with. */
class PairingLink(val server: HttpUrl, val code: String) {
    companion object {
        private val APP_LINK = Regex("^t3code(-[a-z]+)?://pair/?\\?", RegexOption.IGNORE_CASE)

        /**
         * Reads what `t3 pair` prints:
         *  - the pairing URL, `http://host:3773/pair#token=CODE`
         *  - the app link, `t3code://pair?pairingUrl=<pairing URL>`
         *  - a hosted link, `https://app.example/pair?host=<server>#token=CODE`
         */
        fun parse(text: String): PairingLink? {
            var link = text.trim()
            APP_LINK.find(link)?.let { scheme ->
                link = params(link.substring(scheme.value.length))?.queryParameter("pairingUrl")?.trim() ?: return null
            }
            val url = link.toHttpUrlOrNull() ?: return null
            val code = url.encodedFragment?.let(::params)?.queryParameter("token")?.trim()?.ifEmpty { null }
                ?: url.queryParameter("token")?.trim()?.ifEmpty { null }
                ?: return null
            val host = url.queryParameter("host")?.trim()?.ifEmpty { null }
            val server = when {
                host == null -> url
                "://" in host -> host.toHttpUrlOrNull()
                else -> "https://$host".toHttpUrlOrNull()
            } ?: return null
            return PairingLink(root(server), code)
        }

        private fun params(query: String): HttpUrl? = "http://x/?$query".toHttpUrlOrNull()

        /** Keeps only scheme, host and port. */
        private fun root(url: HttpUrl): HttpUrl =
            HttpUrl.Builder().scheme(url.scheme).host(url.host).port(url.port).build()
    }
}
