// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ai.jobs

fun main() {
    val old = AnalysisLeaseGuard()
    check(old.accept("old", "old"))
    // A rapid handoff in the application must not transfer service ownership.
    check(!old.accept("old", "next"))
    check(old.clear() == "old")
    check(old.clear() == null)
    check(!old.accept("old", "next"))
    val next = AnalysisLeaseGuard()
    check(next.accept("next", "next"))
    check(!next.accept("old", "next"))
    check(next.owner == "next")
    check(!next.accept(null, "next"))
    check(next.clear() == "next")
    check(!next.accept("next", null))
    println("PASS foreground lease: stale start, rapid handoff, stale destroy")
}
