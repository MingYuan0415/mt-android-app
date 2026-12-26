package com.microtech.link

import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import com.microtech.SessionTestApplication
import com.microtech.session.AndroidSharingStore
import com.microtech.session.DeviceLinkSessionRepository
import com.microtech.session.DeviceLinkSessionService
import com.microtech.session.SharingOptions
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Explicit opt-in. A second instrumentation invocation verifies the process restart. */
class NetworkSessionHardwareTest : PairedSessionHardware() {
    private val app get() = instrumentation.targetContext.applicationContext as SessionTestApplication
    private val power get() = app.getSystemService(PowerManager::class.java)
    private lateinit var session: DeviceLinkSessionRepository
    private val network get() = session.network.state.value

    @Test
    fun pairedSharingLifecycle() {
        assumeTrue(args.getString("hardware") == "network-ui")
        val repositories = LinkedBlockingQueue<DeviceLinkSessionRepository>()
        val observer = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                repositories.add((service as DeviceLinkSessionService.LocalBinder).repository())
            }
            override fun onServiceDisconnected(name: ComponentName?) = Unit
        }
        app.usePairedDevice = true
        try {
            PhoneActivity().use { activity ->
                activity.foreground()
                val intent = Intent(app, DeviceLinkSessionService::class.java)
                check(app.bindService(intent, observer, Context.BIND_AUTO_CREATE))
                try {
                    session = requireNotNull(repositories.poll(10, TimeUnit.SECONDS))
                    await("connected") { session.state.value.canControlDevice && network.binding != null }
                    exercise(activity, requireNotNull(network.binding))
                } finally {
                    if (!power.isInteractive) wake()
                    app.unbindService(observer)
                }
            }
        } finally {
            app.usePairedDevice = false
        }
    }

    private fun exercise(activity: PhoneActivity, binding: UUID) {
        val saved = app.getSharedPreferences("network_session_test", Context.MODE_PRIVATE)
        val original = AndroidSharingStore(app).load(binding)
        val keep = session.state.value.keepConnected
        val mode = args.getString("probe") ?: "lifecycle"
        if (!saved.contains("binding")) {
            check(mode != "restart")
            saved.edit(commit = true) {
                putString("binding", binding.toString())
                putBoolean("enabled", original.enabled)
                putBoolean("metered", original.allowMetered)
            }
        }
        check(saved.getString("binding", null) == binding.toString())
        var nextProcess = false
        try {
            if (mode == "restart") {
                check(network.enabled && !network.allowMetered)
                check(network.downloaded >= saved.getLong("downloaded", Long.MAX_VALUE))
                await("policy restored") { network.available }
                record("PASS process restart, policy and byte counters")
                return
            }
            click("nav-sharing")
            if (!network.enabled) click("sharing-switch")
            if (network.allowMetered) click("sharing-metered")
            await("authorized Wi-Fi") { network.available && !network.allowMetered }
            val before = network.downloaded
            click("sharing-probe")
            await("public TLS round trip") { network.downloaded > before && !network.active }
            record("PASS foreground public HTTPS")
            activity.recreate()
            await("activity recreation") { network.available && network.binding == binding }
            click("back")
            click("nav-sharing")
            check(network.enabled && !network.allowMetered && network.downloaded > before)
            record("PASS activity recreation and navigation")
            if (mode == "persist") {
                saved.edit(commit = true) { putLong("downloaded", network.downloaded) }
                nextProcess = true
                return
            }
            for (retain in listOf(false, true)) {
                instrumentation.runOnMainSync { session.setKeepConnected(retain) }
                await("retention") { session.state.value.keepConnected == retain }
                for (screenOff in listOf(false, true)) {
                    background(activity, binding, screenOff, retain)
                }
            }
        } finally {
            if (!nextProcess) {
                val options = SharingOptions(saved.getBoolean("enabled", false), saved.getBoolean("metered", true))
                instrumentation.runOnMainSync {
                    session.network.setEnabled(binding, options.enabled)
                    session.network.setAllowMetered(binding, options.allowMetered)
                    session.setKeepConnected(keep)
                }
                AndroidSharingStore(app).save(binding, options)
                saved.edit(commit = true) { clear() }
            }
        }
    }

    private fun background(activity: PhoneActivity, binding: UUID, screenOff: Boolean, retain: Boolean) {
        if (screenOff) {
            shell("cmd power sleep")
            await("screen off") { !power.isInteractive && activity.state == Lifecycle.State.CREATED }
        } else {
            activity.background()
        }
        if (retain) {
            val before = network.downloaded
            instrumentation.runOnMainSync { session.network.probe(binding) }
            await("background traffic") { network.downloaded > before && !network.active }
            check(session.state.value.connected && network.available)
            if (screenOff) check(!power.isInteractive)
        } else {
            await("background disconnect") { !session.state.value.connected && network.binding == null }
            SystemClock.sleep(1000)
            check(!network.available && !network.active)
        }
        if (screenOff) wake()
        activity.foreground()
        await("foreground network recovery") { network.available && network.binding == binding }
        check(network.enabled && !network.allowMetered)
        record("PASS screenOff=$screenOff keep=$retain foreground recovery")
    }

    private fun wake() {
        shell("cmd power wakeup")
        await("screen on", 10000) { power.isInteractive }
        val keyguard = app.getSystemService(KeyguardManager::class.java)
        if (!keyguard.isDeviceSecure) {
            // Interactive precedes the lock-screen transition on some phones.
            SystemClock.sleep(750)
            await("swipe lock screen dismissed", 10000) {
                if (keyguard.isKeyguardLocked) shell("wm dismiss-keyguard")
                !keyguard.isKeyguardLocked
            }
        }
    }
}
