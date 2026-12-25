package se.spacify.app.roaming.overlay

/** Size and position rules for the floating camera view. All values are in pixels. */
object PipGeometry {
    /** The camera delivers 4:3 images. */
    private const val LONG_SIDE = 4
    private const val SHORT_SIDE = 3

    /**
     * Width and height of the view on a [screenWidth] x [screenHeight] screen, following the
     * orientation of the screen because the camera image turns with it. The long side is [longSide],
     * or half of the shortest screen side if that is smaller.
     */
    fun size(longSide: Int, screenWidth: Int, screenHeight: Int): Pair<Int, Int> {
        val long = minOf(longSide, minOf(screenWidth, screenHeight) / 2)
        val short = long * SHORT_SIDE / LONG_SIDE
        return if (screenWidth > screenHeight) long to short else short to long
    }

    /** Keeps a view of [size] starting at [position] completely on a screen of [screen] pixels. */
    fun clamp(position: Int, size: Int, screen: Int): Int = position.coerceIn(0, maxOf(0, screen - size))
}
