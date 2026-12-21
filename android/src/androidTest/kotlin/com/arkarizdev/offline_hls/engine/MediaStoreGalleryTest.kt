package com.arkarizdev.offline_hls.engine

import android.net.Uri
import android.provider.MediaStore.MediaColumns
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.FileOutputStream
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** What [GalleryOutput] relies on, on the real MediaStore. */
@RunWith(AndroidJUnit4::class)
class MediaStoreGalleryTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val gallery = MediaStoreGallery(context)
    private val made = ArrayList<String>()

    @After
    fun cleanUp() = made.forEach { gallery.delete(it) }

    private fun insert(audio: Boolean, token: String, name: String): String =
        gallery.insertPending(audio, token, name, if (audio) "Music/OfflineHlsTest" else "Movies/OfflineHlsTest").also { made += it }

    private fun column(uri: String, name: String): String? =
        context.contentResolver.query(Uri.parse(uri), arrayOf(name), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }

    private fun roundTrip(audio: Boolean, ext: String) {
        val token = "offline_hls-${UUID.randomUUID()}"
        val name = "My clip ${UUID.randomUUID()}$ext"
        val uri = insert(audio, token, name)
        assertEquals(Gallery.State.PENDING, gallery.state(uri))
        assertEquals(listOf(uri), gallery.find(audio, token))
        gallery.write(uri) { fd -> FileOutputStream(fd).write(ByteArray(1000)) }
        gallery.publish(uri)
        assertEquals(Gallery.State.PUBLISHED, gallery.state(uri))
        assertEquals(name, column(uri, MediaColumns.DISPLAY_NAME))
        assertTrue(column(uri, MediaColumns.RELATIVE_PATH)!!.trimEnd('/').endsWith("OfflineHlsTest"))
        assertEquals(1000, context.contentResolver.openInputStream(Uri.parse(uri))!!.use { it.readBytes().size })

        // The same name again: a second item, the first untouched.
        val other = insert(audio, "offline_hls-${UUID.randomUUID()}", name)
        gallery.write(other) { fd -> FileOutputStream(fd).write(ByteArray(10)) }
        gallery.publish(other)
        assertEquals(Gallery.State.PUBLISHED, gallery.state(other))
        assertNotEquals(name, column(other, MediaColumns.DISPLAY_NAME))
        assertEquals(name, column(uri, MediaColumns.DISPLAY_NAME))
        assertEquals(1000, context.contentResolver.openInputStream(Uri.parse(uri))!!.use { it.readBytes().size })

        gallery.delete(uri)
        gallery.delete(uri)
        assertEquals(Gallery.State.MISSING, gallery.state(uri))
    }

    @Test
    fun video() = roundTrip(false, ".mp4")

    @Test
    fun audio() = roundTrip(true, ".m4a")
}
