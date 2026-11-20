package com.example.phl.activities.eyetrack

/**
 * The passage shown by the reading test: the first stanza of Kipling's "If—".
 *
 * [LINES] are the lines exactly as they are drawn: the leading four spaces on
 * every other line are the poem's indentation and are kept so the continuation
 * lines sit to the right of the ones they belong to. Trailing whitespace is
 * dropped on purpose: [ReadingTestView] sizes the page from the widest line,
 * and trailing spaces would make a short line look wider than it reads.
 */
object ReadingTestText {

    val LINES: List<String> = listOf(
        "If you can keep your head when all about you",
        "    Are losing theirs and blaming it on you,",
        "If you can trust yourself when all men doubt you,",
        "    But make allowance for their doubting too;",
        "If you can wait and not be tired by waiting,",
        "    Or being lied about, don’t deal in lies,",
        "Or being hated, don’t give way to hating,",
        "    And yet don’t look too good, nor talk too wise:"
    )
}
