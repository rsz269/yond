package app.yond.core

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

class DiffTest {
    private val signs = mapOf(Diff.Kind.SAME to " ", Diff.Kind.REMOVED to "-", Diff.Kind.ADDED to "+")
    private fun show(diff: Diff, context: Int = 2) =
        diff.hunks(context).joinToString("|") { hunk -> hunk.joinToString(",") { "${it.number}${signs[it.kind]}${it.text}" } }
    private fun lines(vararg lines: Any) = lines.joinToString("") { "$it\n" }

    @Test fun parts() {
        val diff = Diff("", listOf(Diff.Part("a\nb\nc", "a\nx\nc", 10, 10), Diff.Part("d", "d\ne", 50, 50), Diff.Part("f\ng", "g", 90, 91)))
        assertEquals("10 a,11-b,11+x,12 c|50 d,51+e|90-f,91 g", show(diff))
        assertEquals(2 to 2, diff.added to diff.removed)
    }

    @Test fun hunks() {
        val old = (1..20).toList()
        val new = old.map { if (it == 3) "x" else "$it" }.filter { it != "15" }
        assertEquals("1 1,2 2,3-3,3+x,4 4,5 5|13 13,14 14,15-15,15 16,16 17", show(Diff("", lines(*old.toTypedArray()), lines(*new.toTypedArray()))))
    }

    @Test fun closeChangesAreTogether() {
        assertEquals("1-a,1+x,2 b,3 c,4-d,4+y", show(Diff("", lines("a", "b", "c", "d"), lines("x", "b", "c", "y")), 1))
        assertEquals("1-a,1+x,2 b|4 d,5-e,5+y", show(Diff("", lines("a", "b", "c", "d", "e"), lines("x", "b", "c", "d", "y")), 1))
    }

    @Test fun edges() {
        assertEquals("", show(Diff("", "a\n", "a\n")))
        assertEquals("1+a,2+b", show(Diff("", null, "a\nb\n")))
        assertEquals("1-a", show(Diff("", "a\n", "")))
        assertEquals(1 to 0, Diff("", "a\na\n", "a\na\na\n").let { it.added to it.removed })
        assertEquals(0 to 1, Diff("", "a\na\n", "a\n").let { it.added to it.removed })
    }

    /** Against the textbook method, which is slow but simple. */
    @Test fun fewestChangesAndNothingLost() {
        val random = Random(1)
        repeat(3000) {
            val old = List(random.nextInt(12)) { "abcd"[random.nextInt(4)].toString() }
            val new = List(random.nextInt(12)) { "abcd"[random.nextInt(4)].toString() }
            val diff = Diff("", lines(*old.toTypedArray()), lines(*new.toTypedArray()))
            val all = diff.hunks(100).flatten().ifEmpty { new.mapIndexed { i, text -> Diff.Line(Diff.Kind.SAME, i + 1, text) } }
            assertEquals(new, all.filter { it.kind != Diff.Kind.REMOVED }.map { it.text })
            assertEquals(old, all.filter { it.kind != Diff.Kind.ADDED }.map { it.text })
            all.filter { it.kind != Diff.Kind.REMOVED }.forEachIndexed { i, line -> assertEquals(i + 1, line.number) }
            val common = Array(old.size + 1) { IntArray(new.size + 1) }
            for (a in old.indices) for (b in new.indices) common[a + 1][b + 1] = if (old[a] == new[b]) common[a][b] + 1 else maxOf(common[a][b + 1], common[a + 1][b])
            assertEquals(old.size + new.size - 2 * common[old.size][new.size], diff.added + diff.removed, "$old $new")
        }
    }

    @Test fun aRewrittenBigFileIsQuick() {
        val start = TimeSource.Monotonic.markNow()
        val diff = Diff("", (1..20_000).joinToString("\n") { "old $it" }, (1..20_000).joinToString("\n") { "new $it" })
        assertEquals(20_000 to 20_000, diff.added to diff.removed)
        assertTrue(start.elapsedNow() < 5.seconds)
    }
}
