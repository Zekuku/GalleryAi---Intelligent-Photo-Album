package com.galleryai.film

import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.galleryai.MainActivity
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Supply private fixture DNGs under files/bridge-fixtures in the test app's data directory. */
@RunWith(AndroidJUnit4::class)
class EmbeddedRawBridgeDeviceTest {
    @Test
    fun previewsAndExportsBothCameras(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val fixtures = File(context.filesDir, "bridge-fixtures")
        assumeTrue("Requires local DNG fixtures and bridge assets", fixtures.isDirectory)

        val cases = listOf(
            "realme-main.dng" to EmbeddedRawBridge.Lens.WIDE,
            "realme-ultrawide.dng" to EmbeddedRawBridge.Lens.ULTRAWIDE,
            "realme-tele.dng" to EmbeddedRawBridge.Lens.TELE,
            "oneplus-main.dng" to EmbeddedRawBridge.Lens.WIDE,
            "oneplus-tele.dng" to EmbeddedRawBridge.Lens.TELE,
        )
        ActivityScenario.launch(MainActivity::class.java).use {
            val model = FilmViewModel(context)
            try {
                for ((name, lens) in cases) {
                    val raw = File(fixtures, name)
                    assertTrue("Missing fixture: $name", raw.isFile)
                    instrumentation.runOnMainSync {
                        model.reset()
                        model.open(Uri.fromFile(raw), initialEngineId = FilmEngines.LEICA_M9.id)
                    }
                    val result = withTimeout(90_000) {
                        model.state.first {
                            it.phase == FilmViewModel.Phase.READY || it.phase == FilmViewModel.Phase.FAILED
                        }
                    }
                    assertEquals("$name: ${result.error}", FilmViewModel.Phase.READY, result.phase)
                    assertEquals("${lens.display.label} · Find X8 中转", result.source?.lensTitle)
                    assertNotNull("$name preview", result.preview)
                    if (lens == EmbeddedRawBridge.Lens.TELE) {
                        val started = System.currentTimeMillis()
                        instrumentation.runOnMainSync { model.save { } }
                        val done = withTimeout(180_000) {
                            FilmExportController.state.first { it.finishedAt >= started }
                        }
                        assertEquals("$name: ${done.message}", true, done.lastOk)
                        withTimeout(10_000) { model.state.first { !it.saving } }
                    }
                }
            } finally {
                instrumentation.runOnMainSync { model.reset() }
            }
        }
    }
}
