package com.dan.videostab

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class TransformTest {
    @Test
    fun projectiveCorrectionPreservesTargetPath() {
        val camera = doubleArrayOf(1.0, 0.008, 3.0, -0.004, 1.0, -2.0, 0.00006, -0.00004, 1.0)
        val target = Transform.pose(10.0, 5.0, 0.02, 512, 384)
        val correction = Transform.multiply(target, Transform.inverse(camera))
        val combined = Transform.multiply(correction, camera)
        for (i in target.indices) assertEquals(target[i], combined[i], 1e-9)
        assertTrue(abs(correction[6]) > 1e-6)
    }

    @Test
    fun projectiveCropCoversOutput() {
        val correction = doubleArrayOf(1.0, 0.008, 3.0, -0.004, 1.0, -2.0, 0.00006, -0.00004, 1.0)
        val crop = Transform.crop(listOf(correction), 512, 384)
        assertTrue(crop > 0.0)
        val zoom = 1.0 + crop
        val zoomMatrix = doubleArrayOf(zoom, 0.0, 256 * (1 - zoom), 0.0, zoom, 192 * (1 - zoom), 0.0, 0.0, 1.0)
        val inverse = Transform.inverse(Transform.multiply(zoomMatrix, correction))
        for ((x, y) in listOf(0.0 to 0.0, 511.0 to 0.0, 511.0 to 383.0, 0.0 to 383.0)) {
            val point = Transform.map(inverse, x, y)
            assertTrue(point.first in 0.0..511.0 && point.second in 0.0..383.0)
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsHomographyCrossingHorizon() {
        Transform.validate(doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, -0.01, 0.0, 1.0), 512, 384, false, 1)
    }

    @Test
    fun distributeSingleFrameIsFinite() {
        assertEquals(listOf(0.0), listOf(0.0).distribute())
    }

    @Test
    fun motionMethodChangeRequiresReanalysisRatherThanFpsOnly() {
        val original = OutputParams()
        original.set(OutputParams.KEY_FPS, 30)
        original.set(OutputParams.KEY_MOTION_METHOD, MotionMethod.PHASE.ordinal)
        val changed = OutputParams()
        changed.set(OutputParams.KEY_FPS, 24)
        changed.set(OutputParams.KEY_MOTION_METHOD, MotionMethod.PHASE.ordinal)
        assertEquals(OutputParams.COMPARE_CHANGED_ONLY_FPS, changed.compareWith(original))
        changed.set(OutputParams.KEY_MOTION_METHOD, MotionMethod.HOMOGRAPHY.ordinal)
        assertEquals(OutputParams.COMPARE_CHANGED, changed.compareWith(original))
    }
}
