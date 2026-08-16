package com.microtech.ui.devicelink

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.microtech.link.LinkErrorDomain
import com.microtech.link.RepositoryState
import com.microtech.link.storage.BindingJournal
import com.microtech.link.wire.LinkState
import com.microtech.ui.theme.MicroTechTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class DeviceLinkHomeScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun idleStateShowsBindingCommand() {
        show(DeviceLinkUiState())

        composeRule.onNodeWithText("尚未绑定设备").assertIsDisplayed()
        composeRule.onNodeWithText("扫描绑定码").assertIsDisplayed()
    }

    @Test
    fun transportFailureShowsSpecificRecovery() {
        show(
            DeviceLinkUiState(
                repositoryState = RepositoryState.Failed(LinkErrorDomain.TRANSPORT),
            ),
        )

        composeRule.onNodeWithText("未能连接设备").assertIsDisplayed()
        composeRule.onNodeWithText("重新扫码").assertIsDisplayed()
    }

    @Test
    fun readyStateShowsVerifiedDevicePanel() {
        show(
            DeviceLinkUiState(
                repositoryState = RepositoryState.Ready(readySnapshot(), 42),
            ),
        )

        composeRule.onNodeWithText("设备授权有效").assertIsDisplayed()
        composeRule.onNodeWithText("刷新设备状态").assertIsDisplayed()
        composeRule.onNodeWithText("000000000000002A").assertIsDisplayed()
    }

    @Test
    fun committedFailureOffersRecoveryAndConfirmedLocalClear() {
        show(
            DeviceLinkUiState(
                journal = committedJournal(),
                repositoryState = RepositoryState.Failed(LinkErrorDomain.AUTHENTICATION),
            ),
        )

        composeRule.onNodeWithText("恢复并确认").assertIsDisplayed()
        composeRule.onNodeWithText("清除本地绑定").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("清除本地授权？").assertIsDisplayed()
    }

    @Test
    fun ambiguousResultUsesRecoveryPendingCopy() {
        show(
            DeviceLinkUiState(
                journal = commitUnknownJournal(),
                repositoryState = RepositoryState.Failed(LinkErrorDomain.RECOVERY_PENDING),
            ),
        )

        composeRule.onNodeWithText("授权结果尚未确认").assertIsDisplayed()
        composeRule.onNodeWithText("恢复并确认").assertIsDisplayed()
    }

    @Test
    fun replacementBondFailureOpensSettingsAndKeepsRescanAvailable() {
        var settingsOpens = 0
        show(
            state = DeviceLinkUiState(
                repositoryState = RepositoryState.Failed(
                    LinkErrorDomain.BOND_REPLACEMENT_REQUIRED,
                ),
            ),
            onOpenHostSettings = { settingsOpens++ },
        )

        composeRule.onNodeWithText("需要重置蓝牙配对").assertIsDisplayed()
        composeRule.onNodeWithText("打开蓝牙设置").performClick()
        composeRule.runOnIdle { assertEquals(1, settingsOpens) }
        composeRule.onNodeWithText("重新扫码").assertIsEnabled()
    }

    @Test
    fun pendingUnknownCommitOffersConfirmedLocalClear() {
        show(DeviceLinkUiState(journal = commitUnknownJournal()))

        composeRule.onNodeWithText("恢复并确认").assertIsDisplayed()
        composeRule.onNodeWithText("清除本地绑定").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("清除本地授权？").assertIsDisplayed()
    }

    @Test
    fun pendingPreparedOffersConfirmedLocalClear() {
        show(DeviceLinkUiState(journal = preparedJournal()))

        composeRule.onNodeWithText("清除本地绑定").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("清除本地授权？").assertIsDisplayed()
    }

    @Test
    fun unavailableHostStillShowsSettingsAlongsideSavedJournal() {
        show(
            state = DeviceLinkUiState(journal = commitUnknownJournal()),
            hostState = DeviceLinkHostState(
                bluetoothPermissionGranted = false,
                bluetoothEnabled = false,
            ),
        )

        composeRule.onNodeWithText("打开系统设置").assertIsDisplayed()
        composeRule.onNodeWithText("绑定结果待确认").assertIsDisplayed()
        composeRule.onNodeWithText("恢复并确认").assertIsNotEnabled()
    }

    @Test
    fun busyStateDisablesRecoveryAndClearCommands() {
        show(
            DeviceLinkUiState(
                journal = commitUnknownJournal(),
                operationBusy = true,
            ),
        )

        composeRule.onNodeWithText("恢复并确认").assertIsNotEnabled()
        composeRule.onNodeWithText("清除本地绑定").assertIsNotEnabled()
    }

    @Test
    fun busyReadyStateDisablesRefreshAndClearCommands() {
        show(
            DeviceLinkUiState(
                journal = committedJournal(),
                repositoryState = RepositoryState.Ready(readySnapshot(), 42),
                operationBusy = true,
            ),
        )

        composeRule.onNodeWithText("刷新设备状态").assertIsNotEnabled()
        composeRule.onNodeWithText("清除本地绑定").assertIsNotEnabled()
    }

    @Test
    fun clearConfirmationBecomesDisabledWhenAnOperationStarts() {
        var state by mutableStateOf(DeviceLinkUiState(journal = commitUnknownJournal()))
        composeRule.setContent {
            MicroTechTheme {
                DeviceLinkHomeScreen(
                    state = state,
                    onScan = {},
                    onRecover = {},
                    onRefresh = {},
                    onClear = {},
                    onCancel = {},
                )
            }
        }
        composeRule.onNodeWithText("清除本地绑定").performClick()
        composeRule.onNodeWithText("清除本地凭据").assertIsEnabled()

        composeRule.runOnIdle { state = state.copy(operationBusy = true) }

        composeRule.onNodeWithText("清除本地凭据").assertIsNotEnabled()
    }

    @Test
    fun initializationFailureOffersRetry() {
        var retries = 0
        show(
            state = DeviceLinkUiState(initializationFailed = true),
            onRetryInitialization = { retries++ },
        )

        composeRule.onNodeWithText("重试读取").assertIsDisplayed().performClick()
        composeRule.runOnIdle { assertEquals(1, retries) }
    }

    @Test
    fun bindingCancellationRemainsAvailableDuringTheActiveOperation() {
        show(
            DeviceLinkUiState(
                repositoryState = RepositoryState.Connecting(),
                operationBusy = true,
            ),
        )

        composeRule.onNodeWithText("取消本次绑定").assertIsEnabled()
    }

    private fun show(
        state: DeviceLinkUiState,
        hostState: DeviceLinkHostState = DeviceLinkHostState(),
        onRetryInitialization: () -> Unit = {},
        onOpenHostSettings: () -> Unit = {},
    ) {
        composeRule.setContent {
            MicroTechTheme {
                DeviceLinkHomeScreen(
                    state = state,
                    hostState = hostState,
                    onOpenHostSettings = onOpenHostSettings,
                    onRetryInitialization = onRetryInitialization,
                    onScan = {},
                    onRecover = {},
                    onRefresh = {},
                    onClear = {},
                    onCancel = {},
                )
            }
        }
    }

    private fun preparedJournal(): BindingJournal = BindingJournal.NONE.prepare(
        bootId = 42,
        authorizationTxnId = 7,
        credentialId = ByteArray(16) { 1 },
        wrappedCredential = ByteArray(16) { 2 },
        expiresAtMillis = 60_000,
        nowMillis = 0,
    )

    private fun commitUnknownJournal(): BindingJournal = preparedJournal().markCommitInFlight(1)

    private fun committedJournal(): BindingJournal = commitUnknownJournal().markCommitted(
        deviceAuthorizationId = ByteArray(16) { 3 },
        nowMillis = 2,
    )

    private fun readySnapshot(): LinkState {
        val flags = LinkState.FLAG_BOUND or
            LinkState.FLAG_AUTHENTICATED or
            LinkState.FLAG_AUTHORIZED
        return LinkState.parse(
            byteArrayOf(2, 0, 2, 0) +
                byteArrayOf(
                    (flags and 0xff).toByte(),
                    ((flags ushr 8) and 0xff).toByte(),
                    0,
                    0,
                ) +
                longLe(42),
        )
    }

    private fun longLe(value: Long): ByteArray {
        val bytes = ByteArray(8)
        for (i in 0 until 8) {
            bytes[i] = ((value ushr (8 * i)) and 0xff).toByte()
        }
        return bytes
    }
}
