package com.microtech.ui.provisioning

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.microtech.BuildConfig
import com.microtech.provisioning.BleProvisioningTransport
import com.microtech.provisioning.DefaultProvisioningClient
import com.microtech.provisioning.FakeConnectionFailure
import com.microtech.provisioning.FakeProvisioningScenario
import com.microtech.provisioning.FakeProvisioningTransport
import com.microtech.provisioning.ProvisioningBootstrap
import com.microtech.provisioning.ProvisioningBootstrapParser
import com.microtech.provisioning.ProvisioningClient
import com.microtech.provisioning.ProvisioningSessionMode
import com.microtech.provisioning.contract.v1.FailureReason
import kotlinx.coroutines.CoroutineScope

interface ProvisioningClientFactory {
    fun create(
        scope: CoroutineScope,
        demoScenario: DemoScenario? = null,
        sessionMode: ProvisioningSessionMode = ProvisioningSessionMode.NORMAL,
    ): ProvisioningClient
    fun createDemoBootstrap(): ProvisioningBootstrap
}

class DefaultProvisioningClientFactory(context: Context) : ProvisioningClientFactory {
    private val appContext = context.applicationContext

    override fun create(
        scope: CoroutineScope,
        demoScenario: DemoScenario?,
        sessionMode: ProvisioningSessionMode,
    ): ProvisioningClient {
        if (sessionMode == ProvisioningSessionMode.STRESS) {
            check(BuildConfig.DEBUG) { "Stress provisioning is unavailable in release builds" }
            check(demoScenario == null) { "Stress provisioning requires a real BLE transport" }
        }
        val transport = if (demoScenario == null) {
            BleProvisioningTransport(appContext)
        } else {
            check(BuildConfig.DEBUG) { "Demo provisioning is unavailable in release builds" }
            FakeProvisioningTransport(demoScenario.toFakeScenario(), scope)
        }
        return DefaultProvisioningClient(transport, scope, sessionMode)
    }

    override fun createDemoBootstrap(): ProvisioningBootstrap {
        check(BuildConfig.DEBUG) { "Demo provisioning is unavailable in release builds" }
        return ProvisioningBootstrapParser.parse(DEMO_QR)
    }

    private fun DemoScenario.toFakeScenario(): FakeProvisioningScenario {
        val base = FakeProvisioningScenario(
            connectionStepDelayMs = 220,
            operationStepDelayMs = 650,
        )
        return when (this) {
            DemoScenario.SUCCESS -> base
            DemoScenario.AUTHENTICATION_FAILURE -> base.copy(
                credentialFailure = FailureReason.FAILURE_REASON_AUTHENTICATION,
            )
            DemoScenario.STORAGE_FAILURE -> base.copy(
                credentialFailure = FailureReason.FAILURE_REASON_STORAGE,
            )
            DemoScenario.CONNECTION_TIMEOUT -> base.copy(
                connectionFailure = FakeConnectionFailure.SCAN_TIMEOUT,
                connectionStepDelayMs = 700,
            )
            DemoScenario.RECONNECT -> base.copy(disconnectOnceDuringOperation = true)
        }
    }

    private companion object {
        const val DEMO_QR =
            "{\"ver\":\"v1\",\"name\":\"MT-A1B2C3\",\"transport\":\"ble\"," +
                "\"security\":2,\"username\":\"microtech\"," +
                "\"pop\":\"AAECAwQFBgcICQoLDA0ODw\"," +
                "\"service\":\"d8f1c836-b47e-409f-8c21-73979e390e6b\"," +
                "\"device_id\":\"A1B2C3\"}"
    }
}

class ProvisioningViewModelFactory(context: Context) : ViewModelProvider.Factory {
    private val clientFactory = DefaultProvisioningClientFactory(context)

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(ProvisioningViewModel::class.java))
        return ProvisioningViewModel(clientFactory) as T
    }
}
