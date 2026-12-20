package com.dan.videostab

import androidx.test.ext.junit.runners.AndroidJUnit4
import android.net.Uri
import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.opencv.core.*
import org.opencv.imgproc.Imgproc
import java.util.Random
import kotlin.math.hypot

@RunWith(AndroidJUnit4::class)
class MotionEstimatorTest {
    companion object {
        @BeforeClass @JvmStatic fun loadOpenCv() {
            System.loadLibrary("opencv_java4")
        }
    }

    @Test
    fun estimatesAllFourMethodsAndMaskedPhase() {
        val image = Mat(384, 512, CvType.CV_8UC1)
        val pixels = ByteArray(384 * 512)
        Random(12345).nextBytes(pixels)
        image.put(0, 0, pixels)
        Imgproc.GaussianBlur(image, image, Size(3.0, 3.0), 0.6)
        val translation = doubleArrayOf(1.0, 0.0, 32.0, 0.0, 1.0, -18.0, 0.0, 0.0, 1.0)
        val similarity = doubleArrayOf(1.002, -0.015, 4.0, 0.015, 1.002, -3.0, 0.0, 0.0, 1.0)
        val perspective = doubleArrayOf(1.0, 0.008, 3.0, -0.004, 1.0, -2.0, 0.00006, -0.00004, 1.0)
        val mask = Mat.zeros(image.size(), CvType.CV_8UC1)
        val noMask = Mat()
        val region = mask.submat(Rect(80, 60, 350, 260))
        region.setTo(Scalar(255.0))
        region.release()
        try {
            checkMotion(image, translation, MotionMethod.PHASE, 1.0, mask)
            checkMotion(image, translation, MotionMethod.PHASE_SIMILARITY, 1.0, noMask)
            checkMotion(image, translation, MotionMethod.PHASE_SIMILARITY, 1.0, mask)
            checkMotion(image, similarity, MotionMethod.SIMILARITY, 1.0, noMask)
            checkMotion(image, perspective, MotionMethod.HOMOGRAPHY, 1.5, noMask)
        } finally {
            mask.release()
            noMask.release()
            image.release()
        }
    }

    private fun checkMotion(image: Mat, expected: DoubleArray, method: MotionMethod, tolerance: Double, mask: Mat) {
        val matrix = Mat(3, 3, CvType.CV_64F)
        val moved = Mat()
        try {
            matrix.put(0, 0, *expected)
            Imgproc.warpPerspective(image, moved, matrix, image.size())
            val actual = MotionEstimator.estimate(image, moved, mask, 1, method)
            for ((x, y) in listOf(100.0 to 80.0, 400.0 to 80.0, 400.0 to 300.0, 100.0 to 300.0)) {
                val a = Transform.map(actual, x, y)
                val b = Transform.map(expected, x, y)
                assertTrue("$method: $a != $b", hypot(a.first - b.first, a.second - b.second) < tolerance)
            }
        } finally {
            matrix.release()
            moved.release()
        }
    }

    @Test
    fun rejectsFeaturelessPhase() {
        val blank = Mat.zeros(384, 512, CvType.CV_8UC1)
        val mask = Mat()
        try {
            try {
                MotionEstimator.estimate(blank, blank, mask, 1, MotionMethod.PHASE)
                fail("Featureless frames must be rejected")
            } catch (expected: IllegalStateException) {
                assertTrue(expected.message!!.contains("phase correlation"))
            }
        } finally {
            blank.release()
            mask.release()
        }
    }

    @Test
    fun rejectsExcessivePhaseShift() {
        val image = Mat(384, 512, CvType.CV_8UC1)
        val pixels = ByteArray(384 * 512)
        Random(12345).nextBytes(pixels)
        image.put(0, 0, pixels)
        val moved = Mat()
        val matrix = Mat(3, 3, CvType.CV_64F)
        val mask = Mat()
        try {
            matrix.put(0, 0, 1.0, 0.0, 140.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)
            Imgproc.warpPerspective(image, moved, matrix, image.size())
            try {
                MotionEstimator.estimate(image, moved, mask, 1, MotionMethod.PHASE)
                fail("Excessive phase shifts must be rejected")
            } catch (expected: IllegalStateException) {
                assertTrue(expected.message!!.contains("25%"))
            }
        } finally {
            image.release()
            moved.release()
            matrix.release()
            mask.release()
        }
    }

    @Test
    fun firstFrameSurvivesInputFrameRelease() {
        val input = object : FramesInput() {
            override val fps = 30
            override val name = "test"
            override val width = 2
            override val height = 2
            override val imageUris: List<Uri>? = null
            override val videoUri: Uri? = null
            override val size = 1
            override fun forEachFrame(callback: (Int, Int, Mat) -> Boolean) {
                val frame = Mat.ones(2, 2, CvType.CV_8UC1)
                try {
                    callback(0, 1, frame)
                } finally {
                    frame.release()
                }
            }
        }
        val first = input.firstFrame()
        try {
            assertEquals(1.0, first.get(0, 0)[0], 0.0)
        } finally {
            first.release()
        }
    }
}
