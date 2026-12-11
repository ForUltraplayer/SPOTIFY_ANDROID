// @file AudioScan.kt
// @brief Immutable snapshot models for asynchronous manual audio source scans on the PC runner.
package app.myspoti.extensions.pc

import app.myspoti.extensions.PlayAttempt

/** Lifecycle state of a manual audio source scan job. */
enum class ScanStatus(val key: String) {
    RUNNING("running"),
    DONE("done"),
    CANCELED("canceled"),
}

/** Per-extension state entry in a manual audio scan snapshot (in priority order). */
data class ScanItem(
    val id: String,
    val name: String,
    val state: String,
    val outcome: String? = null,
    val detail: String? = null,
    val ms: Long = 0L,
    val format: String? = null,
    val chosen: Boolean = false,
)

/** Immutable snapshot of a manual audio source scan job for polling clients. */
data class ScanSnapshot(
    val scanId: String,
    val trackId: String,
    val status: ScanStatus,
    val total: Int,
    val completed: Int,
    val items: List<ScanItem>,
    val found: Boolean = false,
    val audioResult: Runner.AudioResult? = null,
    val attempt: PlayAttempt? = null,
    val reason: String? = null,
    val error: String? = null,
)
