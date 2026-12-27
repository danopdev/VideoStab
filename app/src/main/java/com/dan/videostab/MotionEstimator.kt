package com.dan.videostab

import org.opencv.calib3d.Calib3d
import org.opencv.core.*
import org.opencv.imgproc.Imgproc
import org.opencv.video.Video
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.round

enum class MotionMethod {
    SIMILARITY, HOMOGRAPHY, PHASE_SIMILARITY, PHASE
}

object MotionEstimator {
    private const val MAX_FEATURES = 400
    private val FLOW_CRITERIA = TermCriteria(TermCriteria.COUNT or TermCriteria.EPS, 20, 0.01)
    private val FLOW_WINDOW = Size(25.0, 25.0)
    private val SUBPIX_WINDOW = Size(5.0, 5.0)
    private val SUBPIX_ZERO_ZONE = Size(-1.0, -1.0)
    private val ZERO_SCALAR = Scalar(0.0)

    class AnalysisContext(size: Size, mask: Mat, method: MotionMethod) : AutoCloseable {
        val hanningWindow = Mat()
        val inverseMask = Mat()
        val hasMask = !mask.empty()
        val maskWidth = if (hasMask) mask.cols() else 0
        val maskHeight = if (hasMask) mask.rows() else 0
        val maskBytes: ByteArray?

        init {
            val usesPhase = method == MotionMethod.PHASE || method == MotionMethod.PHASE_SIMILARITY
            if (usesPhase) {
                Imgproc.createHanningWindow(hanningWindow, size, CvType.CV_32F)
                if (hasMask) {
                    Core.compare(mask, ZERO_SCALAR, inverseMask, Core.CMP_EQ)
                }
            }
            maskBytes = if (hasMask && method != MotionMethod.PHASE) {
                val bytes = ByteArray(maskWidth * maskHeight)
                mask.get(0, 0, bytes)
                bytes
            } else {
                null
            }
        }

        override fun close() {
            hanningWindow.release()
            inverseMask.release()
        }
    }

    class Workspace : AutoCloseable {
        val before = Mat()
        val after = Mat()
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

        var cornersBuf = IntArray(MAX_FEATURES * 2)
        var prevBuf = FloatArray(MAX_FEATURES * 2)
        var movedBuf = FloatArray(MAX_FEATURES * 2)
        var returnedBuf = FloatArray(MAX_FEATURES * 2)
        var fwdBuf = ByteArray(MAX_FEATURES)
        var bwdBuf = ByteArray(MAX_FEATURES)
        var trackedPrevBuf = FloatArray(MAX_FEATURES * 2)
        var trackedCurrBuf = FloatArray(MAX_FEATURES * 2)
        val responseBuf = DoubleArray(1)

        override fun close() {
            before.release()
            after.release()
            corners.release()
            previousPoints.release()
            currentPoints.release()
            returnedPoints.release()
            forwardStatus.release()
            backwardStatus.release()
            forwardErrors.release()
            backwardErrors.release()
            trackedPrevious.release()
            trackedCurrent.release()
            inliers.release()
        }
    }

    fun estimate(previous: Mat, current: Mat, mask: Mat, frameIndex: Int, method: MotionMethod): DoubleArray {
        Workspace().use { workspace ->
            return estimate(previous, current, mask, frameIndex, method, null, workspace)
        }
    }

    fun estimate(
        previous: Mat,
        current: Mat,
        mask: Mat,
        frameIndex: Int,
        method: MotionMethod,
        context: AnalysisContext?,
        workspace: Workspace
    ): DoubleArray {
        fun fail(message: String): Nothing = throw IllegalStateException("Frame $frameIndex: $message")

        fun phaseShift(): Point {
            val localWindow: Mat? = if (context == null || context.hanningWindow.empty()) Mat() else null
            val localInverseMask: Mat? = if (context == null && !mask.empty()) Mat() else null
            try {
                val before = workspace.before
                val after = workspace.after
                previous.convertTo(before, CvType.CV_32F)
                current.convertTo(after, CvType.CV_32F)
                Core.subtract(before, Core.mean(before, mask), before)
                Core.subtract(after, Core.mean(after, mask), after)
                if (!mask.empty()) {
                    val inverseMask = localInverseMask ?: context!!.inverseMask
                    if (localInverseMask != null) {
                        Core.compare(mask, ZERO_SCALAR, inverseMask, Core.CMP_EQ)
                    }
                    before.setTo(ZERO_SCALAR, inverseMask)
                    after.setTo(ZERO_SCALAR, inverseMask)
                }
                val window = if (localWindow != null) {
                    Imgproc.createHanningWindow(localWindow, previous.size(), CvType.CV_32F)
                    localWindow
                } else {
                    context!!.hanningWindow
                }
                val response = workspace.responseBuf
                val shift = Imgproc.phaseCorrelate(before, after, window, response)
                if (!shift.x.isFinite() || !shift.y.isFinite() || !response[0].isFinite() ||
                    response[0] < 0.1 || abs(shift.x) > previous.cols() / 4.0 ||
                    abs(shift.y) > previous.rows() / 4.0) {
                    fail("unreliable phase correlation or shift exceeds 25% of frame size")
                }
                return shift
            } finally {
                localWindow?.release()
                localInverseMask?.release()
            }
        }

        if (method == MotionMethod.PHASE) {
            val shift = phaseShift()
            return doubleArrayOf(1.0, 0.0, shift.x, 0.0, 1.0, shift.y, 0.0, 0.0, 1.0)
        }

        val corners = workspace.corners
        val previousPoints = workspace.previousPoints
        val currentPoints = workspace.currentPoints
        val returnedPoints = workspace.returnedPoints
        val forwardStatus = workspace.forwardStatus
        val backwardStatus = workspace.backwardStatus
        val forwardErrors = workspace.forwardErrors
        val backwardErrors = workspace.backwardErrors
        val trackedPrevious = workspace.trackedPrevious
        val trackedCurrent = workspace.trackedCurrent
        val inliers = workspace.inliers

        Imgproc.goodFeaturesToTrack(previous, corners, MAX_FEATURES, 0.01, 10.0, mask, 5, false, 0.04)
        val count = corners.rows()
        if (corners.empty() || count < 12) fail("too few image features to estimate motion")

        val coordLen = count * 2
        if (workspace.cornersBuf.size < coordLen) workspace.cornersBuf = IntArray(coordLen)
        if (workspace.prevBuf.size < coordLen) workspace.prevBuf = FloatArray(coordLen)
        if (workspace.movedBuf.size < coordLen) workspace.movedBuf = FloatArray(coordLen)
        if (workspace.returnedBuf.size < coordLen) workspace.returnedBuf = FloatArray(coordLen)
        if (workspace.fwdBuf.size < count) workspace.fwdBuf = ByteArray(count)
        if (workspace.bwdBuf.size < count) workspace.bwdBuf = ByteArray(count)
        if (workspace.trackedPrevBuf.size < coordLen) workspace.trackedPrevBuf = FloatArray(coordLen)
        if (workspace.trackedCurrBuf.size < coordLen) workspace.trackedCurrBuf = FloatArray(coordLen)

        val cornersBuf = workspace.cornersBuf
        val prevBuf = workspace.prevBuf
        corners.get(0, 0, cornersBuf)
        for (i in 0 until coordLen) {
            prevBuf[i] = cornersBuf[i].toFloat()
        }
        val packedInitialPrev = if (prevBuf.size == coordLen) prevBuf else prevBuf.copyOf(coordLen)
        previousPoints.create(count, 1, CvType.CV_32FC2)
        previousPoints.put(0, 0, packedInitialPrev)

        Imgproc.cornerSubPix(previous, previousPoints, SUBPIX_WINDOW, SUBPIX_ZERO_ZONE, FLOW_CRITERIA)
        previousPoints.get(0, 0, prevBuf)

        val movedBuf = workspace.movedBuf
        val flags = if (method == MotionMethod.PHASE_SIMILARITY) {
            val shift = phaseShift()
            val sx = shift.x.toFloat()
            val sy = shift.y.toFloat()
            var i = 0
            while (i < coordLen) {
                movedBuf[i] = prevBuf[i] + sx
                movedBuf[i + 1] = prevBuf[i + 1] + sy
                i += 2
            }
            val packedMoved = if (movedBuf.size == coordLen) movedBuf else movedBuf.copyOf(coordLen)
            val packedReturned = if (prevBuf.size == coordLen) prevBuf else prevBuf.copyOf(coordLen)
            currentPoints.create(count, 1, CvType.CV_32FC2)
            currentPoints.put(0, 0, packedMoved)
            returnedPoints.create(count, 1, CvType.CV_32FC2)
            returnedPoints.put(0, 0, packedReturned)
            Video.OPTFLOW_USE_INITIAL_FLOW
        } else 0

        Video.calcOpticalFlowPyrLK(previous, current, previousPoints, currentPoints, forwardStatus, forwardErrors, FLOW_WINDOW, 3, FLOW_CRITERIA, flags, 1e-4)
        Video.calcOpticalFlowPyrLK(current, previous, currentPoints, returnedPoints, backwardStatus, backwardErrors, FLOW_WINDOW, 3, FLOW_CRITERIA, flags, 1e-4)

        val returnedBuf = workspace.returnedBuf
        val fwdBuf = workspace.fwdBuf
        val bwdBuf = workspace.bwdBuf
        currentPoints.get(0, 0, movedBuf)
        returnedPoints.get(0, 0, returnedBuf)
        forwardStatus.get(0, 0, fwdBuf)
        backwardStatus.get(0, 0, bwdBuf)

        val maxCols = current.cols() - 1
        val maxRows = current.rows() - 1
        val maskBytes = context?.maskBytes
        val maskWidth = context?.maskWidth ?: 0
        val hasMask = !mask.empty()
        val trackedPrevBuf = workspace.trackedPrevBuf
        val trackedCurrBuf = workspace.trackedCurrBuf
        var kept = 0
        for (i in 0 until count) {
            if (fwdBuf[i].toInt() == 0 || bwdBuf[i].toInt() == 0) continue
            val idx = i * 2
            val ox = prevBuf[idx].toDouble()
            val oy = prevBuf[idx + 1].toDouble()
            val px = movedBuf[idx].toDouble()
            val py = movedBuf[idx + 1].toDouble()
            val rx = returnedBuf[idx].toDouble()
            val ry = returnedBuf[idx + 1].toDouble()
            if (!px.isFinite() || !py.isFinite() ||
                !rx.isFinite() || !ry.isFinite() ||
                hypot(ox - rx, oy - ry) > 1.5 ||
                px < 1.0 || py < 1.0 || px >= maxCols || py >= maxRows) continue
            if (hasMask) {
                val my = round(py).toInt()
                val mx = round(px).toInt()
                val inside = if (maskBytes != null) {
                    maskBytes[my * maskWidth + mx].toInt() != 0
                } else {
                    mask.get(my, mx)[0] != 0.0
                }
                if (!inside) continue
            }
            val dst = kept * 2
            trackedPrevBuf[dst] = prevBuf[idx]
            trackedPrevBuf[dst + 1] = prevBuf[idx + 1]
            trackedCurrBuf[dst] = movedBuf[idx]
            trackedCurrBuf[dst + 1] = movedBuf[idx + 1]
            kept++
        }
        if (kept < 12) fail("too few consistent optical-flow tracks")

        val keptCoords = kept * 2
        val packedPrev = if (trackedPrevBuf.size == keptCoords) trackedPrevBuf else trackedPrevBuf.copyOf(keptCoords)
        val packedCurr = if (trackedCurrBuf.size == keptCoords) trackedCurrBuf else trackedCurrBuf.copyOf(keptCoords)
        trackedPrevious.create(kept, 1, CvType.CV_32FC2)
        trackedPrevious.put(0, 0, packedPrev)
        trackedCurrent.create(kept, 1, CvType.CV_32FC2)
        trackedCurrent.put(0, 0, packedCurr)

        val estimated = if (method == MotionMethod.HOMOGRAPHY) {
            Calib3d.findHomography(trackedPrevious, trackedCurrent, Calib3d.RANSAC, 2.5, inliers, 2000, 0.99)
        } else {
            Calib3d.estimateAffinePartial2D(trackedPrevious, trackedCurrent, inliers, Calib3d.RANSAC, 2.5, 2000, 0.99, 5)
        }
        try {
            if (estimated.empty()) fail("OpenCV could not estimate motion")
            val inlierCount = Core.countNonZero(inliers)
            if (inlierCount < 10 || inlierCount.toDouble() / kept < 0.35) fail("motion estimate rejected ($inlierCount RANSAC inliers)")
            val result = Transform.identity()
            estimated.get(0, 0, result)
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
    }
}
