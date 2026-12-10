package com.example

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.example.data.AppUpdateUiState
import com.example.data.AppUpdater
import com.example.data.ReleaseUpdate
import com.example.ui.UpdateAlertBanner
import com.example.ui.UpdateCard
import com.example.ui.theme.CareLinkTheme
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppUpdaterTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun versionComparisonHandlesSemanticAndPrefixVariants() {
        assertTrue(AppUpdater.compareVersions("2.4.5", "2.4.4") > 0)
        assertTrue(AppUpdater.compareVersions("v2.5.0", "2.4.4") > 0)
        assertTrue(AppUpdater.compareVersions("2.10.0", "2.9.9") > 0)
        assertEquals(0, AppUpdater.compareVersions("v2.4.4", "2.4.4"))
        assertTrue(AppUpdater.compareVersions("2.4.4", "2.4.5") < 0)
        assertTrue(AppUpdater.compareVersions("2.4.5", "2.4.5-rc1") > 0)
    }

    @Test
    fun downloadUrlValidationAllowsOnlyOfficialHttpsGitHubHosts() {
        assertTrue(AppUpdater.isAllowedDownloadUrl("https://github.com/aciderix/CareLink-Application/releases/download/v2.4.5/CareLink-2.4.5.apk"))
        assertTrue(AppUpdater.isAllowedDownloadUrl("https://objects.githubusercontent.com/github-production-release-asset/12345"))
        assertFalse(AppUpdater.isAllowedDownloadUrl("http://github.com/aciderix/CareLink-Application/releases/download/v2.4.5/app.apk"))
        assertFalse(AppUpdater.isAllowedDownloadUrl("https://evil.example.com/CareLink.apk"))
        assertFalse(AppUpdater.isAllowedDownloadUrl(""))
    }

    @Test
    fun parseReleaseExtractsNewerApkAndSha256AssetAndSkipsOlderOrDraftReleases() {
        val json = """
            {
              "tag_name": "v2.4.5",
              "draft": false,
              "prerelease": false,
              "html_url": "https://github.com/aciderix/CareLink-Application/releases/tag/v2.4.5",
              "body": "Écoute continue multi-chambres",
              "assets": [
                {
                  "name": "CareLink-2.4.5.apk",
                  "size": 19500000,
                  "browser_download_url": "https://github.com/aciderix/CareLink-Application/releases/download/v2.4.5/CareLink-2.4.5.apk"
                },
                {
                  "name": "CareLink-2.4.5.apk.sha256",
                  "size": 90,
                  "browser_download_url": "https://github.com/aciderix/CareLink-Application/releases/download/v2.4.5/CareLink-2.4.5.apk.sha256"
                }
              ]
            }
        """.trimIndent()

        val update = AppUpdater.parseRelease(json, currentVersion = "2.4.4")
        assertNotNull(update)
        assertEquals("2.4.5", update!!.version)
        assertEquals("CareLink-2.4.5.apk", update.apkName)
        assertEquals(19500000L, update.sizeBytes)
        assertTrue(update.sha256Url!!.endsWith(".sha256"))
        assertEquals("Écoute continue multi-chambres", update.releaseNotes)

        assertNull(AppUpdater.parseRelease(json, currentVersion = "2.4.5"))
        assertNull(AppUpdater.parseRelease(json.replace("\"draft\": false", "\"draft\": true"), currentVersion = "2.4.4"))
    }

    @Test
    fun sha256ExtractorParsesStandardSha256SumLine() {
        val digest = "3c9150fd17f16bc6531f6b576ce25ebb3d8cf64ecce156462318d271fbc6caac"
        assertEquals(digest, AppUpdater.extractSha256("$digest  CareLink-2.4.5.apk\n"))
    }

    @Test
    fun updateBannerAndSettingsCardTriggerActions() {
        val release = ReleaseUpdate(
            version = "2.4.5",
            apkUrl = "https://github.com/aciderix/CareLink-Application/releases/download/v2.4.5/CareLink-2.4.5.apk",
            apkName = "CareLink-2.4.5.apk",
            sizeBytes = 10_000_000L,
            sha256Url = null,
            releaseNotes = "Améliorations veilleurs",
            releaseUrl = AppUpdater.RELEASES_PAGE_URL
        )
        var openedSettings = false
        var dismissed = false
        var downloaded = false

        compose.setContent {
            CareLinkTheme {
                androidx.compose.foundation.layout.Column {
                    UpdateAlertBanner(
                        version = "2.4.5",
                        openSettings = { openedSettings = true },
                        dismiss = { dismissed = true }
                    )
                    UpdateCard(
                        updateState = AppUpdateUiState.Available(release),
                        onCheck = {},
                        onDownloadInstall = { downloaded = true },
                        onOpenGitHub = {}
                    )
                }
            }
        }

        compose.onNodeWithText("Mise à jour v2.4.5 disponible").assertIsDisplayed()
        compose.onNodeWithText("Voir").performClick()
        assertTrue(openedSettings)

        compose.onNodeWithContentDescription("Ignorer l’alerte de mise à jour").performClick()
        assertTrue(dismissed)

        compose.onNodeWithTag("download_install_button").performClick()
        assertTrue(downloaded)
    }
}
