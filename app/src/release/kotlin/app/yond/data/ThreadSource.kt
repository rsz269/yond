package app.yond.data

/** Empty until the T3 server connection exists. The debug build has sample data instead. */
object ThreadSource {
    fun threads(): List<ThreadSummary> = emptyList()
    fun messages(@Suppress("UNUSED_PARAMETER") threadId: String): List<Message> = emptyList()
}
