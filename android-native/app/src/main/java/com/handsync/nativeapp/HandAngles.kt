package com.handsync.nativeapp

import com.google.mediapipe.tasks.components.containers.NormalizedLandmark
import kotlin.math.acos
import kotlin.math.hypot
import kotlin.math.roundToInt

object HandAngles {
    private val joints = listOf(
        intArrayOf(1, 2, 4),
        intArrayOf(5, 6, 8),
        intArrayOf(9, 10, 12),
        intArrayOf(13, 14, 16),
        intArrayOf(17, 18, 20)
    )

    fun curls(landmarks: List<NormalizedLandmark>): List<Int> {
        if (landmarks.size < 21) return listOf(0, 0, 0, 0, 0)
        return joints.map { (a, b, c) ->
            ((150.0 - angle(landmarks[a], landmarks[b], landmarks[c])) * 1.55)
                .roundToInt()
                .coerceIn(0, 180)
        }
    }

    private fun angle(
        a: NormalizedLandmark,
        b: NormalizedLandmark,
        c: NormalizedLandmark
    ): Double {
        val ux = a.x() - b.x()
        val uy = a.y() - b.y()
        val uz = a.z() - b.z()
        val vx = c.x() - b.x()
        val vy = c.y() - b.y()
        val vz = c.z() - b.z()
        val dot = ux * vx + uy * vy + uz * vz
        val normU = hypot(hypot(ux.toDouble(), uy.toDouble()), uz.toDouble())
        val normV = hypot(hypot(vx.toDouble(), vy.toDouble()), vz.toDouble())
        if (normU == 0.0 || normV == 0.0) return 150.0
        val cosine = (dot / (normU * normV)).coerceIn(-1.0, 1.0)
        return Math.toDegrees(acos(cosine))
    }
}
