package com.microtech.ui.devicelink

import android.content.pm.ApplicationInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.microtech.R
import com.microtech.link.v1.V1DeviceCandidate
import com.microtech.link.v1.V1PairingFailureReason
import com.microtech.link.v1.V1PairingPhase
import com.microtech.link.v1.V1PairingState
import com.microtech.link.v1.WifiSecurity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class DeviceLinkHomeScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun passwordIsClearedImmediatelyAfterSubmission() {
        var submittedPassword: String? = null
        composeRule.setContent {
            DeviceLinkHomeScreen(
                state = DeviceLinkUiState(connected = true),
                hostState = DeviceLinkHostState(true, true),
                onOpenHostSettings = {},
                onOpenBondSettings = {},
                onConnect = {},
                onSelectDevice = {},
                onRefresh = {},
                onStartScan = {},
                onConnectWifi = {},
                onDisconnectWifi = {},
                onForget = {},
                onGetOperation = {},
                onAckOperation = {},
                onSetCredentials = { _, password, _ -> submittedPassword = password },
                onClearError = {},
            )
        }

        composeRule.onNodeWithText("SSID").performTextInput("Home")
        composeRule.onNodeWithTag("wifi-password").performTextInput("password")
        composeRule.onNodeWithText("Save credentials").performClick()

        assertEquals("password", submittedPassword)
        composeRule.onNodeWithTag("wifi-password").assertTextEquals("")
    }

    @Test
    fun credentialsAreNotRestoredFromSavedInstanceState() {
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent {
            DeviceLinkHomeScreen(
                state = DeviceLinkUiState(connected = true),
                hostState = DeviceLinkHostState(true, true),
                onOpenHostSettings = {},
                onOpenBondSettings = {},
                onConnect = {},
                onSelectDevice = {},
                onRefresh = {},
                onStartScan = {},
                onConnectWifi = {},
                onDisconnectWifi = {},
                onForget = {},
                onGetOperation = {},
                onAckOperation = {},
                onSetCredentials = { _, _, _ -> },
                onClearError = {},
            )
        }
        composeRule.onNodeWithTag("wifi-ssid").performTextInput("Private network")
        composeRule.onNodeWithTag("wifi-password").performTextInput("password")

        restoration.emulateSavedInstanceStateRestore()

        composeRule.onNodeWithTag("wifi-ssid").assertTextEquals("")
        composeRule.onNodeWithTag("wifi-password").assertTextEquals("")
    }

    @Test
    fun switchingToOpenSecurityClearsHiddenPassword() {
        composeRule.setContent {
            DeviceLinkHomeScreen(
                state = DeviceLinkUiState(connected = true),
                hostState = DeviceLinkHostState(true, true),
                onOpenHostSettings = {},
                onOpenBondSettings = {},
                onConnect = {},
                onSelectDevice = {},
                onRefresh = {},
                onStartScan = {},
                onConnectWifi = {},
                onDisconnectWifi = {},
                onForget = {},
                onGetOperation = {},
                onAckOperation = {},
                onSetCredentials = { _, _, _ -> },
                onClearError = {},
            )
        }
        composeRule.onNodeWithTag("wifi-password").performTextInput("password")

        composeRule.onNodeWithText("OPEN").performClick()
        composeRule.onNodeWithText("PERSONAL").performClick()

        composeRule.onNodeWithTag("wifi-password").assertTextEquals("")
    }

    @Test
    fun multipleCandidatesAreVisibleAndSelectable() {
        var selected: String? = null
        composeRule.setContent {
            DeviceLinkHomeScreen(
                state = DeviceLinkUiState(
                    devices = listOf(
                        V1DeviceCandidate("00:00:00:00:00:01", "Kitchen", -41, true),
                        V1DeviceCandidate("00:00:00:00:00:02", "Office", -62, false),
                    ),
                ),
                hostState = DeviceLinkHostState(true, true),
                onOpenHostSettings = {},
                onOpenBondSettings = {},
                onConnect = {},
                onSelectDevice = { selected = it },
                onRefresh = {},
                onStartScan = {},
                onConnectWifi = {},
                onDisconnectWifi = {},
                onForget = {},
                onGetOperation = {},
                onAckOperation = {},
                onSetCredentials = { _, _, _: WifiSecurity -> },
                onClearError = {},
            )
        }

        composeRule.onNodeWithText("Kitchen").assertIsDisplayed()
        composeRule.onNodeWithText("Office").assertIsDisplayed()
        composeRule.onAllNodesWithText("Connect")[1].performClick()
        assertEquals("00:00:00:00:00:02", selected)
    }

    @Test
    fun pairingPanelDelegatesToSystemSettingsWithoutAppConfirmation() {
        var opened = false
        composeRule.setContent {
            DeviceLinkHomeScreen(
                state = DeviceLinkUiState(
                    pairing = V1PairingState(V1PairingPhase.WAITING_FOR_SYSTEM_CONFIRMATION),
                ),
                hostState = DeviceLinkHostState(true, true),
                onOpenHostSettings = {},
                onOpenBondSettings = { opened = true },
                onOpenPairingSettings = { opened = true },
                onConnect = {},
                onSelectDevice = {},
                onRefresh = {},
                onStartScan = {},
                onConnectWifi = {},
                onDisconnectWifi = {},
                onForget = {},
                onGetOperation = {},
                onAckOperation = {},
                onSetCredentials = { _, _, _ -> },
                onClearError = {},
            )
        }

        composeRule.onNodeWithText("Open Bluetooth settings").performClick()

        assertTrue(opened)
        composeRule.onAllNodesWithText("Confirm").assertCountEquals(0)
        composeRule.onAllNodesWithText("Reject").assertCountEquals(0)
    }

    @Test
    fun staleBondFailureShowsSpecificDiagnosisAndSettingsAction() {
        var opened = false
        composeRule.setContent {
            DeviceLinkHomeScreen(
                state = DeviceLinkUiState(
                    pairing = V1PairingState(
                        phase = V1PairingPhase.FAILED,
                        failureReason = V1PairingFailureReason.STALE_BOND,
                        error = "Existing Bluetooth bond cannot authenticate",
                    ),
                ),
                hostState = DeviceLinkHostState(true, true),
                onOpenHostSettings = {},
                onOpenBondSettings = { opened = true },
                onOpenPairingSettings = { opened = true },
                onConnect = {},
                onSelectDevice = {},
                onRefresh = {},
                onStartScan = {},
                onConnectWifi = {},
                onDisconnectWifi = {},
                onForget = {},
                onGetOperation = {},
                onAckOperation = {},
                onSetCredentials = { _, _, _ -> },
                onClearError = {},
            )
        }

        composeRule.onNodeWithText("Existing Bluetooth bond cannot authenticate").assertIsDisplayed()
        composeRule.onNodeWithText("Open Bluetooth settings").performClick()
        assertTrue(opened)
    }

    @Test
    fun appDisablesBackupAndPackagesExtractionRules() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        assertFalse(context.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP != 0)
        val parser = context.resources.getXml(R.xml.data_extraction_rules)
        val names = buildList {
            while (parser.eventType != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == org.xmlpull.v1.XmlPullParser.START_TAG) add(parser.name)
                parser.next()
            }
        }
        assertTrue(names.contains("cloud-backup"))
        assertTrue(names.contains("device-transfer"))

        val domainParser = context.resources.getXml(R.xml.data_extraction_rules)
        val domains = buildList {
            while (domainParser.eventType != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                if (domainParser.eventType == org.xmlpull.v1.XmlPullParser.START_TAG &&
                    domainParser.name == "exclude"
                ) {
                    add(domainParser.getAttributeValue(null, "domain"))
                }
                domainParser.next()
            }
        }
        setOf(
            "root",
            "file",
            "database",
            "sharedpref",
            "external",
            "device_root",
            "device_file",
            "device_database",
            "device_sharedpref",
        ).forEach { domain -> assertEquals(2, domains.count { it == domain }) }
    }
}
