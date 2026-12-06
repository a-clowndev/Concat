// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.ai.jobs

/** Main-thread ownership token, separate from the process-wide analysis state.
 * Invalid/late starts cannot adopt a new lease or replace a live service owner. */
internal class AnalysisLeaseGuard {
    var owner: String? = null
        private set
    fun accept(requested: String?, current: String?): Boolean {
        if (requested.isNullOrBlank() || requested != current) return false
        owner = requested
        return true
    }
    fun clear(): String? = owner.also { owner = null }
}
