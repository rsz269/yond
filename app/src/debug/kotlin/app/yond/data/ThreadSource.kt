package app.yond.data

/** Made-up conversations, so the screens can be worked on before the T3 server connection exists. */
object ThreadSource {
    private const val MINUTE = 60_000L
    private val start = System.currentTimeMillis()

    private val threads = listOf(
        ThreadSummary("1", "Sample: fix the flaky login test", "webshop", "claude", "fix/login-test", ThreadStatus.RUNNING, start - MINUTE),
        ThreadSummary("2", "Sample: add CSV export", "reports", "codex", "csv-export", ThreadStatus.NEEDS_APPROVAL, start - 12 * MINUTE),
        ThreadSummary("3", "Sample: which cache library fits here?", "webshop", "claude", null, ThreadStatus.NEEDS_INPUT, start - 95 * MINUTE),
        ThreadSummary("4", "Sample: upgrade the database driver", "backend", "cursor", "main", ThreadStatus.FAILED, start - 26 * 60 * MINUTE),
        ThreadSummary("5", "Sample: a new conversation with no messages", "backend", "claude", null, ThreadStatus.IDLE, start - 72 * 60 * MINUTE),
    )

    fun threads(): List<ThreadSummary> = threads

    fun messages(threadId: String): List<Message> =
        if (threadId == "5") emptyList()
        else List(40) { i ->
            if (i % 2 == 0) Message("$threadId-$i", Role.USER, "Sample request ${i / 2 + 1}")
            else Message("$threadId-$i", Role.ASSISTANT, "Sample response ${i / 2 + 1}. " + "Some longer text that wraps over several lines. ".repeat(i % 7 + 1).trim())
        }
}
