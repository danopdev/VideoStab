
package com.dan.videostab

import android.app.Activity
import android.content.Context
import android.os.Environment
import java.io.File

class Settings( private val activity: Activity) {

    companion object {
        private const val KEY_ALGORITHM = "algorithm"
        private const val KEY_MOTION_METHOD = "motionMethod"
        private const val KEY_STRENGTH = "strength"
        private const val KEY_ENCODE_H265 = "encodeH265"
        private const val KEY_KEEP_AUDIO = "keepAudio"

        const val ALGORITHM_GENERIC = 0
        const val ALGORITHM_GENERIC_B = 1
        const val ALGORITHM_STILL = 2
        const val ALGORITHM_HORIZONTAL_PANNING = 3
        const val ALGORITHM_HORIZONTAL_PANNING_B = 4
        const val ALGORITHM_VERTICAL_PANNING = 5
        const val ALGORITHM_VERTICAL_PANNING_B = 6
        const val ALGORITHM_PANNING = 7
        const val ALGORITHM_PANNING_B = 8
        const val ALGORITHM_NO_ROTATION = 9

        val SAVE_FOLDER = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "VideoStab")
    }

    var algorithm: Int = ALGORITHM_GENERIC
    var motionMethod: Int = MotionMethod.PHASE.ordinal
    var strength: Int = 1
    var encodeH265 = true
    var keepAudio = false

    init {
        loadProperties()
    }

    private fun loadProperties() {
        val preferences = activity.getPreferences(Context.MODE_PRIVATE)
        algorithm = preferences.getInt(KEY_ALGORITHM, algorithm)
        motionMethod = preferences.getInt(KEY_MOTION_METHOD, motionMethod)
        strength = preferences.getInt(KEY_STRENGTH, strength)
        encodeH265 = preferences.getBoolean(KEY_ENCODE_H265, encodeH265)
        keepAudio = preferences.getBoolean(KEY_KEEP_AUDIO, keepAudio)
    }

    fun saveProperties() {
        val preferences = activity.getPreferences(Context.MODE_PRIVATE)
        preferences.edit()
            .putInt(KEY_ALGORITHM, algorithm)
            .putInt(KEY_MOTION_METHOD, motionMethod)
            .putInt(KEY_STRENGTH, strength)
            .putBoolean(KEY_ENCODE_H265, encodeH265)
            .putBoolean(KEY_KEEP_AUDIO, keepAudio)
            .apply()
    }
}
