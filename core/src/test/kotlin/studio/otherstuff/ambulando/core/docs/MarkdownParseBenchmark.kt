package studio.otherstuff.ambulando.core.docs

import org.junit.Test

/**
 * Parser benchmark (JVM, not a device frame measurement): the cost of turning one chat message body into render blocks,
 * for the message shapes the device scroll probe uses. Printed as `BENCH` lines.
 */
class MarkdownParseBenchmark {
    private val bodies = listOf(
        "## Release note 1\nThis update covers **sync**, _drafts_ and `pending sends`. See [the plan](https://example.com/1).\n- keep reading position\n- keep reactions\n- [x] verified offline",
        "> Quoted context 2 from the earlier discussion.\n\nReply with a table:\n\n| Area | State |\n| --- | --- |\n| Chat | ok |\n| Docs | review |",
        "```kotlin\nfun probe3(x: Int) = x * 3\nval list = listOf(1, 2, 3)\n```\nFollowing the code, a paragraph with **bold** text and a [link](https://example.com).",
        "Plain reply 4 with a longer sentence that wraps over two or three lines on a phone so the layout is realistic for a busy thread.",
        "Long document-style message\n\n" + (1..40).joinToString("\n") { "- item $it with **bold** and `code` and a [link](https://example.com/$it)" },
    )

    @Test fun parseCostPerMessage() {
        repeat(2_000) { for (b in bodies) MarkdownBlocks.parse(b) } // JIT warm-up
        for ((i, body) in bodies.withIndex()) {
            val rounds = 5_000
            val began = System.nanoTime()
            repeat(rounds) { MarkdownBlocks.parse(body) }
            val micros = (System.nanoTime() - began) / 1e3 / rounds
            println("BENCH markdownParse shape=$i chars=${body.length} usPerParse=${"%.1f".format(micros)}")
        }
    }
}
