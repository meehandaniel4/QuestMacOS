package dev.questmac.core

/**
 * Decides which layer shows one monitor while a new video replaces the old one. The old picture
 * stays until the new one is really on screen, so a resize never flashes black.
 */
class SwapState {
    /** The layer on screen. */
    var shown: Int? = null; private set
    /** The layer being prepared behind it. */
    var coming: Int? = null; private set
    private var wait = -1

    /** Prepares [layer] to take over. Returns an unfinished layer that is no longer needed. */
    fun open(layer: Int): Int? = dropComing().also { coming = layer }

    /** The shown layer takes the new video itself. Returns an unfinished layer that is no longer needed. */
    fun reuse(): Int? = dropComing()

    /** The first picture of [layer] left the decoder. The compositor needs a moment more to have it. */
    fun firstFrame(layer: Int) { if (layer == coming && wait < 0) wait = SETTLE }

    /** Call once per frame. True when the prepared layer took over; [replaced] is then the old one. */
    fun poll(replaced: (Int?) -> Unit = {}): Boolean {
        if (wait < 0 || wait-- > 1) return false
        wait = -1
        val old = shown
        shown = coming
        coming = null
        replaced(old)
        return true
    }

    /** [layer] can't show anything. Returns true if it was only being prepared and must go; a shown one stays. */
    fun failed(layer: Int): Boolean = (layer == coming).also { if (it) dropComing() }

    /** Forgets everything and returns the layers to remove. */
    fun close(): List<Int> = listOfNotNull(dropComing(), shown).also { shown = null }

    private fun dropComing(): Int? = coming.also { coming = null; wait = -1 }

    private companion object { const val SETTLE = 2 }
}
