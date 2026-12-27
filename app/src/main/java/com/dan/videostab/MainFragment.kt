package com.dan.videostab

import android.content.Intent
import android.media.AudioManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.dan.videostab.databinding.MainFragmentBinding
import kotlinx.coroutines.*
import org.opencv.core.*
import org.opencv.core.CvType.CV_64F
import org.opencv.imgproc.Imgproc.*
import java.io.File
import java.io.FileNotFoundException
import java.util.ArrayDeque
import java.util.HashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min


class MainFragment(activity: MainActivity) : AppFragment(activity) {
    companion object {
        const val TITLE_ANALYSE = "Analyse"
        const val TITLE_STABILIZE = "Stabilize"
        const val TITLE_SAVE = "Save"

        fun show(activity: MainActivity) {
            activity.pushView("Video Stab", MainFragment(activity))
        }
    }

    private lateinit var binding: MainFragmentBinding
    private var framesInput: FramesInput? = null
    private var cameraPath: List<DoubleArray>? = null
    private var analyzedMethod: MotionMethod? = null
    private var firstFrame = Mat()
    private var firstFrameMask = Mat()
    private var menuSave: MenuItem? = null
    private var outputParams: OutputParams? = null
    private var maskId: Int = 0
    private var asyncJob: Job? = null
    private val openVideoLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { openVideo(it) }
    }
    private val openImagesLauncher = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) openImages(uris)
    }
    private val openFolderLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let { openFolder(it) }
    }

    private val tmpFolder: String
        get() = requireContext().cacheDir.absolutePath
    private val tmpOutputVideo: String
        get() = "$tmpFolder/tmp_video.mp4"
    private val tmpOutputVideoExists: Boolean
        get() = File(tmpOutputVideo).exists()

    private fun videoPlayOriginal() {
        val framesInput = this.framesInput ?: return

        if (null != framesInput.imageUris) {
            binding.video.visibility = View.GONE
            binding.imagesAsVideo.visibility = View.VISIBLE
            binding.video.setVideoURI(null)
            binding.imagesAsVideo.setImages(framesInput.imageUris)
            binding.imagesAsVideo.play()
            return
        }

        binding.video.visibility = View.VISIBLE
        binding.imagesAsVideo.visibility = View.GONE
        binding.video.setVideoURI(framesInput.videoUri)
        binding.imagesAsVideo.setImages(null)
        binding.video.start()
    }

    private fun videoPlayStabilized(stabilizeIfNeeded: Boolean) {
        if (null == framesInput) return

        val outputParams = getCurrentOutputParams()
        val changes = outputParams.compareWith((this.outputParams))
        if (!tmpOutputVideoExists || OutputParams.COMPARE_NOT_CHANGED != changes) {
            if (stabilizeIfNeeded) {
                if (OutputParams.COMPARE_CHANGED_ONLY_FPS == changes) {
                    changeFps(outputParams)
                } else {
                    handleStabilize(outputParams)
                }
            }
            return
        }

        binding.video.visibility = View.VISIBLE
        binding.imagesAsVideo.visibility = View.GONE
        binding.video.setVideoPath(tmpOutputVideo)
        binding.imagesAsVideo.setImages(null)
        binding.video.start()
    }

    private fun videoStop() {
        binding.video.pause()
        binding.video.seekTo(0)
        binding.imagesAsVideo.stop()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        TmpFiles(tmpFolder).delete()

        binding = MainFragmentBinding.inflate(inflater)

        binding.algorithm.setSelection(settings.algorithm)
        binding.motionMethod.setSelection(settings.motionMethod)
        binding.seekBarStrength.progress = settings.strength

        binding.video.setAudioFocusRequest(AudioManager.AUDIOFOCUS_NONE)
        binding.video.setOnPreparedListener { newMediaPlayer -> newMediaPlayer.setVolume(0.0f, 0.0f) }

        binding.playOriginal.setOnClickListener { videoPlayOriginal() }
        binding.playStabilized.setOnClickListener { videoPlayStabilized(true) }
        binding.stop.setOnClickListener { videoStop() }

        binding.editMask.setOnClickListener {
            if (!firstFrame.empty()) {
                MaskEditFragment.show( activity, firstFrame, firstFrameMask ) {
                    cameraPath = null
                    maskId++
                }
            }
        }

        updateView()

        val intent = activity.intent
        var initialUri: Uri? = null

        if (null != intent && null != intent.action) {
            if (Intent.ACTION_SEND == intent.action) {
                initialUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                }
            } else if(Intent.ACTION_VIEW == intent.action){
                initialUri = intent.data
            }
        }

        if (null != initialUri) openVideo(initialUri)

        setHasOptionsMenu(true)

        return binding.root
    }

    override fun onCreateOptionsMenu(menu: Menu, inflater: MenuInflater) {
        super.onCreateOptionsMenu(menu, inflater)

        inflater.inflate(R.menu.app_menu, menu)

        menuSave = menu.findItem(R.id.menuSave)

        updateView()
    }

    override fun onDestroyOptionsMenu() {
        menuSave = null
        super.onDestroyOptionsMenu()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when(item.itemId) {
            R.id.menuOpenVideo -> {
                handleOpenVideo()
                return true
            }

            R.id.menuOpenPhotos -> {
                handleOpenImages()
                return true
            }

            R.id.menuOpenFolder -> {
                handleOpenFolder()
                return true
            }

            R.id.menuSave -> {
                handleSave()
                settings.algorithm = binding.algorithm.selectedItemPosition
                settings.motionMethod = binding.motionMethod.selectedItemPosition
                settings.strength = binding.seekBarStrength.progress
                settings.saveProperties()
                return true
            }

            R.id.menuSettings -> {
                SettingsFragment.show(activity)
                return true
            }
        }

        return super.onOptionsItemSelected(item)
    }

    private fun handleOpenVideo() {
        openVideoLauncher.launch(arrayOf("video/*"))
    }

    private fun handleOpenImages() {
        openImagesLauncher.launch(arrayOf("image/*"))
    }

    private fun handleOpenFolder() {
        openFolderLauncher.launch(null)
    }


    private fun handleStabilize(outputParams: OutputParams) {
        val framesInput = this.framesInput ?: return
        runAsync(TITLE_STABILIZE, framesInput.size, true) {
            stabApplyAsync(outputParams)
        }
    }

    private fun changeFps(outputParams: OutputParams) {
        runAsync(TITLE_STABILIZE, -1, true) {
            stabChangeFpsAsync(outputParams)
        }
    }

    private fun handleSave() {
        runAsync(TITLE_SAVE, -1, false) {
            saveAsync()
        }
    }

    private fun saveAsync() {
        val framesInput = this.framesInput ?: return
        val context = requireContext()
        var audioOutput: File? = null
        try {
            val inputVideoUri = framesInput.videoUri
            val source = if (inputVideoUri != null && settings.keepAudio) {
                val combined = File.createTempFile("tmp_audio_", ".mp4", context.cacheDir)
                audioOutput = combined
                VideoTools.combineVideoAndAudio(context, combined, Uri.fromFile(File(tmpOutputVideo)), inputVideoUri)
                combined
            } else {
                File(tmpOutputVideo)
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                VideoOutputStore.save(context, source, framesInput.name)
                showToast("Saved to Movies/VideoStab")
            } else {
                val outputFile = getOutputFile(framesInput)
                try {
                    outputFile.outputStream().use { dest -> source.inputStream().use { it.copyTo(dest) } }
                } catch (e: Exception) {
                    outputFile.delete()
                    throw e
                }
                MediaScannerConnection.scanFile(context, arrayOf(outputFile.absolutePath), null, null)
                showToast("Saved: ${outputFile.absolutePath}")
            }
        } finally {
            audioOutput?.delete()
        }
    }

    private fun createOutputFolder() {
        if (!Settings.SAVE_FOLDER.exists()) Settings.SAVE_FOLDER.mkdirs()
    }

    private fun getOutputFile(framesInput: FramesInput): File {
        createOutputFolder()

        var counter = 0
        while(true) {
            val outputFile = File(Settings.SAVE_FOLDER, framesInput.name + (if (0 == counter) "" else "_${String.format("%03d", counter)}") + ".mp4")
            if (counter >= 999 || !outputFile.exists()) return outputFile
            counter++
        }
    }

    private class SharedGray(val mat: Mat) {
        private val refs = AtomicInteger(1)

        fun retain(): SharedGray {
            refs.incrementAndGet()
            return this
        }

        fun release() {
            if (refs.decrementAndGet() == 0) {
                mat.release()
            }
        }
    }

    private class MotionJob(
        val frameIndex: Int,
        val previous: SharedGray,
        val current: SharedGray
    )

    private fun accumulateCameraPath(
        path: MutableList<DoubleArray>,
        step: DoubleArray,
        frameIndex: Int,
        method: MotionMethod,
        width: Int,
        height: Int
    ) {
        val next = Transform.multiply(step, path.last())
        if (method == MotionMethod.HOMOGRAPHY) {
            require(next[8].isFinite() && kotlin.math.abs(next[8]) > 1e-9) { "Frame $frameIndex: invalid accumulated homography" }
            val scale = next[8]
            for (i in next.indices) next[i] /= scale
            Transform.validate(next, width, height, true, frameIndex)
        }
        path.add(next)
    }

    private fun stabAnalyzeAsync(framesInput: FramesInput, method: MotionMethod) {
        cameraPath = null
        val path = mutableListOf<DoubleArray>()
        val workerCount = min(4, max(1, Runtime.getRuntime().availableProcessors() - 1))
        var context: MotionEstimator.AnalysisContext? = null
        var frameSize: Size? = null
        var totalSize = framesInput.size

        BusyDialog.showCancel()
        try {
            if (workerCount == 1) {
                var prevFrameGray: Mat? = null
                MotionEstimator.Workspace().use { workspace ->
                    try {
                        framesInput.forEachFrame { index, size, readFrame ->
                            BusyDialog.show(TITLE_ANALYSE, index, size)
                            if (BusyDialog.isCanceled()) {
                                false
                            } else {
                                val frameGray = Mat()
                                var transferred = false
                                try {
                                    cvtColor(readFrame, frameGray, COLOR_BGR2GRAY)
                                    if (index == 0) {
                                        frameSize = frameGray.size()
                                        context = MotionEstimator.AnalysisContext(frameSize!!, firstFrameMask, method)
                                        path.add(Transform.identity())
                                    } else {
                                        val prev = prevFrameGray!!
                                        require(frameGray.size() == frameSize) { "Frame $index: frame size changed" }
                                        val step = MotionEstimator.estimate(prev, frameGray, firstFrameMask, index, method, context, workspace)
                                        accumulateCameraPath(path, step, index, method, frameGray.cols(), frameGray.rows())
                                        prev.release()
                                    }
                                    prevFrameGray = frameGray
                                    transferred = true
                                } finally {
                                    if (!transferred) frameGray.release()
                                }
                                true
                            }
                        }
                    } finally {
                        prevFrameGray?.release()
                    }
                }
            } else {
                val previousOpenCvThreads = Core.getNumThreads()
                Core.setNumThreads(1)
                val maxPendingJobs = workerCount * 2
                val maxPendingResults = workerCount * 3

                val lock = ReentrantLock()
                val jobAvailable = lock.newCondition()
                val spaceOrResult = lock.newCondition()
                val jobs = ArrayDeque<MotionJob>()
                val results = HashMap<Int, DoubleArray>()
                var nextToAccumulate = 1
                var totalJobsQueued = 0
                var doneReading = false
                var stop = false
                var cancelled = false
                var errorFrame = Int.MAX_VALUE
                var firstError: Throwable? = null
                var width = 0
                var height = 0
                var workers = emptyList<Thread>()
                var previousGray: SharedGray? = null

                fun drainReadyResults() {
                    while (true) {
                        val step: DoubleArray
                        val frameIndex: Int
                        lock.withLock {
                            val ready = results.remove(nextToAccumulate) ?: return
                            frameIndex = nextToAccumulate
                            step = ready
                            spaceOrResult.signal()
                        }
                        if (BusyDialog.isCanceled()) {
                            lock.withLock {
                                cancelled = true
                                stop = true
                                jobAvailable.signalAll()
                                spaceOrResult.signalAll()
                            }
                            return
                        }
                        accumulateCameraPath(path, step, frameIndex, method, width, height)
                        nextToAccumulate++
                        BusyDialog.show(TITLE_ANALYSE, nextToAccumulate, totalSize)
                    }
                }

                try {
                    workers = List(workerCount) { workerIndex ->
                        Thread({
                            MotionEstimator.Workspace().use { workspace ->
                                while (true) {
                                    val job: MotionJob = lock.withLock {
                                        while (!stop && jobs.isEmpty() && !doneReading) {
                                            jobAvailable.await()
                                        }
                                        if (stop || (jobs.isEmpty() && doneReading)) {
                                            return@use
                                        }
                                        val next = jobs.removeFirst()
                                        spaceOrResult.signal()
                                        next
                                    }
                                    try {
                                        if (BusyDialog.isCanceled()) {
                                            lock.withLock {
                                                cancelled = true
                                                stop = true
                                                jobAvailable.signalAll()
                                                spaceOrResult.signalAll()
                                            }
                                            return@use
                                        }
                                        val step = MotionEstimator.estimate(
                                            job.previous.mat,
                                            job.current.mat,
                                            firstFrameMask,
                                            job.frameIndex,
                                            method,
                                            context,
                                            workspace
                                        )
                                        lock.withLock {
                                            if (!stop) {
                                                results[job.frameIndex] = step
                                                spaceOrResult.signal()
                                            }
                                        }
                                    } catch (t: Throwable) {
                                        lock.withLock {
                                            if (job.frameIndex < errorFrame) {
                                                errorFrame = job.frameIndex
                                                firstError = t
                                            }
                                            stop = true
                                            jobAvailable.signalAll()
                                            spaceOrResult.signalAll()
                                        }
                                        return@use
                                    } finally {
                                        job.previous.release()
                                        job.current.release()
                                    }
                                }
                            }
                        }, "VideoStab-Analyze-$workerIndex").apply { start() }
                    }

                    framesInput.forEachFrame { index, size, readFrame ->
                        totalSize = size
                        if (BusyDialog.isCanceled()) {
                            lock.withLock {
                                cancelled = true
                                stop = true
                                jobAvailable.signalAll()
                                spaceOrResult.signalAll()
                            }
                            return@forEachFrame false
                        }
                        if (index > 0) drainReadyResults()
                        val frameGrayMat = Mat()
                        var currentGray: SharedGray? = null
                        var wrapped = false
                        try {
                            cvtColor(readFrame, frameGrayMat, COLOR_BGR2GRAY)
                            currentGray = SharedGray(frameGrayMat)
                            wrapped = true
                            if (index == 0) {
                                frameSize = frameGrayMat.size()
                                width = frameGrayMat.cols()
                                height = frameGrayMat.rows()
                                context = MotionEstimator.AnalysisContext(frameSize!!, firstFrameMask, method)
                                path.add(Transform.identity())
                                previousGray = currentGray
                                currentGray = null
                                BusyDialog.show(TITLE_ANALYSE, 1, size)
                                return@forEachFrame true
                            }
                            require(frameGrayMat.size() == frameSize) { "Frame $index: frame size changed" }

                            var queued = false
                            while (!queued) {
                                var shouldDrain = false
                                var shouldBreak = false
                                lock.withLock {
                                    while (!stop && !BusyDialog.isCanceled() &&
                                        !(jobs.size < maxPendingJobs && results.size < maxPendingResults) &&
                                        !results.containsKey(nextToAccumulate)
                                    ) {
                                        spaceOrResult.await()
                                    }
                                    if (stop) {
                                        shouldBreak = true
                                    } else if (BusyDialog.isCanceled()) {
                                        cancelled = true
                                        stop = true
                                        jobAvailable.signalAll()
                                        shouldBreak = true
                                    } else if (jobs.size < maxPendingJobs && results.size < maxPendingResults) {
                                        val prev = previousGray!!
                                        val curr = currentGray!!
                                        jobs.addLast(MotionJob(index, prev, curr.retain()))
                                        previousGray = curr
                                        currentGray = null
                                        totalJobsQueued++
                                        jobAvailable.signal()
                                        queued = true
                                    } else {
                                        shouldDrain = true
                                    }
                                }
                                if (shouldBreak) return@forEachFrame false
                                if (shouldDrain) drainReadyResults()
                            }
                            true
                        } finally {
                            currentGray?.release()
                            if (!wrapped) {
                                frameGrayMat.release()
                            }
                        }
                    }

                    lock.withLock {
                        doneReading = true
                        jobAvailable.signalAll()
                    }

                    while (true) {
                        drainReadyResults()
                        val finished = lock.withLock {
                            while (!stop && nextToAccumulate <= totalJobsQueued &&
                                !BusyDialog.isCanceled() &&
                                !results.containsKey(nextToAccumulate)
                            ) {
                                spaceOrResult.await()
                            }
                            if (BusyDialog.isCanceled()) {
                                cancelled = true
                                stop = true
                                jobAvailable.signalAll()
                            }
                            stop || nextToAccumulate > totalJobsQueued
                        }
                        if (finished) break
                    }
                } finally {
                    lock.withLock {
                        stop = true
                        jobAvailable.signalAll()
                        spaceOrResult.signalAll()
                    }
                    for (worker in workers) {
                        worker.join()
                    }
                    lock.withLock {
                        while (jobs.isNotEmpty()) {
                            val job = jobs.removeFirst()
                            job.previous.release()
                            job.current.release()
                        }
                    }
                    previousGray?.release()
                    Core.setNumThreads(previousOpenCvThreads)
                }

                if (!cancelled && !BusyDialog.isCanceled()) {
                    firstError?.let { throw it }
                }
            }
        } finally {
            context?.close()
        }
        if (!BusyDialog.isCanceled()) {
            require(path.isNotEmpty()) { "Input contains no frames" }
            cameraPath = path
            analyzedMethod = method
        }
    }

    private fun stabChangeFpsAsync(outputParams: OutputParams) {
        this.outputParams = null
        VideoTools.changeFps(tmpOutputVideo, outputParams.get(OutputParams.KEY_FPS))
        if (tmpOutputVideoExists) this.outputParams = outputParams
    }

    private fun stabApplyAsync(outputParams: OutputParams) {
        this.outputParams = null
        val framesInput = this.framesInput ?: return

        val algorithm = outputParams.get(OutputParams.KEY_ALGORITHM)
        val method = MotionMethod.values()[outputParams.get(OutputParams.KEY_MOTION_METHOD)]
        if (cameraPath == null || analyzedMethod != method) stabAnalyzeAsync(framesInput, method)
        val path = cameraPath ?: return
        val centerX = framesInput.width / 2.0
        val centerY = framesInput.height / 2.0
        val positions = path.map { Transform.map(it, centerX, centerY) }
        val trajectory = Trajectory(
            positions.map { it.first - centerX },
            positions.map { it.second - centerY },
            path.map { atan2(it[3], it[0]) }
        )

        TmpFiles(tmpFolder).delete("tmp_")

        val outputFrameRate = outputParams.get(OutputParams.KEY_FPS)

        val transforms: List<DoubleArray>
        if (Settings.ALGORITHM_STILL != algorithm) {
            val movingAverageWindowSize = outputFrameRate * (outputParams.get(OutputParams.KEY_STRENGTH) + 1)

            val newTrajectoryX: List<Double>
            val newTrajectoryY: List<Double>
            val newTrajectoryA: List<Double>

            when (algorithm) {
                Settings.ALGORITHM_GENERIC_B -> {
                    newTrajectoryX = trajectory.x.movingAverage(movingAverageWindowSize)
                    newTrajectoryY = trajectory.y.movingAverage(movingAverageWindowSize)
                    newTrajectoryA = List(trajectory.size) { 0.0 }
                }

                Settings.ALGORITHM_HORIZONTAL_PANNING -> {
                    newTrajectoryX = trajectory.x.distribute()
                    newTrajectoryY = List(trajectory.size) { 0.0 }
                    newTrajectoryA = newTrajectoryY
                }

                Settings.ALGORITHM_HORIZONTAL_PANNING_B -> {
                    newTrajectoryX = trajectory.x.distribute()
                    newTrajectoryY = List(trajectory.size) { 0.0 }
                    newTrajectoryA = trajectory.a.movingAverage(movingAverageWindowSize)
                }

                Settings.ALGORITHM_VERTICAL_PANNING -> {
                    newTrajectoryX = List(trajectory.size) { 0.0 }
                    newTrajectoryY = trajectory.y.distribute()
                    newTrajectoryA = newTrajectoryX
                }

                Settings.ALGORITHM_VERTICAL_PANNING_B -> {
                    newTrajectoryX = List(trajectory.size) { 0.0 }
                    newTrajectoryY = trajectory.y.distribute()
                    newTrajectoryA = trajectory.a.movingAverage(movingAverageWindowSize)
                }

                Settings.ALGORITHM_PANNING -> {
                    newTrajectoryX = trajectory.x.distribute()
                    newTrajectoryY = trajectory.y.distribute()
                    newTrajectoryA = List(trajectory.size) { 0.0 }
                }

                Settings.ALGORITHM_PANNING_B -> {
                    newTrajectoryX = trajectory.x.distribute()
                    newTrajectoryY = trajectory.y.distribute()
                    newTrajectoryA = trajectory.a.movingAverage(movingAverageWindowSize)
                }

                Settings.ALGORITHM_NO_ROTATION -> {
                    newTrajectoryX = trajectory.x
                    newTrajectoryY = trajectory.y
                    newTrajectoryA = List(trajectory.size) { 0.0 }
                }

                else -> {
                    newTrajectoryX = trajectory.x.movingAverage(movingAverageWindowSize)
                    newTrajectoryY = trajectory.y.movingAverage(movingAverageWindowSize)
                    newTrajectoryA = trajectory.a.movingAverage(movingAverageWindowSize)
                }
            }

            transforms = path.indices.map { index ->
                if (index == 0) Transform.identity()
                else Transform.multiply(
                    Transform.pose(newTrajectoryX[index], newTrajectoryY[index], newTrajectoryA[index], framesInput.width, framesInput.height),
                    Transform.inverse(path[index])
                )
            }
        } else {
            transforms = path.map { Transform.inverse(it) }
        }

        val crop = when (outputParams.get(OutputParams.KEY_CROP)) {
            0 -> Transform.crop(transforms, framesInput.width, framesInput.height)
            1 -> 0.0
            2 -> 0.05
            3 -> 0.10
            else -> throw IllegalArgumentException("Invalid crop selection")
        }

        val finalTransforms = if (crop >= 0.001) {
            val zoom = 1.0 + crop
            val cx = framesInput.width / 2.0
            val cy = framesInput.height / 2.0
            val zoomMatrix = doubleArrayOf(
                zoom, 0.0, cx * (1.0 - zoom),
                0.0, zoom, cy * (1.0 - zoom),
                0.0, 0.0, 1.0
            )
            transforms.map { Transform.multiply(zoomMatrix, it) }
        } else {
            transforms
        }

        val videoOutput = VideoEncoder.create(
            tmpOutputVideo,
            outputFrameRate,
            framesInput.width,
            framesInput.height,
            0,
            settings.encodeH265
        )

        if (!videoOutput.isOpened) {
            throw FileNotFoundException(tmpOutputVideo)
        }

        val workerCount = min(4, max(1, Runtime.getRuntime().availableProcessors() - 1))

        try {
            BusyDialog.showCancel()
            if (workerCount == 1) {
                val frameStabilized = Mat()
                val t = Mat(3, 3, CV_64F)
                try {
                    framesInput.forEachFrame { index, size, frame ->
                        BusyDialog.show(TITLE_STABILIZE, index, size)
                        if (BusyDialog.isCanceled()) {
                            false
                        } else {
                            t.put(0, 0, *finalTransforms[index])
                            warpPerspective(frame, frameStabilized, t, frame.size(), INTER_LANCZOS4)
                            videoOutput.write(frameStabilized)
                            true
                        }
                    }
                } finally {
                    frameStabilized.release()
                    t.release()
                }
            } else {
                class WarpJob(val frameIndex: Int, val frame: Mat)

                val previousOpenCvThreads = Core.getNumThreads()
                Core.setNumThreads(1)
                val maxPendingJobs = workerCount * 2
                val maxPendingResults = workerCount * 2

                val lock = ReentrantLock()
                val jobAvailable = lock.newCondition()
                val spaceOrResult = lock.newCondition()
                val jobs = ArrayDeque<WarpJob>()
                val results = HashMap<Int, Mat>()
                var nextToEncode = 0
                var totalJobsQueued = 0
                var doneReading = false
                var stop = false
                var cancelled = false
                var errorFrame = Int.MAX_VALUE
                var firstError: Throwable? = null
                var totalSize = framesInput.size
                var workers = emptyList<Thread>()

                fun drainReadyFrames() {
                    while (true) {
                        val warped: Mat
                        val frameIndex: Int
                        lock.withLock {
                            val ready = results.remove(nextToEncode) ?: return
                            frameIndex = nextToEncode
                            warped = ready
                            spaceOrResult.signal()
                        }
                        try {
                            if (BusyDialog.isCanceled()) {
                                lock.withLock {
                                    cancelled = true
                                    stop = true
                                    jobAvailable.signalAll()
                                    spaceOrResult.signalAll()
                                }
                                return
                            }
                            videoOutput.write(warped)
                        } finally {
                            warped.release()
                        }
                        nextToEncode++
                        BusyDialog.show(TITLE_STABILIZE, nextToEncode, totalSize)
                    }
                }

                try {
                    workers = List(workerCount) { workerIndex ->
                        Thread({
                            val t = Mat(3, 3, CV_64F)
                            try {
                                while (true) {
                                    val job: WarpJob = lock.withLock {
                                        while (!stop && jobs.isEmpty() && !doneReading) {
                                            jobAvailable.await()
                                        }
                                        if (stop || (jobs.isEmpty() && doneReading)) {
                                            return@Thread
                                        }
                                        val next = jobs.removeFirst()
                                        spaceOrResult.signal()
                                        next
                                    }
                                    val warped = Mat()
                                    var transferred = false
                                    try {
                                        if (BusyDialog.isCanceled()) {
                                            lock.withLock {
                                                cancelled = true
                                                stop = true
                                                jobAvailable.signalAll()
                                                spaceOrResult.signalAll()
                                            }
                                            return@Thread
                                        }
                                        t.put(0, 0, *finalTransforms[job.frameIndex])
                                        warpPerspective(job.frame, warped, t, job.frame.size(), INTER_LANCZOS4)
                                        lock.withLock {
                                            if (!stop) {
                                                results[job.frameIndex] = warped
                                                transferred = true
                                                spaceOrResult.signal()
                                            }
                                        }
                                    } catch (e: Throwable) {
                                        lock.withLock {
                                            if (job.frameIndex < errorFrame) {
                                                errorFrame = job.frameIndex
                                                firstError = e
                                            }
                                            stop = true
                                            jobAvailable.signalAll()
                                            spaceOrResult.signalAll()
                                        }
                                        return@Thread
                                    } finally {
                                        job.frame.release()
                                        if (!transferred) warped.release()
                                    }
                                }
                            } finally {
                                t.release()
                            }
                        }, "VideoStab-Warp-$workerIndex").apply { start() }
                    }

                    framesInput.forEachFrame { index, size, frame ->
                        totalSize = size
                        if (BusyDialog.isCanceled()) {
                            lock.withLock {
                                cancelled = true
                                stop = true
                                jobAvailable.signalAll()
                                spaceOrResult.signalAll()
                            }
                            return@forEachFrame false
                        }
                        drainReadyFrames()
                        val frameCopy = frame.clone()
                        var queued = false
                        try {
                            while (!queued) {
                                var shouldDrain = false
                                var shouldBreak = false
                                lock.withLock {
                                    while (!stop && !BusyDialog.isCanceled() &&
                                        !(jobs.size < maxPendingJobs && results.size < maxPendingResults) &&
                                        !results.containsKey(nextToEncode)
                                    ) {
                                        spaceOrResult.await()
                                    }
                                    if (stop) {
                                        shouldBreak = true
                                    } else if (BusyDialog.isCanceled()) {
                                        cancelled = true
                                        stop = true
                                        jobAvailable.signalAll()
                                        shouldBreak = true
                                    } else if (jobs.size < maxPendingJobs && results.size < maxPendingResults) {
                                        jobs.addLast(WarpJob(index, frameCopy))
                                        queued = true
                                        totalJobsQueued++
                                        jobAvailable.signal()
                                    } else {
                                        shouldDrain = true
                                    }
                                }
                                if (shouldBreak) return@forEachFrame false
                                if (shouldDrain) drainReadyFrames()
                            }
                            true
                        } finally {
                            if (!queued) frameCopy.release()
                        }
                    }

                    lock.withLock {
                        doneReading = true
                        jobAvailable.signalAll()
                    }

                    while (true) {
                        drainReadyFrames()
                        val finished = lock.withLock {
                            while (!stop && nextToEncode < totalJobsQueued &&
                                !BusyDialog.isCanceled() &&
                                !results.containsKey(nextToEncode)
                            ) {
                                spaceOrResult.await()
                            }
                            if (BusyDialog.isCanceled()) {
                                cancelled = true
                                stop = true
                                jobAvailable.signalAll()
                            }
                            stop || nextToEncode >= totalJobsQueued
                        }
                        if (finished) break
                    }
                } finally {
                    lock.withLock {
                        stop = true
                        jobAvailable.signalAll()
                        spaceOrResult.signalAll()
                    }
                    for (worker in workers) {
                        worker.join()
                    }
                    lock.withLock {
                        while (jobs.isNotEmpty()) {
                            jobs.removeFirst().frame.release()
                        }
                        for (mat in results.values) {
                            mat.release()
                        }
                        results.clear()
                    }
                    Core.setNumThreads(previousOpenCvThreads)
                }

                if (!cancelled && !BusyDialog.isCanceled()) {
                    firstError?.let { throw it }
                }
            }
        } catch (e: Exception) {
            File(tmpOutputVideo).delete()
            throw e
        } finally {
            videoOutput.release()
        }

        if (BusyDialog.isCanceled()) {
            File(tmpOutputVideo).delete()
        } else {
            this.outputParams = outputParams
        }
    }

    private fun runAsync(initialMessage: String, size: Int, playStabilizedOnFinish: Boolean, asyncTask: () -> Unit) {
        if (asyncJob?.isActive == true) return
        videoStop()

        asyncJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                withContext(Dispatchers.Default) {
                    BusyDialog.show(initialMessage, 0, size)
                    asyncTask()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.printStackTrace()
                showToast(e.message ?: "Operation failed")
            } finally {
                withContext(Dispatchers.Main) {
                    asyncJob = null
                    updateView()
                    BusyDialog.dismiss()
                    if (playStabilizedOnFinish) videoPlayStabilized(false)
                }
            }
        }
    }

    private fun getCurrentOutputParams(): OutputParams {
        val outputParams = OutputParams()

        outputParams.set(OutputParams.KEY_ALGORITHM, binding.algorithm.selectedItemPosition)
        outputParams.set(OutputParams.KEY_MOTION_METHOD, binding.motionMethod.selectedItemPosition)
        outputParams.set(OutputParams.KEY_STRENGTH, if (Settings.ALGORITHM_STILL == binding.algorithm.selectedItemPosition) 0 else binding.seekBarStrength.progress)
        outputParams.set(OutputParams.KEY_CROP, binding.crop.selectedItemPosition)
        outputParams.set(OutputParams.KEY_ALIGN, maskId)

        var outputFps: Int = framesInput?.fps ?: 30
        try {
            outputFps = (binding.fps.selectedItem as String).toInt()
        } catch (e: Exception) {
            e.printStackTrace()
        }

        outputParams.set(OutputParams.KEY_FPS, outputFps)

        return outputParams
    }

    private fun setFramesInput(framesInput: FramesInput?) {
        this.framesInput = framesInput

        maskId = 0
        outputParams = null
        cameraPath = null
        analyzedMethod = null
        firstFrame.release()
        firstFrameMask.release()
        TmpFiles(tmpFolder).delete()

        binding.video.setVideoURI(null)
        binding.video.visibility = View.VISIBLE
        binding.imagesAsVideo.setImages(null)
        binding.imagesAsVideo.visibility = View.GONE

        if (null != framesInput) {
            firstFrame = framesInput.firstFrame()
        }
    }

    private fun openVideo(videoUri: Uri) {
        try {
            setFramesInput(VideoFramesInput(requireContext(), videoUri))
        } catch (e: Exception) {
            e.printStackTrace()
        }

        updateView()
    }

    private fun openImages(uris: List<Uri>) {
        try {
            setFramesInput(ImagesFramesInput(requireContext(), uris))
        } catch (e: Exception) {
            e.printStackTrace()
        }

        updateView()
    }

    private fun openFolder(folderUri: Uri) {
        try {
            setFramesInput(ImagesFramesInput.fromFolder(requireContext(), folderUri))
        } catch (e: Exception) {
            e.printStackTrace()
        }

        updateView()
    }

    private fun updateView() {
        val framesInput = this.framesInput
        val enabled = null != framesInput

        binding.algorithm.isEnabled = enabled
        binding.motionMethod.isEnabled = enabled
        binding.seekBarStrength.isEnabled = enabled
        binding.crop.isEnabled = enabled
        binding.fps.isEnabled = enabled
        binding.playOriginal.isEnabled = enabled
        binding.playStabilized.isEnabled = enabled
        binding.stop.isEnabled = enabled
        binding.editMask.isEnabled = enabled

        menuSave?.isEnabled = tmpOutputVideoExists && outputParams != null

        if (null == framesInput) {
            binding.video.setVideoURI(null)
            binding.imagesAsVideo.setImages(null)
            binding.video.visibility = View.VISIBLE
            binding.imagesAsVideo.visibility = View.GONE
            binding.info.text = ""
        } else {
            binding.info.text = "${framesInput.width} x ${framesInput.height}, fps: ${framesInput.fps}, ${framesInput.name}"
        }
    }
}
