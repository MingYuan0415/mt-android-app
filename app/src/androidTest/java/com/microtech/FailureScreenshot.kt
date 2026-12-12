package com.microtech

import android.graphics.Bitmap
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.rules.TestWatcher
import org.junit.runner.Description

/** Capture the failing UI before the outer Compose rule disposes it. */
class FailureScreenshot(private val capture: (() -> Bitmap)? = null) : TestWatcher() {
    override fun failed(e: Throwable, description: Description) {
        val path = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir") ?: return
        val bitmap = runCatching { capture?.invoke() }.getOrNull()
            ?: InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return
        File(path, "${description.methodName}.png").outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}
