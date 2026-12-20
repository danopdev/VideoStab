package com.dan.videostab

import org.opencv.calib3d.Calib3d
import org.opencv.core.*
import org.opencv.imgproc.Imgproc
import org.opencv.video.Video
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

enum class MotionMethod {
    SIMILARITY, HOMOGRAPHY, PHASE_SIMILARITY, PHASE
}

object MotionEstimator {
    fun estimate(previous: Mat, current: Mat, mask: Mat, frameIndex: Int, method: MotionMethod): DoubleArray {
        fun fail(message: String): Nothing = throw IllegalStateException("Frame $frameIndex: $message")

        fun phaseShift(): Point {
            val before = Mat()
            val after = Mat()
            val window = Mat()
            val inverseMask = Mat()
            try {
                previous.convertTo(before, CvType.CV_32F)
                current.convertTo(after, CvType.CV_32F)
                Core.subtract(before, Core.mean(before, mask), before)
                Core.subtract(after, Core.mean(after, mask), after)
                if (!mask.empty()) {
                    Core.compare(mask, Scalar(0.0), inverseMask, Core.CMP_EQ)
                    before.setTo(Scalar(0.0), inverseMask)
                    after.setTo(Scalar(0.0), inverseMask)
                }
                Imgproc.createHanningWindow(window, previous.size(), CvType.CV_32F)
                val response = DoubleArray(1)
                val shift = Imgproc.phaseCorrelate(before, after, window, response)
                if (!shift.x.isFinite() || !shift.y.isFinite() || !response[0].isFinite() ||
                    response[0] < 0.1 || abs(shift.x) > previous.cols() / 4.0 ||
                    abs(shift.y) > previous.rows() / 4.0) {
                    fail("unreliable phase correlation or shift exceeds 25% of frame size")
                }
                return shift
            } finally {
                before.release()
                after.release()
                window.release()
                inverseMask.release()
            }
        }

        if (method == MotionMethod.PHASE) {
            val shift = phaseShift()
            return doubleArrayOf(1.0, 0.0, shift.x, 0.0, 1.0, shift.y, 0.0, 0.0, 1.0)
        }

        val corners = MatOfPoint()
        val previousPoints = MatOfPoint2f()
        val currentPoints = MatOfPoint2f()
        val returnedPoints = MatOfPoint2f()
        val forwardStatus = MatOfByte()
        val backwardStatus = MatOfByte()
        val forwardErrors = MatOfFloat()
        val backwardErrors = MatOfFloat()
        val trackedPrevious = MatOfPoint2f()
        val trackedCurrent = MatOfPoint2f()
        val inliers = Mat()
        try {
            Imgproc.goodFeaturesToTrack(previous, corners, 400, 0.01, 10.0, mask, 5, false, 0.04)
            if (corners.total() < 12) fail("too few image features to estimate motion")
            previousPoints.fromList(corners.toList())
            val criteria = TermCriteria(TermCriteria.COUNT or TermCriteria.EPS, 20, 0.01)
            Imgproc.cornerSubPix(previous, previousPoints, Size(5.0, 5.0), Size(-1.0, -1.0), criteria)
            val original = previousPoints.toList()
            val flags = if (method == MotionMethod.PHASE_SIMILARITY) {
                val shift = phaseShift()
                currentPoints.fromList(original.map { Point(it.x + shift.x, it.y + shift.y) })
                returnedPoints.fromList(original)
                Video.OPTFLOW_USE_INITIAL_FLOW
            } else 0
            val window = Size(25.0, 25.0)
            Video.calcOpticalFlowPyrLK(previous, current, previousPoints, currentPoints, forwardStatus, forwardErrors, window, 3, criteria, flags, 1e-4)
            Video.calcOpticalFlowPyrLK(current, previous, currentPoints, returnedPoints, backwardStatus, backwardErrors, window, 3, criteria, flags, 1e-4)
            val moved = currentPoints.toList()
            val returned = returnedPoints.toList()
            val forward = forwardStatus.toArray()
            val backward = backwardStatus.toArray()
            val from = mutableListOf<Point>()
            val to = mutableListOf<Point>()
            for (i in original.indices) {
                val point = moved[i]
                if (forward[i].toInt() == 0 || backward[i].toInt() == 0 ||
                    !point.x.isFinite() || !point.y.isFinite() ||
                    !returned[i].x.isFinite() || !returned[i].y.isFinite() ||
                    hypot(original[i].x - returned[i].x, original[i].y - returned[i].y) > 1.5 ||
                    point.x < 1 || point.y < 1 || point.x >= current.cols() - 1 ||
                    point.y >= current.rows() - 1 ||
                    (!mask.empty() && mask.get(kotlin.math.round(point.y).toInt(), kotlin.math.round(point.x).toInt())[0] == 0.0)) continue
                from.add(original[i])
                to.add(point)
            }
            if (from.size < 12) fail("too few consistent optical-flow tracks")
            trackedPrevious.fromList(from)
            trackedCurrent.fromList(to)
            val estimated = if (method == MotionMethod.HOMOGRAPHY) {
                Calib3d.findHomography(trackedPrevious, trackedCurrent, Calib3d.RANSAC, 2.5, inliers, 2000, 0.99)
            } else {
                Calib3d.estimateAffinePartial2D(trackedPrevious, trackedCurrent, inliers, Calib3d.RANSAC, 2.5, 2000, 0.99, 5)
            }
            try {
                if (estimated.empty()) fail("OpenCV could not estimate motion")
                val count = Core.countNonZero(inliers)
                if (count < 10 || count.toDouble() / from.size < 0.35) fail("motion estimate rejected ($count RANSAC inliers)")
                val result = Transform.identity()
                for (row in 0 until estimated.rows()) {
                    for (col in 0 until 3) result[row * 3 + col] = estimated.get(row, col)[0]
                }
                if (method == MotionMethod.HOMOGRAPHY) {
                    Transform.validate(result, previous.cols(), previous.rows(), false, frameIndex)
                } else {
                    val scale = hypot(result[0], result[3])
                    val center = Transform.map(result, previous.cols() / 2.0, previous.rows() / 2.0)
                    if (!scale.isFinite() || scale < 0.5 || scale > 2.0 ||
                        !atan2(result[3], result[0]).isFinite() ||
                        !center.first.isFinite() || !center.second.isFinite() ||
                        hypot(center.first - previous.cols() / 2.0, center.second - previous.rows() / 2.0) > 0.5 * hypot(previous.cols().toDouble(), previous.rows().toDouble())) {
                        fail("implausible motion estimate")
                    }
                }
                return result
            } finally {
                estimated.release()
            }
        } finally {
            listOf(corners, previousPoints, currentPoints, returnedPoints, forwardStatus, backwardStatus,
                forwardErrors, backwardErrors, trackedPrevious, trackedCurrent, inliers).forEach { it.release() }
        }
    }
}
