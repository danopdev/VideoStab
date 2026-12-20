package com.dan.videostab

import android.os.Build
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class VideoOutputStoreTest {
    @Test
    fun savesAndPublishesVideoWithoutStoragePermission() {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val source = File.createTempFile("video-output-test", ".mp4", context.cacheDir)
        val bytes = byteArrayOf(1, 2, 3, 4)
        source.writeBytes(bytes)
        var uri: android.net.Uri? = null
        try {
            uri = VideoOutputStore.save(context, source, "VideoStab-test-${UUID.randomUUID()}")
            context.contentResolver.openInputStream(uri)!!.use { assertArrayEquals(bytes, it.readBytes()) }
            context.contentResolver.query(uri, arrayOf(MediaStore.Video.Media.IS_PENDING), null, null, null)!!.use {
                assertTrue(it.moveToFirst())
                assertEquals(0, it.getInt(0))
            }
        } finally {
            uri?.let { context.contentResolver.delete(it, null, null) }
            source.delete()
        }
    }

    @Test
    fun failedCopyRemovesPendingEntry() {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "VideoStab-test-${UUID.randomUUID()}"
        val missing = File(context.cacheDir, "$name-missing")
        try {
            VideoOutputStore.save(context, missing, name)
            fail("Missing source must fail")
        } catch (expected: FileNotFoundException) {
            val collection = MediaStore.setIncludePending(MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            context.contentResolver.query(collection, arrayOf(MediaStore.Video.Media._ID),
                "${MediaStore.Video.Media.DISPLAY_NAME} = ?", arrayOf("$name.mp4"), null)!!.use {
                assertEquals(0, it.count)
            }
        }
    }
}
