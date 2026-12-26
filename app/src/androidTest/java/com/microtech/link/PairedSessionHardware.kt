package com.microtech.link

import android.os.Bundle
import android.os.SystemClock
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.microtech.MainActivity
import org.junit.Rule

/** Real phone activity and service tests share the same task and lifecycle controls. */
abstract class PairedSessionHardware {
    @get:Rule val compose = createEmptyComposeRule()
    protected val instrumentation = InstrumentationRegistry.getInstrumentation()
    protected val args = InstrumentationRegistry.getArguments()

    protected fun shell(command: String) {
        val output = instrumentation.uiAutomation.executeShellCommand(command)
        android.os.ParcelFileDescriptor.AutoCloseInputStream(output).use { it.readBytes() }
    }

    // Physical ROMs may disallow background Activity starts from the test process.
    protected inner class PhoneActivity : AutoCloseable {
        private var current: MainActivity? = null
        val state get() = current?.lifecycle?.currentState

        fun foreground() {
            val initial = if (current == null) "-f 0x10008000 " else ""
            shell("am start ${initial}-n com.microtech/.MainActivity")
            val until = SystemClock.elapsedRealtime() + 12000L
            while (true) {
                instrumentation.runOnMainSync {
                    current = ActivityLifecycleMonitorRegistry.getInstance()
                        .getActivitiesInStage(Stage.RESUMED).filterIsInstance<MainActivity>().firstOrNull()
                }
                if (current != null) break
                check(SystemClock.elapsedRealtime() < until) { "MainActivity did not resume" }
                SystemClock.sleep(100)
            }
            compose.waitForIdle()
        }

        fun background() {
            instrumentation.runOnMainSync { checkNotNull(current).moveTaskToBack(true) }
            await("activity stopped") { state == Lifecycle.State.CREATED }
        }

        fun recreate() {
            val previous = checkNotNull(current)
            instrumentation.runOnMainSync { previous.recreate() }
            await("activity destroyed") { previous.lifecycle.currentState == Lifecycle.State.DESTROYED }
            foreground()
        }

        override fun close() {
            instrumentation.runOnMainSync { current?.finish() }
        }
    }

    protected fun click(tag: String) {
        compose.waitUntil(12000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithTag(tag).assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
    }

    protected fun await(label: String, timeout: Long = 30000L, condition: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + timeout
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < until) {
                "$label timed out"
            }
            compose.mainClock.advanceTimeBy(100L)
            SystemClock.sleep(100)
        }
    }

    protected fun record(message: String) {
        instrumentation.sendStatus(2, Bundle().apply { putString("measurement", message) })
    }
}
