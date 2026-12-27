package com.dan.videostab

import android.graphics.*
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.*
import com.dan.videostab.databinding.MaskEditFragmentBinding
import org.opencv.android.Utils
import org.opencv.core.Core.*
import org.opencv.core.CvType
import org.opencv.core.Mat


class MaskEditFragment(activity: MainActivity, image: Mat, private val mask: Mat, private val onOKListener: ()->Unit ) : AppFragment(activity) {

    companion object {
        private const val RADIUS = 50f //dp

        fun show(activity: MainActivity, image: Mat, mask: Mat, onOKListener: ()->Unit ) {
            activity.pushView( "Edit Mask", MaskEditFragment( activity, image, mask, onOKListener ) )
        }

        private fun matToBitmap( image: Mat, bitmap: Bitmap ) {
            if (CvType.CV_8UC1 == image.type()) {
                val imageRGB = Mat()
                try {
                    merge(listOf(image, image, image), imageRGB)
                    Utils.matToBitmap(imageRGB, bitmap)
                } finally {
                    imageRGB.release()
                }
            } else {
                Utils.matToBitmap(image, bitmap)
            }
        }
    }

    private lateinit var binding: MaskEditFragmentBinding
    private var fromX = -1f
    private var fromY = -1f
    private val paint = Paint()

    private val touchImageViewListenerNone = object : TouchImageViewListener {
        override fun onViewRectChanged(rect: RectF) {
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            return true
        }
    }

    private val touchImageViewListenerDrawMask = object : TouchImageViewListener {
        override fun onViewRectChanged(rect: RectF) {
            binding.imageView.viewRect = rect
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (!binding.buttonDraw.isPressed && !binding.buttonErase.isPressed) return false

            if (MotionEvent.ACTION_DOWN != event.action && MotionEvent.ACTION_MOVE != event.action) {
                fromX = -1f
                fromY = -1f
                return true
            }

            val draw = binding.buttonDraw.isPressed
            val color = if (draw) 255 else 0
            val viewRect = binding.imageView.viewRect
            val scale = image.cols() / viewRect.width()
            val toX = (event.x - viewRect.left) * scale
            val toY = (event.y - viewRect.top) * scale
            val radius = convertDpToPixel(RADIUS) * scale

            if (fromX < 0 || fromY < 0) {
                fromX = toX
                fromY = toY
            }

            drawMask { canvas ->
                paint.color = Color.rgb(color, color, color)
                paint.strokeWidth = radius
                canvas.drawLine(fromX, fromY, toX, toY, paint)
            }

            fromX = toX
            fromY = toY

            return true
        }
    }

    private val imageBitmap: Bitmap = Bitmap.createBitmap(
        image.cols(),
        image.rows(),
        Bitmap.Config.ARGB_8888
    )

    private val maskBitmap: Bitmap = Bitmap.createBitmap(
        image.cols(),
        image.rows(),
        Bitmap.Config.ARGB_8888
    )

    init {
        matToBitmap(image, imageBitmap)
        if (!mask.empty()) {
            matToBitmap(mask, maskBitmap)
        } else {
            val emptyMask = Mat.zeros(image.rows(), image.cols(), CvType.CV_8UC1)
            try {
                matToBitmap(emptyMask, maskBitmap)
            } finally {
                emptyMask.release()
            }
        }

        paint.isAntiAlias = false
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeJoin = Paint.Join.ROUND
    }

    private fun convertDpToPixel(dp: Float): Float {
        val context = this.context ?: return dp
        return dp * (context.resources.displayMetrics.densityDpi.toFloat() / DisplayMetrics.DENSITY_DEFAULT)
    }

    private fun drawMask(callback:(canvas: Canvas)->Unit) {
        val canvas = Canvas(maskBitmap)
        callback(canvas)
        binding.maskView.invalidate()
    }

    private fun setMask(value: Int) {
        drawMask { canvas ->
            canvas.drawARGB(255, value, value, value)
        }
    }

    override fun onBack(homeButton: Boolean) {
        if (!homeButton) return

        val maskMat = Mat()
        val channels = mutableListOf<Mat>()
        try {
            Utils.bitmapToMat(maskBitmap, maskMat)
            split(maskMat, channels)
            val maskChannel = channels[0]
            val maskChannelIsEmpty = 0 == countNonZero(maskChannel)
            if (maskChannelIsEmpty && mask.empty()) return //nothing to do

            if (maskChannelIsEmpty) {
                mask.release()
            } else {
                if (mask.empty()) mask.create(maskChannel.rows(), maskChannel.cols(), CvType.CV_8UC1)
                maskChannel.copyTo(mask)
            }

            onOKListener.invoke()
        } finally {
            for (channel in channels) channel.release()
            maskMat.release()
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        binding = MaskEditFragmentBinding.inflate( inflater )

        binding.imageView.setListener(touchImageViewListenerNone)
        binding.maskView.setListener(touchImageViewListenerDrawMask)

        binding.buttonClear.setOnClickListener{ setMask(0) }
        binding.buttonFill.setOnClickListener{ setMask(255) }

        binding.imageView.setBitmap(imageBitmap)
        binding.maskView.setBitmap(maskBitmap)

        return binding.root
    }
}