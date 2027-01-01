package app.yond.data

// Names follow T3's own: a conversation is a "thread", and it belongs to a project.

enum class ThreadStatus { IDLE, RUNNING, NEEDS_APPROVAL, NEEDS_INPUT, FAILED }

data class ThreadSummary(
    val id: String,
    val title: String,
    val projectName: String,
    val provider: String,
    val branch: String?,
    val status: ThreadStatus,
    val updatedAt: Long, // epoch milliseconds
)

enum class Role { USER, ASSISTANT }

data class Message(
    val id: String,
    val role: Role,
    val text: String,
)
