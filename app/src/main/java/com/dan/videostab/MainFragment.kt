package com.dan.videostab

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.view.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.dan.videostab.databinding.MainFragmentBinding
import kotlinx.coroutines.*
import org.opencv.core.*
import org.opencv.core.CvType.CV_64F
import org.opencv.imgproc.Imgproc.*
import java.io.File
import java.io.FileNotFoundException
import kotlin.math.atan2


class MainFragment(activity: MainActivity) : AppFragment(activity) {
    companion object {
        const val TITLE_ANALYSE = "Analyse"
        const val TITLE_STABILIZE = "Stabilize"
        const val TITLE_SAVE = "Save"

        const val INTENT_OPEN_VIDEO = 2
        const val INTENT_OPEN_IMAGES = 3
        const val INTENT_OPEN_FOLDER = 4
        const val REQUEST_SAVE_PERMISSION = 5

        private fun fixBorder(frame: Mat, crop: Double) {
            val t = getRotationMatrix2D(Point(frame.cols() / 2.0, frame.rows() / 2.0), 0.0, 1.0 + crop)
            try {
                warpAffine(frame, frame, t, frame.size(), INTER_LANCZOS4)
            } finally {
                t.release()
            }
        }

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
                val extraStream = intent.getParcelableExtra<Parcelable>(Intent.EXTRA_STREAM)
                if (null != extraStream) {
                    initialUri = extraStream as Uri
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

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, intent: Intent?) {
        if (resultCode == AppCompatActivity.RESULT_OK) {
            when (requestCode) {
                INTENT_OPEN_VIDEO -> {
                    intent?.data?.let { uri -> openVideo(uri) }
                    return
                }

                INTENT_OPEN_IMAGES -> {
                    intent?.clipData?.let { clipData ->
                        val uriList = mutableListOf<Uri>()
                        val count = clipData.itemCount
                        for (i in 0 until count) {
                            uriList.add(clipData.getItemAt(i).uri)
                        }
                        openImages(uriList.toList())
                    }
                    return
                }

                INTENT_OPEN_FOLDER -> {
                    intent?.data?.let { uri -> openFolder(uri) }
                    return
                }
            }
        }

        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, intent)
    }

    private fun handleOpenVideo() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
                .putExtra("android.content.extra.SHOW_ADVANCED", true)
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, false)
                .putExtra(Intent.EXTRA_TITLE, "Select video")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("video/*")
        @Suppress("DEPRECATION")
        startActivityForResult(intent, INTENT_OPEN_VIDEO)
    }

    private fun handleOpenImages() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .putExtra("android.content.extra.SHOW_ADVANCED", true)
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            .putExtra(Intent.EXTRA_TITLE, "Select images")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("image/*")
        @Suppress("DEPRECATION")
        startActivityForResult(intent, INTENT_OPEN_IMAGES)
    }

    private fun handleOpenFolder() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
            .putExtra("android.content.extra.SHOW_ADVANCED", true)
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, false)
            .putExtra(Intent.EXTRA_TITLE, "Select folder")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        @Suppress("DEPRECATION")
        startActivityForResult(intent, INTENT_OPEN_FOLDER)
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
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), REQUEST_SAVE_PERMISSION)
            return
        }
        runAsync(TITLE_SAVE, -1, false) {
            saveAsync()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_SAVE_PERMISSION) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                handleSave()
            } else {
                showToast("Storage permission is required to save on Android 9")
            }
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

    private fun stabAnalyzeAsync(framesInput: FramesInput, method: MotionMethod) {
        cameraPath = null
        val path = mutableListOf<DoubleArray>()
        var prevFrameGray = Mat()
        BusyDialog.showCancel()
        try {
            framesInput.forEachFrame { index, size, readFrame ->
                BusyDialog.show(TITLE_ANALYSE, index, size)
                if (BusyDialog.isCanceled()) {
                    false
                } else {
                    val frameGray = Mat()
                    try {
                        cvtColor(readFrame, frameGray, COLOR_BGR2GRAY)
                        if (index == 0) {
                            path.add(Transform.identity())
                        } else {
                            require(frameGray.size() == prevFrameGray.size()) { "Frame $index: frame size changed" }
                            val step = MotionEstimator.estimate(prevFrameGray, frameGray, firstFrameMask, index, method)
                            val next = Transform.multiply(step, path.last())
                            if (method == MotionMethod.HOMOGRAPHY) {
                                require(next[8].isFinite() && kotlin.math.abs(next[8]) > 1e-9) { "Frame $index: invalid accumulated homography" }
                                val scale = next[8]
                                for (i in next.indices) next[i] /= scale
                                Transform.validate(next, frameGray.cols(), frameGray.rows(), true, index)
                            }
                            path.add(next)
                        }
                        prevFrameGray.release()
                        prevFrameGray = frameGray.clone()
                    } finally {
                        frameGray.release()
                    }
                    true
                }
            }
        } finally {
            prevFrameGray.release()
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

        val frameStabilized = Mat()
        val t = Mat(3, 3, CV_64F)

        try {
            BusyDialog.showCancel()
            framesInput.forEachFrame { index, size, frame ->
                BusyDialog.show(TITLE_STABILIZE, index, size)
                if (BusyDialog.isCanceled()) {
                    false
                } else {
                    t.put(0, 0, *transforms[index])
                    warpPerspective(frame, frameStabilized, t, frame.size(), INTER_LANCZOS4)
                    if (crop >= 0.001) fixBorder(frameStabilized, crop)
                    videoOutput.write(frameStabilized)
                    true
                }
            }
        } catch (e: Exception) {
            File(tmpOutputVideo).delete()
            throw e
        } finally {
            videoOutput.release()
            frameStabilized.release()
            t.release()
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
