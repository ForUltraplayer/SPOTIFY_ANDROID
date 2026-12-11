/**
 * @file WhySourceSheetTest.kt
 * @brief WhySourceSheet, QualityExtensionScanSection, SourcePicker, ImmersiveGroupRow UI/UX Robolectric Compose 테스트.
 */
package com.music.spotui.ui.components

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.myspoti.extensions.PlayAttempt
import com.music.spotui.di.Graph
import com.music.spotui.di.SongPlayer
import com.music.spotui.extensions.ExtensionScanItem
import com.music.spotui.extensions.ExtensionScanState
import com.music.spotui.extensions.SPOTIFY_SOURCE
import com.music.spotui.extensions.ScanStatus
import com.music.spotui.extensions.UnconnectedReason
import com.music.spotui.ui.immersive.pages.ImmersiveGroupRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "ko-rKR-w411dp-h915dp", application = Application::class)
class WhySourceSheetTest {

    @get:Rule
    val rule = createComposeRule()

    private val testAccent = Color(0xFF1DB954)

    @Before
    fun initTestGraph() {
        Graph::class.java.getDeclaredField("app").apply {
            isAccessible = true
            set(Graph, RuntimeEnvironment.getApplication())
        }
    }

    @Test
    fun idleStateShowsRescanButtonAndUnifiedKoreanTone() {
        val clicks = AtomicInteger(0)
        rule.setContent {
            WhySourceSheetContent(
                trackId = "t1",
                attempt = null,
                detected = null,
                scanState = ExtensionScanState.Idle,
                sourceBusy = null,
                immersive = false,
                accentColor = testAccent,
                onRescan = { clicks.incrementAndGet() },
                onCancel = {},
            )
        }

        rule.onNodeWithText("이 소스를 선택한 이유").assertIsDisplayed()
        rule.onNodeWithText("이 곡의 확장 연결 기록이 아직 없음").assertIsDisplayed()
        rule.onNodeWithText("다시 찾기").assertIsDisplayed().assertIsEnabled().performClick()
        assertEquals(1, clicks.get())
    }

    @Test
    fun idleStateDisablesRescanWhileAnotherSourceOpIsBusy() {
        rule.setContent {
            WhySourceSheetContent(
                trackId = "t1",
                attempt = null,
                detected = null,
                scanState = ExtensionScanState.Idle,
                sourceBusy = SongPlayer.SourceOp.Picking("ext1"),
                immersive = false,
                accentColor = testAccent,
                onRescan = {},
                onCancel = {},
            )
        }

        rule.onNodeWithText("다시 찾기").assertIsDisplayed().assertIsNotEnabled()
    }

    @Test
    fun scanningStateShowsProgressAndCancelButton() {
        val cancels = AtomicInteger(0)
        val state = ExtensionScanState.Scanning(
            trackId = "t1",
            done = 1,
            total = 3,
            items = listOf(
                ExtensionScanItem("ext1", "Qobuz", 0, ScanStatus.UNCONNECTED, UnconnectedReason.NOT_FOUND, elapsedMs = 210),
                ExtensionScanItem("ext2", "Tidal", 1, ScanStatus.RUNNING),
                ExtensionScanItem("ext3", "Deezer", 2, ScanStatus.RUNNING),
            ),
        )

        rule.setContent {
            WhySourceSheetContent(
                trackId = "t1",
                attempt = null,
                detected = null,
                scanState = state,
                sourceBusy = SongPlayer.SourceOp.Scanning("t1"),
                immersive = false,
                accentColor = testAccent,
                onRescan = {},
                onCancel = { cancels.incrementAndGet() },
            )
        }

        rule.onNodeWithText("1/3 확인 중…").assertIsDisplayed()
        rule.onNodeWithText("Qobuz").assertIsDisplayed()
        rule.onNodeWithText("이 곡을 찾지 못함").assertIsDisplayed()
        rule.onNodeWithText("210 ms").assertDoesNotExist()
        rule.onNodeWithText("Tidal").assertIsDisplayed()
        rule.onNodeWithText("취소").assertIsDisplayed().assertIsEnabled().performClick()
        assertEquals(1, cancels.get())
    }

    @Test
    fun switchingStateShowsConnectingBannerBeforeConnectedAndAllowsCancel() {
        val cancels = AtomicInteger(0)
        val state = ExtensionScanState.Switching(
            trackId = "t1",
            attemptId = 15L,
            extensionId = "qobuz",
            extensionName = "Qobuz",
            items = listOf(
                ExtensionScanItem("qobuz", "Qobuz", 0, ScanStatus.AVAILABLE, elapsedMs = 180, announcedQuality = "FLAC · 24-bit · 96 kHz"),
                ExtensionScanItem("tidal", "Tidal", 1, ScanStatus.SKIPPED, UnconnectedReason.NOT_NEEDED, elapsedMs = 180),
            ),
        )

        rule.setContent {
            WhySourceSheetContent(
                trackId = "t1",
                attempt = null,
                detected = null,
                scanState = state,
                sourceBusy = SongPlayer.SourceOp.Switching("t1", "Qobuz"),
                immersive = false,
                accentColor = testAccent,
                onRescan = {},
                onCancel = { cancels.incrementAndGet() },
            )
        }

        rule.onNodeWithText("Qobuz에 연결 중…").assertIsDisplayed()
        rule.onNodeWithText("Qobuz 연결 완료").assertDoesNotExist()
        rule.onNodeWithText("사용 가능").assertIsDisplayed()
        rule.onNodeWithText("취소").assertIsDisplayed().assertIsEnabled().performClick()
        assertEquals(1, cancels.get())
    }

    @Test
    fun doneSwitchedStateShowsUnifiedBannerAndNotNeededReason() {
        val state = ExtensionScanState.Done(
            trackId = "t1",
            attemptId = 10L,
            switchedToId = "qobuz",
            summaryReason = null,
            items = listOf(
                ExtensionScanItem("qobuz", "Qobuz", 0, ScanStatus.CONNECTED, elapsedMs = 340, announcedQuality = "FLAC · 24-bit · 96 kHz"),
                ExtensionScanItem("tidal", "Tidal", 1, ScanStatus.SKIPPED, UnconnectedReason.NOT_NEEDED, elapsedMs = 340),
            ),
        )

        rule.setContent {
            WhySourceSheetContent(
                trackId = "t1",
                attempt = null,
                detected = null,
                scanState = state,
                sourceBusy = null,
                nameOf = { if (it == "qobuz") "Qobuz" else "Tidal" },
                immersive = false,
                accentColor = testAccent,
                onRescan = {},
                onCancel = {},
            )
        }

        rule.onNodeWithText("Qobuz 연결 완료").assertIsDisplayed()
        rule.onNodeWithText("연결됨").assertIsDisplayed()
        rule.onNodeWithText("FLAC · 24-bit · 96 kHz").assertIsDisplayed()
        rule.onNodeWithText("상위 소스가 먼저 연결되어 건너뜀").assertIsDisplayed()
        rule.onNodeWithText("340 ms").assertDoesNotExist()
        rule.onNodeWithText("다시 찾기").assertIsEnabled()
    }

    @Test
    fun doneUnconnectedStateShowsSummaryCardsCtasAndCollapsedDiagnostics() {
        val actions = mutableListOf<ScanQuickAction>()
        val state = ExtensionScanState.Done(
            trackId = "t1",
            attemptId = 11L,
            switchedToId = null,
            summaryReason = UnconnectedReason.SIGN_IN_REQUIRED,
            items = listOf(
                ExtensionScanItem("ext1", "Qobuz", 0, ScanStatus.UNCONNECTED, UnconnectedReason.SIGN_IN_REQUIRED, elapsedMs = 120, detail = "토큰 만료"),
                ExtensionScanItem("ext2", "Tidal", 1, ScanStatus.UNCONNECTED, UnconnectedReason.STREAM_REFUSED, elapsedMs = 240, httpStatus = 403),
                ExtensionScanItem("ext3", "LocalExt", 2, ScanStatus.SKIPPED, UnconnectedReason.DISABLED),
                ExtensionScanItem("ext4", "FallbackExt", 3, ScanStatus.SKIPPED, UnconnectedReason.BELOW_SPOTIFY),
            ),
        )

        rule.setContent {
            WhySourceSheetContent(
                trackId = "t1",
                attempt = null,
                detected = null,
                scanState = state,
                sourceBusy = null,
                immersive = false,
                accentColor = testAccent,
                onRescan = {},
                onCancel = {},
                onAction = { actions += it },
            )
        }

        rule.onNodeWithText("연결 가능한 확장 없음: 확장 설정에서 로그인이 필요함").assertIsDisplayed()
        rule.onNodeWithText("로그인 필요").assertIsDisplayed()
        rule.onNodeWithText("스트림 요청이 거부됨(HTTP 403)").assertIsDisplayed()
        // Third-party raw detail and ms stay hidden inside collapsed diagnostics by default.
        rule.onNodeWithText("Qobuz · 120 ms · 토큰 만료").assertDoesNotExist()

        rule.onNodeWithText("로그인").assertIsDisplayed().performClick()
        rule.onNodeWithText("꺼짐").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("확장 설정").performScrollTo().performClick()
        rule.onNodeWithText("Spotify보다 우선순위가 낮아 건너뜀").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("순서 변경").performScrollTo().performClick()

        assertEquals(
            listOf(
                ScanQuickAction.OpenExtension("ext1"),
                ScanQuickAction.OpenExtension("ext3"),
                ScanQuickAction.OpenSourceOrder,
            ),
            actions,
        )

        // Diagnostics toggle has >= 48dp touch height and reveals ms + masked detail on tap.
        rule.onNodeWithTag("why_source_diagnostics_toggle").performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        rule.onNodeWithText("Qobuz · 120 ms · 토큰 만료").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Tidal · 240 ms · HTTP 403").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun inactiveCardAndDataSaverBannerTriggerExpectedQuickActions() {
        val actions = mutableListOf<ScanQuickAction>()
        val inactiveState = ExtensionScanState.Done(
            trackId = "t1",
            attemptId = 30L,
            switchedToId = null,
            summaryReason = UnconnectedReason.INACTIVE,
            items = listOf(
                ExtensionScanItem("ext_in", "Deezer", 0, ScanStatus.SKIPPED, UnconnectedReason.INACTIVE, detail = "auth expired"),
            ),
        )

        rule.setContent {
            WhySourceSheetContent(
                trackId = "t1",
                attempt = null,
                detected = null,
                scanState = inactiveState,
                sourceBusy = null,
                immersive = true,
                accentColor = Color(0xFFFF4F7B),
                onRescan = {},
                onCancel = {},
                onAction = { actions += it },
            )
        }

        rule.onNodeWithText("비활성").assertIsDisplayed()
        rule.onNodeWithText("확장 설정").assertIsDisplayed().performClick()
        assertEquals(listOf(ScanQuickAction.OpenExtension("ext_in")), actions)
    }

    @Test
    fun dataSaverGlobalBlockShowsDisableDataSaverCtaInBanner() {
        val actions = mutableListOf<ScanQuickAction>()
        rule.setContent {
            WhySourceSheetContent(
                trackId = "t1",
                attempt = null,
                detected = null,
                scanState = ExtensionScanState.Idle,
                sourceBusy = null,
                blockReason = UnconnectedReason.DATA_SAVER,
                immersive = false,
                accentColor = testAccent,
                onRescan = {},
                onCancel = {},
                onAction = { actions += it },
            )
        }

        rule.onNodeWithText("연결 가능한 확장 없음: 데이터 절약 모드가 켜져 있음").assertIsDisplayed()
        rule.onNodeWithText("이 곡의 확장 연결 기록이 아직 없음").assertDoesNotExist()
        rule.onNodeWithText("데이터 절약 해제").assertIsDisplayed().performClick()
        assertEquals(listOf(ScanQuickAction.DisableDataSaver), actions)
    }

    @Test
    fun engineCooldownAndStatusStringsAreLocalizedWithoutRawEnglish() {
        val state = ExtensionScanState.Done(
            trackId = "t1",
            attemptId = 40L,
            switchedToId = null,
            summaryReason = UnconnectedReason.COOLDOWN,
            items = listOf(
                ExtensionScanItem("ext1", "Qobuz", 0, ScanStatus.SKIPPED, UnconnectedReason.COOLDOWN, detail = "rate-limited, 42 s left"),
                ExtensionScanItem("ext2", "Tidal", 1, ScanStatus.SKIPPED, UnconnectedReason.COOLDOWN, detail = "network error, 30 s left"),
                ExtensionScanItem("ext3", "Deezer", 2, ScanStatus.UNCONNECTED, UnconnectedReason.EXTENSION_ERROR, detail = "not running"),
                ExtensionScanItem("ext4", "OldExt", 3, ScanStatus.SKIPPED, UnconnectedReason.DISABLED, detail = "replaced by ext1"),
            ),
        )

        rule.setContent {
            WhySourceSheetContent(
                trackId = "t1",
                attempt = null,
                detected = null,
                scanState = state,
                sourceBusy = null,
                nameOf = { if (it == "ext1") "Qobuz" else it },
                immersive = false,
                accentColor = testAccent,
                onRescan = {},
                onCancel = {},
            )
        }

        rule.onNodeWithText("일시적으로 제외됨(요청 한도 초과, 42초 남음)").assertIsDisplayed()
        rule.onNodeWithText("일시적으로 제외됨(네트워크 오류 또는 시간 초과, 30초 남음)").assertIsDisplayed()
        rule.onNodeWithText("확장 오류(실행 중이 아님)").assertIsDisplayed()
        rule.onNodeWithText("꺼짐(Qobuz 사용으로 비활성화됨)").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun doneCancelledStateHidesRawPlayAttemptUntilDiagnosticsExpanded() {
        val attempt = PlayAttempt(
            id = 12L,
            at = 1_000L,
            trackId = "t1",
            title = "Song",
            asked = emptyList(),
            fallback = "Spotify: no ISRC yet (Spotify not ready)",
        )
        val state = ExtensionScanState.Done(
            trackId = "t1",
            attemptId = 12L,
            switchedToId = null,
            summaryReason = null,
            items = listOf(
                ExtensionScanItem("ext1", "Qobuz", 0, ScanStatus.UNCONNECTED, UnconnectedReason.NOT_FOUND, elapsedMs = 150),
            ),
            cancelled = true,
        )

        rule.setContent {
            WhySourceSheetContent(
                trackId = "t1",
                attempt = attempt,
                detected = null,
                scanState = state,
                sourceBusy = null,
                immersive = false,
                accentColor = testAccent,
                onRescan = {},
                onCancel = {},
            )
        }

        rule.onNodeWithText("확장 확인 취소됨").assertIsDisplayed()
        // Raw PlayAttempt lines are collapsed by default.
        rule.onNodeWithText("대체: Spotify: 아직 준비되지 않아 ISRC를 읽지 못함").assertDoesNotExist()
        // Expanding diagnostics reveals them.
        rule.onNodeWithTag("why_source_diagnostics_toggle").performClick()
        rule.onNodeWithText("대체: Spotify: 아직 준비되지 않아 ISRC를 읽지 못함").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun streamOpenFailureSuppressesStaleSwitchedBannerInWhySourceSheet() {
        val attempt = PlayAttempt(
            id = 10L,
            at = 1_000L,
            trackId = "t1",
            title = "Song",
            asked = listOf(PlayAttempt.Ask("qobuz", "found", 120)),
            chosen = "qobuz",
            announced = "FLAC · 16-bit · 44.1 kHz",
            open = PlayAttempt.Open(ok = false, ms = 90, httpStatus = 403, error = "HTTP 403 Forbidden"),
        )
        val staleSwitched = ExtensionScanState.Done(
            trackId = "t1",
            attemptId = 10L,
            switchedToId = "qobuz",
            summaryReason = null,
            items = listOf(
                ExtensionScanItem("qobuz", "Qobuz", 0, ScanStatus.CONNECTED, elapsedMs = 120),
            ),
        )

        rule.setContent {
            WhySourceSheetContent(
                trackId = "t1",
                attempt = attempt,
                detected = null,
                scanState = staleSwitched,
                sourceBusy = null,
                nameOf = { if (it == "qobuz") "Qobuz" else it },
                immersive = false,
                accentColor = testAccent,
                onRescan = {},
                onCancel = {},
            )
        }

        rule.onNodeWithText("Qobuz 연결 완료").assertDoesNotExist()
        rule.onNodeWithText("연결됨").assertDoesNotExist()
        rule.onNodeWithText("연결 가능한 확장 없음: 스트림 요청이 거부됨(만료·차단)").assertIsDisplayed()
        rule.onNodeWithText("스트림 요청이 거부됨(HTTP 403)").assertIsDisplayed()
    }

    @Test
    fun newerAttemptSupersedesOlderSwitchedDoneState() {
        val newerAttempt = PlayAttempt(
            id = 11L,
            at = 2_000L,
            trackId = "t1",
            title = "Song",
            asked = listOf(PlayAttempt.Ask("qobuz", "not-found", 80)),
            chosen = null,
            fallback = "Spotify: no extension had it",
        )
        val oldSwitched = ExtensionScanState.Done(
            trackId = "t1",
            attemptId = 10L,
            switchedToId = "qobuz",
            summaryReason = null,
            items = listOf(ExtensionScanItem("qobuz", "Qobuz", 0, ScanStatus.CONNECTED)),
        )

        rule.setContent {
            WhySourceSheetContent(
                trackId = "t1",
                attempt = newerAttempt,
                detected = null,
                scanState = oldSwitched,
                sourceBusy = null,
                nameOf = { if (it == "qobuz") "Qobuz" else it },
                immersive = false,
                accentColor = testAccent,
                onRescan = {},
                onCancel = {},
            )
        }

        rule.onNodeWithText("Qobuz 연결 완료").assertDoesNotExist()
        rule.onNodeWithText("연결 가능한 확장 없음: 확장에 이 곡이 없음").assertIsDisplayed()
        rule.onNodeWithText("이 곡을 찾지 못함").assertIsDisplayed()
    }

    @Test
    fun cancelledRunningItemsShowSkippedBadgeWithoutNotNeededReason() {
        val state = ExtensionScanState.Done(
            trackId = "t1",
            attemptId = 13L,
            switchedToId = null,
            summaryReason = null,
            items = listOf(
                ExtensionScanItem("ext1", "Qobuz", 0, ScanStatus.UNCONNECTED, UnconnectedReason.NOT_FOUND, elapsedMs = 100),
                ExtensionScanItem("ext2", "Tidal", 1, ScanStatus.SKIPPED, reason = null),
            ),
            cancelled = true,
        )

        rule.setContent {
            WhySourceSheetContent(
                trackId = "t1",
                attempt = null,
                detected = null,
                scanState = state,
                sourceBusy = null,
                immersive = false,
                accentColor = testAccent,
                onRescan = {},
                onCancel = {},
            )
        }

        rule.onNodeWithText("확장 확인 취소됨").assertIsDisplayed()
        rule.onNodeWithText("건너뜀").assertIsDisplayed()
        rule.onNodeWithText("상위 소스가 먼저 연결되어 건너뜀").assertDoesNotExist()
    }

    @Test
    fun pinnedHeaderAndBannerStayDisplayedWhileScrollingLongCardListAtLargeFontScale() {
        val items = (1..12).map { i ->
            ExtensionScanItem(
                extensionId = "ext$i",
                name = "Extension Source Number $i With Long Name",
                orderIndex = i - 1,
                status = ScanStatus.UNCONNECTED,
                reason = UnconnectedReason.NOT_FOUND,
                elapsedMs = 100L * i,
            )
        }
        val state = ExtensionScanState.Done(
            trackId = "t1",
            attemptId = 50L,
            switchedToId = null,
            summaryReason = UnconnectedReason.NOT_FOUND,
            items = items,
        )

        rule.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 1.6f)) {
                WhySourceSheetContent(
                    trackId = "t1",
                    attempt = null,
                    detected = null,
                    scanState = state,
                    sourceBusy = null,
                    immersive = true,
                    accentColor = Color(0xFFFF4F7B),
                    onRescan = {},
                    onCancel = {},
                )
            }
        }

        rule.onNodeWithText("Extension Source Number 12 With Long Name").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("why_source_header").assertIsDisplayed()
        rule.onNodeWithTag("why_source_banner").assertIsDisplayed()
        rule.onNodeWithText("다시 찾기").assertIsDisplayed()
    }

    @Test
    fun qualityExtensionScanSectionShowsChevronMinTouchHeightAndSpinnerDuringScanOrSwitch() {
        val opened = AtomicInteger(0)
        val rescans = AtomicInteger(0)
        val attempt = PlayAttempt(
            id = 20L,
            at = 1_000L,
            trackId = "t1",
            title = "Song",
            asked = listOf(PlayAttempt.Ask("qobuz", "sign-in", 50)),
            chosen = null,
            fallback = "Spotify: no extension had it",
        )

        rule.setContent {
            QualityExtensionScanSection(
                trackId = "t1",
                hasAudioExt = true,
                local = false,
                scanState = ExtensionScanState.Idle,
                sourceBusy = null,
                blockReason = null,
                latestAttempt = attempt,
                immersive = false,
                accentColor = testAccent,
                onOpenWhy = { opened.incrementAndGet() },
                onRescan = { rescans.incrementAndGet() },
                onCancel = {},
            )
        }

        rule.onNodeWithTag("quality_why_row").assertHeightIsAtLeast(48.dp).performClick()
        rule.onNodeWithTag("quality_why_chevron", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("quality_scan_spinner", useUnmergedTree = true).assertDoesNotExist()
        rule.onNodeWithText("미연결: 확장 설정에서 로그인이 필요함").assertIsDisplayed()
        rule.onNodeWithText("다시 찾기").assertIsDisplayed().assertIsEnabled().performClick()
        assertEquals(1, opened.get())
        assertEquals(1, rescans.get())
    }

    @Test
    fun qualityExtensionScanSectionSingleLineRowStillMeets48dpAndShowsSpinnerInSwitching() {
        val cancels = AtomicInteger(0)
        rule.setContent {
            QualityExtensionScanSection(
                trackId = "t1",
                hasAudioExt = true,
                local = true,
                scanState = ExtensionScanState.Switching(
                    trackId = "t1",
                    attemptId = 22L,
                    extensionId = "qobuz",
                    extensionName = "Qobuz",
                    items = emptyList(),
                ),
                sourceBusy = SongPlayer.SourceOp.Switching("t1", "Qobuz"),
                blockReason = null,
                latestAttempt = null,
                immersive = true,
                accentColor = Color(0xFFFF4F7B),
                onOpenWhy = {},
                onRescan = {},
                onCancel = { cancels.incrementAndGet() },
            )
        }

        rule.onNodeWithTag("quality_why_row").assertHeightIsAtLeast(48.dp)
        rule.onNodeWithTag("quality_why_chevron", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("quality_scan_spinner", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("Qobuz에 연결 중…").assertIsDisplayed()
        rule.onNodeWithText("취소").assertIsDisplayed().performClick()
        assertEquals(1, cancels.get())
    }

    @Test
    fun qualityExtensionScanSectionPrioritizesLiveBlockOverStaleDoneScan() {
        val staleNotFound = ExtensionScanState.Done(
            trackId = "t1",
            attemptId = 21L,
            switchedToId = null,
            summaryReason = UnconnectedReason.NOT_FOUND,
            items = emptyList(),
        )

        rule.setContent {
            QualityExtensionScanSection(
                trackId = "t1",
                hasAudioExt = true,
                local = false,
                scanState = staleNotFound,
                sourceBusy = null,
                blockReason = UnconnectedReason.DATA_SAVER,
                latestAttempt = null,
                immersive = false,
                accentColor = testAccent,
                onOpenWhy = {},
                onRescan = {},
                onCancel = {},
            )
        }

        rule.onNodeWithText("미연결: 데이터 절약 모드가 켜져 있음").assertIsDisplayed()
        rule.onNodeWithText("미연결: 확장에 이 곡이 없음").assertDoesNotExist()
    }

    @Test
    fun qualityExtensionScanSectionHidesForEpisodeDownloadOrNoInstalledExtension() {
        assertNull(
            scannableTrackIdForQuality(
                local = false,
                localSpeech = false,
                localScheme = null,
                localLastSegment = null,
                nowPlayingUri = "spotify:episode:ep1",
                isDownloaded = { false },
            ),
        )
        assertNull(
            scannableTrackIdForQuality(
                local = false,
                localSpeech = false,
                localScheme = null,
                localLastSegment = null,
                nowPlayingUri = "spotify:track:dl1",
                isDownloaded = { it == "dl1" },
            ),
        )
        assertNull(
            scannableTrackIdForQuality(
                local = true,
                localSpeech = false,
                localScheme = "file",
                localLastSegment = "local.flac",
                nowPlayingUri = "",
                isDownloaded = { false },
            ),
        )
        assertEquals(
            "t1",
            scannableTrackIdForQuality(
                local = false,
                localSpeech = false,
                localScheme = null,
                localLastSegment = null,
                nowPlayingUri = "spotify:track:t1",
                isDownloaded = { false },
            ),
        )

        rule.setContent {
            QualityExtensionScanSection(
                trackId = "t1",
                hasAudioExt = false,
                local = false,
                scanState = ExtensionScanState.Idle,
                sourceBusy = null,
                blockReason = null,
                latestAttempt = null,
                immersive = false,
                accentColor = testAccent,
                onOpenWhy = {},
                onRescan = {},
                onCancel = {},
            )
        }

        rule.onNodeWithText("이 소스를 선택한 이유").assertDoesNotExist()
        rule.onNodeWithText("다시 찾기").assertDoesNotExist()
    }

    @Test
    fun sourcePickerShowsBusyReasonWhileScanningOrSwitchingInImmersiveAndClassic() {
        val picked = AtomicInteger(0)
        val choicesScanning = SourceChoices(
            ids = listOf("qobuz", SPOTIFY_SOURCE),
            names = mapOf("qobuz" to "Qobuz", SPOTIFY_SOURCE to "Spotify"),
            playing = SPOTIFY_SOURCE,
            lead = null,
            asking = null,
            busyOp = SongPlayer.SourceOp.Scanning("t1"),
        )

        rule.setContent {
            SourcePickerContent(
                c = choicesScanning,
                pick = { picked.incrementAndGet() },
                reset = {},
                immersive = true,
            )
        }

        rule.onNodeWithText("확장을 확인하는 동안에는 소스를 변경할 수 없습니다.").assertIsDisplayed()
        rule.onNodeWithText("Qobuz").performClick()
        assertEquals(0, picked.get())
    }

    @Test
    fun sourcePickerShowsSwitchingReasonInClassicMode() {
        val choicesSwitching = SourceChoices(
            ids = listOf("qobuz", SPOTIFY_SOURCE),
            names = mapOf("qobuz" to "Qobuz", SPOTIFY_SOURCE to "Spotify"),
            playing = SPOTIFY_SOURCE,
            lead = null,
            asking = null,
            busyOp = SongPlayer.SourceOp.Switching("t1", "Qobuz"),
        )

        rule.setContent {
            SourcePickerContent(
                c = choicesSwitching,
                pick = {},
                reset = {},
                immersive = false,
            )
        }

        rule.onNodeWithText("소스를 전환하는 동안에는 변경할 수 없습니다.").assertIsDisplayed()
    }

    @Test
    fun immersiveGroupRowRespectsDisabledState() {
        val clicks = AtomicInteger(0)
        rule.setContent {
            ImmersiveGroupRow(
                title = "Qobuz",
                detail = "지금 재생 중",
                enabled = false,
                onClick = { clicks.incrementAndGet() },
            )
        }

        rule.onNodeWithText("Qobuz").assertIsDisplayed().performClick()
        assertEquals(0, clicks.get())
    }

    @Test
    fun scanUiVisibilityTracksNestedQualityAndWhySheets() {
        assertFalse(SongPlayer.isScanUiVisible())
        SongPlayer.enterScanUi()
        assertTrue(SongPlayer.isScanUiVisible())
        SongPlayer.enterScanUi()
        SongPlayer.leaveScanUi()
        assertTrue(SongPlayer.isScanUiVisible())
        SongPlayer.leaveScanUi()
        assertFalse(SongPlayer.isScanUiVisible())
    }

    @Test
    fun classicSourcePickerDisablesResetButtonWhileBusyAndEnablesWhenIdle() {
        val resets = AtomicInteger(0)
        var busyOp by mutableStateOf<SongPlayer.SourceOp?>(SongPlayer.SourceOp.Scanning("t1"))

        rule.setContent {
            SourcePickerContent(
                c = SourceChoices(
                    ids = listOf("qobuz", SPOTIFY_SOURCE),
                    names = mapOf("qobuz" to "Qobuz", SPOTIFY_SOURCE to "Spotify"),
                    playing = SPOTIFY_SOURCE,
                    lead = "qobuz",
                    asking = null,
                    busyOp = busyOp,
                ),
                pick = {},
                reset = { resets.incrementAndGet() },
                immersive = false,
            )
        }

        rule.onNodeWithText("내 순서로 돌아가기").assertIsDisplayed().assertIsNotEnabled().performClick()
        assertEquals(0, resets.get())

        busyOp = SongPlayer.SourceOp.Switching("t1", "Qobuz")
        rule.waitForIdle()
        rule.onNodeWithText("내 순서로 돌아가기").assertIsDisplayed().assertIsNotEnabled().performClick()
        assertEquals(0, resets.get())

        busyOp = null
        rule.waitForIdle()
        rule.onNodeWithText("내 순서로 돌아가기").assertIsDisplayed().assertIsEnabled().performClick()
        assertEquals(1, resets.get())
    }

    @Test
    fun cancelledSwitchDoneFallsBackToConnectedAttemptWhenStreamOpenedOk() {
        val cancelledState = ExtensionScanState.Done(
            trackId = "t1",
            attemptId = 60L,
            switchedToId = null,
            summaryReason = null,
            items = listOf(ExtensionScanItem("qobuz", "Qobuz", 0, ScanStatus.AVAILABLE)),
            cancelled = true,
        )
        val connectedAttempt = PlayAttempt(
            id = 60L,
            at = 2_000L,
            trackId = "t1",
            title = "Song",
            asked = listOf(PlayAttempt.Ask("qobuz", "found", 75)),
            chosen = "qobuz",
            open = PlayAttempt.Open(ok = true, ms = 90, httpStatus = 200),
        )

        rule.setContent {
            WhySourceSheetContent(
                trackId = "t1",
                attempt = connectedAttempt,
                detected = null,
                scanState = cancelledState,
                sourceBusy = null,
                nameOf = { if (it == "qobuz") "Qobuz" else it },
                immersive = false,
                accentColor = testAccent,
                onRescan = {},
                onCancel = {},
            )
        }

        rule.onNodeWithText("확장 확인 취소됨").assertDoesNotExist()
        rule.onNodeWithText("Qobuz").assertIsDisplayed()
        rule.onNodeWithText("연결됨").assertIsDisplayed()
        rule.onNodeWithText("사용 가능").assertDoesNotExist()
    }

    @Test
    fun localizeEngineDetailRecomputesWhenNameOfChanges() {
        var nameOf by mutableStateOf<(String) -> String>({ id -> if (id == "ext2") "Old Name" else id })
        var rendered: String? = null

        rule.setContent {
            rendered = localizeEngineDetail("replaced by ext2", nameOf = nameOf)
        }

        assertEquals("Old Name 사용으로 비활성화됨", rendered)

        nameOf = { id -> if (id == "ext2") "New Name" else id }
        rule.waitForIdle()
        assertEquals("New Name 사용으로 비활성화됨", rendered)
    }
}
