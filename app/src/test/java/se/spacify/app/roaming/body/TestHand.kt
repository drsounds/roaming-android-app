package se.spacify.app.roaming.body

/**
 * What the hand model finds for an open left hand, fingers up, in the unmirrored left_hands.jpg of
 * MediaPipe's test data (Apache License 2.0), and that hand changed for the tests.
 */
object TestHand {
    const val WIDTH = 720
    const val HEIGHT = 382

    private val IMAGE = points(
        0.174f, 0.931f, 0.000f, 0.277f, 0.872f, -0.021f, 0.354f, 0.768f, -0.032f, 0.407f, 0.630f, -0.035f,
        0.451f, 0.536f, -0.039f, 0.300f, 0.568f, -0.052f, 0.337f, 0.367f, -0.064f, 0.351f, 0.239f, -0.073f,
        0.362f, 0.131f, -0.082f, 0.240f, 0.547f, -0.047f, 0.249f, 0.316f, -0.076f, 0.254f, 0.172f, -0.102f,
        0.255f, 0.064f, -0.123f, 0.186f, 0.560f, -0.037f, 0.178f, 0.352f, -0.064f, 0.176f, 0.223f, -0.085f,
        0.171f, 0.127f, -0.098f, 0.139f, 0.590f, -0.027f, 0.121f, 0.426f, -0.048f, 0.109f, 0.330f, -0.058f,
        0.103f, 0.241f, -0.063f
    )
    private val WORLD = points(
        -0.014f, 0.043f, 0.031f, 0.005f, 0.023f, 0.026f, 0.021f, 0.011f, 0.021f, 0.033f, 0.007f, 0.018f,
        0.050f, -0.006f, 0.005f, -0.001f, -0.012f, -0.000f, 0.007f, -0.011f, -0.002f, 0.016f, -0.030f,
        0.004f, 0.023f, -0.051f, 0.006f, -0.002f, -0.002f, -0.001f, -0.003f, -0.011f, -0.001f, -0.003f,
        -0.042f, 0.004f, 0.004f, -0.068f, 0.016f, 0.001f, 0.005f, -0.001f, -0.008f, -0.003f, 0.002f,
        -0.014f, -0.029f, 0.008f, -0.011f, -0.052f, 0.011f, -0.007f, 0.013f, 0.008f, -0.016f, 0.001f,
        0.008f, -0.023f, -0.020f, 0.011f, -0.026f, -0.038f, 0.012f
    )

    private fun points(vararg v: Float) = v.toList().chunked(3) { (x, y, z) -> Vec3(x, y, z) }

    /** [dx] and [dy] move the hand in the picture; [folded] fingers have their tip back at the knuckle. */
    fun make(dx: Float = 0f, dy: Float = 0f, isLeft: Boolean = true, folded: Set<Finger> = emptySet()): DetectedHand {
        fun fold(p: List<Vec3>) = p.toMutableList().also { q ->
            for (finger in folded) {
                val knuckle = 1 + finger.ordinal * 4
                q[knuckle + 3] = q[knuckle]
            }
        }
        return DetectedHand(isLeft, fold(IMAGE).map { Vec3(it.x + dx, it.y + dy, it.z) }, fold(WORLD))
    }
}
