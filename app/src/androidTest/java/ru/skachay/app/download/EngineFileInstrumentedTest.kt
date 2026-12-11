package ru.skachay.app.download

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import ru.skachay.app.R
import java.io.File

/** The engine file starts with a shebang line before its zip data; Android's zip reader must still find the version. */
@RunWith(AndroidJUnit4::class)
class EngineFileInstrumentedTest {
    @Test
    fun readsTheVersionOfTheBundledEngine() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("engine", ".bin", context.cacheDir)
        try {
            context.resources.openRawResource(R.raw.ytdlp).use { input -> file.outputStream().use(input::copyTo) }
            assertEquals(YtDlpRuntime.BUNDLED_VERSION, EngineUpdater.versionOf(file)?.take(10))
        } finally {
            file.delete()
        }
    }
}
