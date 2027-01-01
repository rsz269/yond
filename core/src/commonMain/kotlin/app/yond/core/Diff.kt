package app.yond.core

/** A file, before and after, or only those [parts] of it where it has changed. */
class Diff(val path: String, val parts: List<Part>) {
    constructor(path: String, old: String?, new: String) : this(path, listOf(Part(old, new)))

    /** Begins at these lines. No [old] text means that the file is new, or that the agent did not say. */
    class Part(val old: String?, val new: String, val oldLine: Int = 1, val newLine: Int = 1) {
        internal val lines: List<Line> by lazy(LazyThreadSafetyMode.NONE) {
            val lines = compare(split(old.orEmpty()), split(new))
            if (oldLine == 1 && newLine == 1) lines
            else lines.map { it.copy(number = it.number - 1 + if (it.kind == Kind.REMOVED) oldLine else newLine) }
        }
    }

    val isNew get() = parts.all { it.old == null }
    enum class Kind { SAME, REMOVED, ADDED }

    /** [number] is the line's in the new file, or in the old one if it was removed. */
    data class Line(val kind: Kind, val number: Int, val text: String)

    val added get() = parts.sumOf { part -> part.lines.count { it.kind == Kind.ADDED } }
    val removed get() = parts.sumOf { part -> part.lines.count { it.kind == Kind.REMOVED } }

    /** The changes, each with up to [context] unchanged lines around it. Those that are close are together. */
    fun hunks(context: Int = 2): List<List<Line>> = parts.flatMap { hunks(it.lines, context) }

    private fun hunks(lines: List<Line>, context: Int): List<List<Line>> {
        val hunks = ArrayList<List<Line>>()
        var i = 0
        while (true) {
            while (i < lines.size && lines[i].kind == Kind.SAME) i++
            if (i == lines.size) return hunks
            val start = maxOf(0, i - context)
            var end = i // after the last change
            while (i < lines.size && i - end <= 2 * context) if (lines[i++].kind != Kind.SAME) end = i
            i = minOf(end + context, lines.size)
            hunks += lines.subList(start, i)
        }
    }

    private companion object {
        /** With more changed lines than this, looking for what stayed between them costs more than it tells. */
        const val MAX_CHANGES = 1000

        fun split(text: String) = if (text.isEmpty()) emptyList() else text.removeSuffix("\n").split("\n")

        fun compare(old: List<String>, new: List<String>): List<Line> {
            val shorter = minOf(old.size, new.size)
            var head = 0
            while (head < shorter && old[head] == new[head]) head++
            var tail = 0
            while (tail < shorter - head && old[old.lastIndex - tail] == new[new.lastIndex - tail]) tail++
            val lines = ArrayList<Line>(new.size + 16)
            for (i in 0 until head) lines += Line(Kind.SAME, i + 1, new[i])
            val kept = common(old.subList(head, old.size - tail), new.subList(head, new.size - tail))
            var a = head
            var b = head
            fun change(untilA: Int, untilB: Int) {
                while (a < untilA) lines += Line(Kind.REMOVED, a + 1, old[a++])
                while (b < untilB) lines += Line(Kind.ADDED, b + 1, new[b++])
            }
            for ((keptA, keptB) in kept) {
                change(head + keptA, head + keptB)
                lines += Line(Kind.SAME, b + 1, new[b])
                a++
                b++
            }
            change(old.size - tail, new.size - tail)
            while (b < new.size) lines += Line(Kind.SAME, b + 1, new[b++])
            return lines
        }

        /** The pairs of lines that stay, by Myers' algorithm: the fewest changes. None if there are very many. */
        fun common(old: List<String>, new: List<String>): List<Pair<Int, Int>> {
            if (old.isEmpty() || new.isEmpty()) return emptyList()
            val max = minOf(old.size + new.size, MAX_CHANGES)
            val reach = IntArray(2 * max + 2) // how far in `old` each diagonal gets
            val history = ArrayList<IntArray>() // what it was before each round, for its diagonals only
            for (changes in 0..max) {
                history += reach.copyOfRange(max - changes, max + changes + 1)
                for (k in -changes..changes step 2) {
                    var a = if (k == -changes || (k != changes && reach[max + k - 1] < reach[max + k + 1])) reach[max + k + 1] else reach[max + k - 1] + 1
                    while (a < old.size && a - k < new.size && old[a] == new[a - k]) a++
                    reach[max + k] = a
                    if (a >= old.size && a - k >= new.size) return trace(old.size, new.size, history)
                }
            }
            return emptyList()
        }

        fun trace(oldSize: Int, newSize: Int, history: List<IntArray>): List<Pair<Int, Int>> {
            val pairs = ArrayList<Pair<Int, Int>>()
            var a = oldSize
            var b = newSize
            for (changes in history.lastIndex downTo 1) {
                val before = history[changes]
                fun reached(k: Int) = before[k + changes]
                val k = a - b
                val down = k == -changes || (k != changes && reached(k - 1) < reached(k + 1))
                val fromK = if (down) k + 1 else k - 1
                val fromA = reached(fromK)
                val startA = if (down) fromA else fromA + 1 // where the common lines begin
                while (a > startA) pairs += --a to --b
                a = fromA
                b = fromA - fromK
            }
            while (a > 0 && b > 0) pairs += --a to --b
            return pairs.asReversed()
        }
    }
}
