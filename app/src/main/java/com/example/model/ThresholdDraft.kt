package com.example.model

/**
 * Threshold being edited on the room phone. It follows the value in service (possibly changed remotely by a
 * monitor) until the user moves the slider, and only a user edit is written back on save, so saving the room
 * name never overwrites a threshold a monitor has just applied.
 */
data class ThresholdDraft(val value: Int, val edited: Boolean = false) {
    fun live(current: Int) = if (edited) this else copy(value = current)
    fun edit(next: Int) = ThresholdDraft(next.coerceIn(MIN, MAX), true)
    /** Value to persist, or null to keep the value in service. */
    val toSave: Int? get() = if (edited) value else null
    fun saved(current: Int) = ThresholdDraft(toSave ?: current, false)
    companion object { const val MIN = 35; const val MAX = 85 }
}
