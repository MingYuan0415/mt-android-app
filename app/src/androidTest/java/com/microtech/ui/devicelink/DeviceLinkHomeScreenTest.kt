package com.microtech.ui.devicelink

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.microtech.link.LinkErrorDomain
import com.microtech.link.RepositoryState
import com.microtech.link.contract.v1.AuthorizationState
import com.microtech.link.contract.v1.BindingState
import com.microtech.link.contract.v1.LinkState
import com.microtech.link.storage.BindingJournal
import com.microtech.ui.theme.MicroTechTheme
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
        val snapshot = LinkState.newBuilder()
            .setBootId(42)
            .setBindingState(BindingState.BINDING_STATE_BOUND)
            .setAuthorizationState(AuthorizationState.AUTHORIZATION_STATE_AUTHORIZED)
            .setEncrypted(true)
            .setSecureConnectionsBondVerified(true)
            .setIdentityKnown(true)
            .build()
        show(
            DeviceLinkUiState(
                repositoryState = RepositoryState.Ready(snapshot, 42),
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

    private fun show(state: DeviceLinkUiState) {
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
}
