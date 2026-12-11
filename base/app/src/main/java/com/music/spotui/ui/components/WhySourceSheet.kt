package com.music.spotui.ui.components

import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.myspoti.engine.R
import app.myspoti.extensions.PlayAttempt
import com.music.spotui.di.SongPlayer
import com.music.spotui.extensions.EngineDetail
import com.music.spotui.extensions.ExtensionScan
import com.music.spotui.extensions.ExtensionScanItem
import com.music.spotui.extensions.ExtensionScanState
import com.music.spotui.extensions.Extensions
import com.music.spotui.extensions.ScanStatus
import com.music.spotui.extensions.UnconnectedReason
import com.music.spotui.ui.immersive.Immersive
import com.music.spotui.ui.navigation.isImmersive
import com.music.spotui.ui.theme.AppAccent
import com.music.spotui.ui.theme.AppMuted
import com.music.spotui.ui.theme.AppText
import com.music.spotui.ui.theme.tone

/** One-tap quick action offered for actionable unconnected reasons in [WhySourceSheet]. */
sealed interface ScanQuickAction {
    data class OpenExtension(val extensionId: String) : ScanQuickAction
    data object OpenExtensions : ScanQuickAction
    data object OpenSourceOrder : ScanQuickAction
    data object DisableDataSaver : ScanQuickAction
}

private data class QuickActionSpec(
    @StringRes val labelRes: Int,
    val action: ScanQuickAction,
)

private class WhySheetPalette(
    val immersive: Boolean,
    val accent: Color,
    val text: Color,
    val muted: Color,
    val tertiary: Color,
    val cardBg: Color,
    val cardShape: Shape,
    val errorColor: Color,
    val separator: Color,
)

@Composable
private fun rememberWhySheetPalette(immersive: Boolean, accentColor: Color): WhySheetPalette {
    val classicCardBg = if (immersive) Color.Transparent else tone(0xFF333333)
    return remember(immersive, accentColor, classicCardBg) {
        if (immersive) {
            WhySheetPalette(
                immersive = true,
                accent = accentColor,
                text = Immersive.Text,
                muted = Immersive.TextSecondary,
                tertiary = Immersive.TextTertiary,
                cardBg = Immersive.Raised.copy(alpha = 0.92f),
                cardShape = Immersive.Card,
                errorColor = Immersive.Destructive,
                separator = Immersive.Separator,
            )
        } else {
            WhySheetPalette(
                immersive = false,
                accent = accentColor,
                text = AppText,
                muted = AppMuted,
                tertiary = AppMuted,
                cardBg = classicCardBg,
                cardShape = RoundedCornerShape(10.dp),
                errorColor = Color(0xFFE57373),
                separator = AppMuted.copy(alpha = 0.20f),
            )
        }
    }
}

/**
 * "Why this source?": live view of [SongPlayer.scanState] and the latest [PlayAttempt] for [trackId].
 * Supports triggering a manual batch rescan, cancelling an in-progress scan, taking one-tap actions
 * on actionable reasons, and inspecting collapsible diagnostics with masked URLs.
 */
@Composable
internal fun rememberScanBlockReason(): UnconnectedReason? {
    val dataSaver = com.music.spotui.data.DataSaver.active
    val remote = SongPlayer.activeDevice.value
    val castDevice = com.music.spotui.cast.CastPlayback.device.value
    val castConnecting = com.music.spotui.cast.CastPlayback.connecting.value
    val jamSession = if (app.myspoti.host.android.MyspotiRuntime.isStarted) {
        app.myspoti.host.android.MyspotiRuntime.api.jam.session.collectAsState().value
    } else {
        null
    }
    return remember(dataSaver, remote, castDevice, castConnecting, jamSession) {
        SongPlayer.scanBlockReason()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WhySourceSheet(
    trackId: String,
    detected: String?,
    onAction: ((ScanQuickAction) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    DisposableEffect(Unit) {
        SongPlayer.enterScanUi()
        onDispose { SongPlayer.leaveScanUi() }
    }
    val immersive = isImmersive()
    val scanState by SongPlayer.scanState.collectAsState()
    val sourceBusy by SongPlayer.sourceBusy.collectAsState()
    val attemptTick by Extensions.attemptTick.collectAsState()
    val registry by Extensions.registry.collectAsState()
    val sessionSource by Extensions.sessionSource.collectAsState()
    val blockReason = rememberScanBlockReason()
    val attempt = remember(trackId, attemptTick) { Extensions.attempts.latestAny(trackId) }
    val excluded = remember(registry, sessionSource) { Extensions.excludedAudioScanItems() }
    val nameOf = remember(registry) { { id: String -> registry.find(id)?.name ?: id } }
    val handleAction: (ScanQuickAction) -> Unit = onAction ?: { action ->
        when (action) {
            is ScanQuickAction.OpenExtension -> {
                onDismiss()
                com.music.spotui.ui.navigation.PlayerSheet.close()
                DownloadAsk.openRoute.tryEmit(com.music.spotui.ui.screens.installedRoute(action.extensionId))
            }
            ScanQuickAction.OpenExtensions -> {
                onDismiss()
                com.music.spotui.ui.navigation.PlayerSheet.close()
                DownloadAsk.openRoute.tryEmit(com.music.spotui.ui.navigation.Routes.Extensions.route)
            }
            ScanQuickAction.OpenSourceOrder -> {
                onDismiss()
                com.music.spotui.ui.navigation.PlayerSheet.close()
                DownloadAsk.openRoute.tryEmit(com.music.spotui.ui.navigation.Routes.Settings.route)
            }
            ScanQuickAction.DisableDataSaver -> com.music.spotui.data.DataSaver.set(false)
        }
    }

    LaunchedEffect(trackId, detected, attempt?.id) {
        if (detected != null && attempt != null && attempt.detected != detected) {
            Extensions.noteAttempt(trackId) { it.copy(detected = detected) }
        }
    }

    LookSheet(onDismissRequest = onDismiss, containerColor = if (immersive) Immersive.Raised else tone(0xFF282828)) {
        WhySourceSheetContent(
            trackId = trackId,
            attempt = attempt,
            detected = detected,
            scanState = scanState,
            sourceBusy = sourceBusy,
            blockReason = blockReason,
            extraExcluded = excluded,
            nameOf = nameOf,
            immersive = immersive,
            accentColor = if (immersive) Immersive.Accent else AppAccent,
            onRescan = SongPlayer::scanAudioSources,
            onCancel = { SongPlayer.cancelAudioScan() },
            onAction = handleAction,
        )
    }
}

@Composable
internal fun WhySourceSheetContent(
    trackId: String,
    attempt: PlayAttempt?,
    detected: String?,
    scanState: ExtensionScanState,
    sourceBusy: SongPlayer.SourceOp?,
    blockReason: UnconnectedReason? = null,
    extraExcluded: List<ExtensionScanItem> = emptyList(),
    nameOf: (String) -> String = { it },
    immersive: Boolean = isImmersive(),
    accentColor: Color = if (immersive) Immersive.Accent else AppAccent,
    onRescan: () -> Unit,
    onCancel: () -> Unit,
    onAction: ((ScanQuickAction) -> Unit)? = null,
) {
    val palette = rememberWhySheetPalette(immersive = immersive, accentColor = accentColor)
    val activeScan = (scanState as? ExtensionScanState.Scanning)?.takeIf { it.trackId == trackId }
    val switchingScan = (scanState as? ExtensionScanState.Switching)?.takeIf { it.trackId == trackId }
    val inFlight = activeScan != null || switchingScan != null
    val rawDoneScan = (scanState as? ExtensionScanState.Done)?.takeIf { it.trackId == trackId }
    val doneScan = remember(rawDoneScan, attempt, blockReason) {
        ExtensionScan.effectiveDoneScan(rawDoneScan, attempt, blockReason)
    }
    val displayItems = remember(activeScan, switchingScan, doneScan, attempt, extraExcluded, nameOf) {
        when {
            activeScan != null -> activeScan.items
            switchingScan != null -> switchingScan.items
            doneScan != null && doneScan.items.isNotEmpty() -> doneScan.items
            attempt != null -> ExtensionScan.fromPlayAttempt(attempt, nameOf, extraExcluded)
            else -> extraExcluded
        }
    }
    val displaySummary = remember(inFlight, blockReason, doneScan, attempt, extraExcluded, nameOf) {
        when {
            inFlight -> null
            blockReason != null -> blockReason
            doneScan != null -> doneScan.summaryReason
            attempt != null -> ExtensionScan.summaryOf(attempt, nameOf, extraExcluded)
            else -> null
        }
    }
    val diagnosticItems = remember(displayItems) {
        displayItems.filter { it.elapsedMs > 0L || !it.detail.isNullOrBlank() || it.httpStatus != null }
    }
    var diagnosticsExpanded by remember(trackId) { mutableStateOf(false) }

    Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 16.dp)) {
        // Pinned header: title + primary scan/cancel action always remain reachable while scrolling.
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("why_source_header")
                .padding(start = 20.dp, end = 12.dp, top = 8.dp, bottom = 4.dp),
        ) {
            Text(
                stringResource(R.string.why_source_title),
                color = palette.text,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            if (inFlight) {
                TextButton(onClick = onCancel) {
                    Text(
                        stringResource(R.string.extensions_cancel),
                        color = palette.accent,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            } else {
                val enabled = sourceBusy == null
                TextButton(onClick = onRescan, enabled = enabled) {
                    Text(
                        stringResource(R.string.ext_scan_search_again),
                        color = if (enabled) palette.accent else palette.tertiary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }

        // Pinned status / progress / switching / summary banner.
        when {
            activeScan != null -> InFlightBanner(
                text = if (activeScan.total > 0) {
                    stringResource(R.string.ext_scan_progress, activeScan.done, activeScan.total)
                } else {
                    stringResource(R.string.ext_scan_progress_preparing)
                },
                palette = palette,
            )
            switchingScan != null -> InFlightBanner(
                text = stringResource(R.string.ext_scan_switching, switchingScan.extensionName),
                palette = palette,
            )
            blockReason != null -> Banner(
                text = stringResource(R.string.ext_scan_none_available, summaryReasonText(blockReason)),
                accent = false,
                palette = palette,
                cta = bannerQuickAction(blockReason, displayItems, onAction),
                onAction = onAction,
            )
            doneScan?.cancelled == true -> Banner(
                text = stringResource(R.string.ext_scan_cancelled),
                accent = false,
                palette = palette,
            )
            doneScan?.switchedToId != null -> Banner(
                text = stringResource(R.string.ext_scan_switched, nameOf(doneScan.switchedToId)),
                accent = true,
                palette = palette,
            )
            displaySummary != null -> Banner(
                text = stringResource(R.string.ext_scan_none_available, summaryReasonText(displaySummary)),
                accent = false,
                palette = palette,
                cta = bannerQuickAction(displaySummary, displayItems, onAction),
                onAction = onAction,
            )
        }

        if (displayItems.isEmpty() && attempt == null && !inFlight && doneScan == null && blockReason == null) {
            Line(stringResource(R.string.why_source_none), color = palette.muted)
            return
        }

        // Only the extension cards and collapsible diagnostics scroll inside the sheet.
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState())
                .testTag("why_source_scroll_body"),
        ) {
            if (displayItems.isNotEmpty()) {
                Head(stringResource(R.string.why_source_asked), color = palette.text)
                displayItems.forEach { item ->
                    ScanItemCard(item = item, palette = palette, nameOf = nameOf, onAction = onAction)
                }
            }

            if (!inFlight && (attempt != null || diagnosticItems.isNotEmpty())) {
                HorizontalDivider(
                    color = palette.separator,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("why_source_diagnostics_toggle")
                        .clickable { diagnosticsExpanded = !diagnosticsExpanded }
                        .padding(horizontal = 20.dp, vertical = 10.dp),
                ) {
                    Text(
                        stringResource(R.string.why_source_diagnostics),
                        color = palette.muted,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = if (diagnosticsExpanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                        contentDescription = null,
                        tint = palette.muted,
                        modifier = Modifier.size(20.dp),
                    )
                }
                if (diagnosticsExpanded) {
                    diagnosticItems.forEach { item ->
                        val parts = buildList {
                            add(item.name)
                            if (item.elapsedMs > 0L) add("${item.elapsedMs} ms")
                            item.httpStatus?.let { add(stringResource(R.string.why_source_http, it)) }
                            val detailShown = localizeEngineDetail(item.detail, nameOf)
                                ?: item.detail?.trim()?.takeIf { it.isNotEmpty() }?.let(PlayAttempt::maskText)
                            if (!detailShown.isNullOrBlank()) add(detailShown)
                        }
                        Line(parts.joinToString(" · "), color = palette.muted)
                    }
                    if (attempt != null) {
                        val note = rememberNotes(nameOf)
                        Line(
                            attempt.chosen?.let { stringResource(R.string.why_source_chosen, nameOf(it)) }
                                ?: stringResource(R.string.why_source_none_chosen),
                            color = palette.text,
                        )
                        attempt.open?.let { o ->
                            val http = o.httpStatus?.let { " · " + stringResource(R.string.why_source_http, it) } ?: ""
                            Line(
                                if (o.ok) stringResource(R.string.why_source_open_ok, o.ms) + http
                                else stringResource(R.string.why_source_open_failed, o.ms, PlayAttempt.maskText(o.error ?: "?")) + http,
                                color = palette.text,
                            )
                        }
                        attempt.announced?.let { Line(stringResource(R.string.why_source_announced, it), color = palette.text) }
                        attempt.sourceQuality?.let { q ->
                            attempt.chosen?.let { Line(stringResource(R.string.why_source_ext_quality, q, nameOf(it)), color = palette.text) }
                        }
                        (detected ?: attempt.detected)?.let { Line(stringResource(R.string.why_source_detected, it), color = palette.text) }
                        attempt.fallback?.let { Line(stringResource(R.string.why_source_fallback, note(PlayAttempt.maskText(it))), color = palette.muted) }
                        attempt.error?.let { Line(stringResource(R.string.why_source_error, PlayAttempt.maskText(it)), color = palette.muted) }
                    }
                }
            }
        }
    }
}

@Composable
private fun InFlightBanner(text: String, palette: WhySheetPalette) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("why_source_banner")
            .padding(horizontal = 20.dp, vertical = 8.dp),
    ) {
        CircularProgressIndicator(color = palette.accent, strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(10.dp))
        Text(
            text = text,
            color = palette.text,
            fontSize = 14.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun Banner(
    text: String,
    accent: Boolean,
    palette: WhySheetPalette,
    cta: QuickActionSpec? = null,
    onAction: ((ScanQuickAction) -> Unit)? = null,
) {
    val bg = if (accent) palette.accent.copy(alpha = if (palette.immersive) 0.18f else 0.16f) else palette.cardBg
    val fg = if (accent) palette.accent else palette.text
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("why_source_banner")
            .padding(horizontal = 20.dp, vertical = 6.dp)
            .clip(palette.cardShape)
            .background(bg)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Text(
            text = text,
            color = fg,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
        )
        if (cta != null && onAction != null) {
            TextButton(
                onClick = { onAction(cta.action) },
                contentPadding = PaddingValues(horizontal = 0.dp, vertical = 2.dp),
                modifier = Modifier.heightIn(min = 36.dp),
            ) {
                Text(
                    stringResource(cta.labelRes),
                    color = palette.accent,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
private fun ScanItemCard(
    item: ExtensionScanItem,
    palette: WhySheetPalette,
    nameOf: (String) -> String,
    onAction: ((ScanQuickAction) -> Unit)?,
) {
    val badgeColor = when (item.status) {
        ScanStatus.CONNECTED -> palette.accent
        ScanStatus.AVAILABLE -> palette.accent
        ScanStatus.RUNNING -> palette.text
        ScanStatus.UNCONNECTED -> palette.errorColor
        ScanStatus.SKIPPED -> palette.muted
    }
    val cta = if (onAction != null) quickActionForReason(item.reason, item.extensionId) else null
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 4.dp)
            .clip(palette.cardShape)
            .background(palette.cardBg)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                item.name,
                color = palette.text,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                statusBadgeText(item.status),
                color = badgeColor,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                softWrap = false,
            )
        }
        val subtitle = when {
            item.reason != null -> itemReasonText(item, nameOf)
            !item.announcedQuality.isNullOrBlank() -> item.announcedQuality
            else -> null
        }
        if (!subtitle.isNullOrBlank()) {
            Text(
                subtitle,
                color = palette.muted,
                fontSize = 13.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        if (cta != null && onAction != null) {
            TextButton(
                onClick = { onAction(cta.action) },
                contentPadding = PaddingValues(horizontal = 0.dp, vertical = 2.dp),
                modifier = Modifier.heightIn(min = 36.dp),
            ) {
                Text(
                    stringResource(cta.labelRes),
                    color = palette.accent,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

private fun quickActionForReason(reason: UnconnectedReason?, extensionId: String?): QuickActionSpec? = when (reason) {
    UnconnectedReason.SIGN_IN_REQUIRED -> QuickActionSpec(
        R.string.extension_sign_in,
        if (extensionId != null) ScanQuickAction.OpenExtension(extensionId) else ScanQuickAction.OpenExtensions,
    )
    UnconnectedReason.INACTIVE, UnconnectedReason.DISABLED -> QuickActionSpec(
        R.string.ext_cta_extension_settings,
        if (extensionId != null) ScanQuickAction.OpenExtension(extensionId) else ScanQuickAction.OpenExtensions,
    )
    UnconnectedReason.BELOW_SPOTIFY -> QuickActionSpec(
        R.string.ext_cta_change_order,
        ScanQuickAction.OpenSourceOrder,
    )
    UnconnectedReason.DATA_SAVER -> QuickActionSpec(
        R.string.ext_cta_disable_data_saver,
        ScanQuickAction.DisableDataSaver,
    )
    else -> null
}

/**
 * Provides a banner-level CTA when the summary reason is actionable and no card already presents
 * the same actionable CTA (e.g. DATA_SAVER global block or empty card list).
 */
private fun bannerQuickAction(
    summary: UnconnectedReason,
    items: List<ExtensionScanItem>,
    onAction: ((ScanQuickAction) -> Unit)?,
): QuickActionSpec? {
    if (onAction == null) return null
    val effectiveReason = when {
        summary == UnconnectedReason.NO_AUDIO_SOURCE_ON && items.none { it.reason == UnconnectedReason.DISABLED } ->
            UnconnectedReason.DISABLED
        items.any { it.reason == summary } -> return null
        else -> summary
    }
    val targetExtId = items.firstOrNull { it.reason == effectiveReason }?.extensionId
    return quickActionForReason(effectiveReason, targetExtId)
}

@Composable
private fun statusBadgeText(status: ScanStatus): String = stringResource(
    when (status) {
        ScanStatus.RUNNING -> R.string.ext_scan_status_running
        ScanStatus.CONNECTED -> R.string.ext_scan_status_connected
        ScanStatus.AVAILABLE -> R.string.ext_scan_status_available
        ScanStatus.UNCONNECTED -> R.string.ext_scan_status_unconnected
        ScanStatus.SKIPPED -> R.string.ext_scan_status_skipped
    },
)

/** Localizes known engine-generated English detail strings; returns null for unknown third-party text. */
@Composable
internal fun localizeEngineDetail(raw: String?, nameOf: (String) -> String = { it }): String? {
    val res = LocalContext.current.resources
    return remember(res, raw, nameOf) { formatEngineDetail(res, raw, nameOf) }
}

private fun formatEngineDetail(res: Resources, raw: String?, nameOf: (String) -> String): String? {
    return when (val parsed = ExtensionScan.parseEngineDetail(raw)) {
        null, EngineDetail.NoDetail -> null
        is EngineDetail.CooldownLeft -> {
            val labelRes = when (parsed.reasonKey) {
                "rate-limited" -> R.string.outcome_rate_limited
                "server-down" -> R.string.outcome_server_down
                else -> R.string.outcome_network
            }
            res.getString(R.string.ext_detail_cooldown_left, res.getString(labelRes), parsed.seconds)
        }
        EngineDetail.NotRunning -> res.getString(R.string.ext_detail_not_running)
        EngineDetail.BusyEarlier -> res.getString(R.string.ext_detail_busy_earlier)
        EngineDetail.ReportedFailure -> res.getString(R.string.ext_detail_reported_failure)
        EngineDetail.ConflictKept -> res.getString(R.string.ext_detail_conflict_kept)
        is EngineDetail.ReplacedBy -> res.getString(R.string.ext_detail_replaced_by, nameOf(parsed.extensionId))
        EngineDetail.FailedRepeatedly -> res.getString(R.string.ext_detail_failed_repeatedly)
        EngineDetail.FaultTurnedOff -> res.getString(R.string.ext_detail_fault_turned_off)
    }
}

/** Localized per-extension reason line covering all 24 [UnconnectedReason] values. */
@Composable
internal fun itemReasonText(item: ExtensionScanItem, nameOf: (String) -> String = { it }): String {
    val reason = item.reason ?: return ""
    val localizedDetail = localizeEngineDetail(item.detail, nameOf)
    return when (reason) {
        UnconnectedReason.DATA_SAVER -> stringResource(R.string.ext_reason_data_saver)
        UnconnectedReason.OFFLINE -> stringResource(R.string.ext_reason_offline)
        UnconnectedReason.REMOTE_DEVICE -> stringResource(R.string.ext_reason_remote_device)
        UnconnectedReason.CAST_ACTIVE -> stringResource(R.string.ext_reason_cast_active)
        UnconnectedReason.JAM_MEMBER -> stringResource(R.string.ext_reason_jam_member)
        UnconnectedReason.NO_AUDIO_SOURCE_ON -> stringResource(R.string.ext_reason_no_audio_source_on)
        UnconnectedReason.NO_ISRC_NOT_READY -> stringResource(R.string.ext_reason_no_isrc_not_ready)
        UnconnectedReason.STARTING -> stringResource(R.string.ext_reason_starting)
        UnconnectedReason.DISABLED -> if (localizedDetail != null) stringResource(R.string.ext_reason_disabled_detail, localizedDetail) else stringResource(R.string.ext_reason_disabled)
        UnconnectedReason.BELOW_SPOTIFY -> stringResource(R.string.ext_reason_below_spotify)
        UnconnectedReason.INACTIVE -> if (localizedDetail != null) stringResource(R.string.ext_reason_inactive_detail, localizedDetail) else stringResource(R.string.ext_reason_inactive)
        UnconnectedReason.COOLDOWN -> if (localizedDetail != null) stringResource(R.string.ext_reason_cooldown_detail, localizedDetail) else stringResource(R.string.ext_reason_cooldown)
        UnconnectedReason.RECENT_MISS -> stringResource(R.string.ext_reason_recent_miss)
        UnconnectedReason.NOT_NEEDED -> stringResource(R.string.ext_reason_not_needed)
        UnconnectedReason.NOT_FOUND -> stringResource(R.string.ext_reason_not_found)
        UnconnectedReason.SIGN_IN_REQUIRED -> stringResource(R.string.ext_reason_sign_in)
        UnconnectedReason.RATE_LIMITED -> stringResource(R.string.ext_reason_rate_limited)
        UnconnectedReason.QUALITY_UNAVAILABLE -> stringResource(R.string.ext_reason_quality_unavailable)
        UnconnectedReason.SERVER_DOWN -> stringResource(R.string.ext_reason_server_down)
        UnconnectedReason.NETWORK_OR_TIMEOUT -> stringResource(R.string.ext_reason_network_or_timeout)
        UnconnectedReason.BUSY -> stringResource(R.string.ext_reason_busy)
        UnconnectedReason.EXTENSION_ERROR -> if (localizedDetail != null) stringResource(R.string.ext_reason_extension_error_detail, localizedDetail) else stringResource(R.string.ext_reason_extension_error)
        UnconnectedReason.STREAM_REFUSED -> item.httpStatus?.let { stringResource(R.string.ext_reason_stream_refused_http, it) } ?: stringResource(R.string.ext_reason_stream_refused)
        UnconnectedReason.STREAM_OPEN_FAILED -> stringResource(R.string.ext_reason_stream_open_failed)
    }
}

/** String resource ID for the representative summary reason covering all 24 [UnconnectedReason] values. */
@StringRes
internal fun summaryReasonRes(reason: UnconnectedReason): Int = when (reason) {
    UnconnectedReason.DATA_SAVER -> R.string.ext_summary_data_saver
    UnconnectedReason.OFFLINE -> R.string.ext_summary_offline
    UnconnectedReason.REMOTE_DEVICE -> R.string.ext_summary_remote_device
    UnconnectedReason.CAST_ACTIVE -> R.string.ext_summary_cast_active
    UnconnectedReason.JAM_MEMBER -> R.string.ext_summary_jam_member
    UnconnectedReason.NO_AUDIO_SOURCE_ON, UnconnectedReason.DISABLED -> R.string.ext_summary_no_audio_source_on
    UnconnectedReason.NO_ISRC_NOT_READY -> R.string.ext_summary_no_isrc_not_ready
    UnconnectedReason.STARTING -> R.string.ext_summary_starting
    UnconnectedReason.BELOW_SPOTIFY -> R.string.ext_summary_below_spotify
    UnconnectedReason.INACTIVE -> R.string.ext_summary_inactive
    UnconnectedReason.COOLDOWN -> R.string.ext_summary_cooldown
    UnconnectedReason.RECENT_MISS -> R.string.ext_summary_recent_miss
    UnconnectedReason.NOT_NEEDED, UnconnectedReason.NOT_FOUND -> R.string.ext_summary_not_found
    UnconnectedReason.SIGN_IN_REQUIRED -> R.string.ext_summary_sign_in
    UnconnectedReason.RATE_LIMITED -> R.string.ext_summary_rate_limited
    UnconnectedReason.QUALITY_UNAVAILABLE -> R.string.ext_summary_quality_unavailable
    UnconnectedReason.SERVER_DOWN -> R.string.ext_summary_server_down
    UnconnectedReason.NETWORK_OR_TIMEOUT -> R.string.ext_summary_network_or_timeout
    UnconnectedReason.BUSY -> R.string.ext_summary_busy
    UnconnectedReason.EXTENSION_ERROR -> R.string.ext_summary_extension_error
    UnconnectedReason.STREAM_REFUSED -> R.string.ext_summary_stream_refused
    UnconnectedReason.STREAM_OPEN_FAILED -> R.string.ext_summary_stream_open_failed
}

/** Localized representative summary reason covering all 24 [UnconnectedReason] values. */
@Composable
internal fun summaryReasonText(reason: UnconnectedReason): String = stringResource(summaryReasonRes(reason))

/** The engine's fixed English notes, as Extensions and ExtensionAudio write them; its log keeps the English. */
private val NOTES = mapOf(
    "picked in the player for this session" to R.string.why_note_picked,
    "the song goes on where it played" to R.string.why_note_goes_on,
    "Spotify: no extension had it under a minute ago, not asked again" to R.string.why_note_recent_miss,
    "Spotify: no source to ask" to R.string.why_note_no_source,
    "Spotify: no extension had it" to R.string.why_note_none_had,
    "asked the extensions again: its address was refused (expired or gone)" to R.string.why_note_refused,
    "not needed: another source answered first" to R.string.why_note_not_needed,
    "Spotify: no ISRC yet (Spotify not ready)" to R.string.why_note_no_isrc,
    "disabled" to R.string.why_note_disabled,
    "below Spotify" to R.string.why_note_below_spotify,
    "still starting" to R.string.why_note_starting,
    "manual scan cancelled" to R.string.why_note_scan_cancelled,
)
private val PREFIXED = mapOf(
    "set aside: " to R.string.why_note_set_aside,
    "inactive: " to R.string.why_note_inactive,
    "disabled: " to R.string.why_note_disabled_detail,
    "busy: " to R.string.why_note_busy,
)

/** Shows a note ("a; b" parts) in the app's language where it is one of the engine's fixed ones; an extension's own text as it is. */
@Composable
private fun rememberNotes(nameOf: (String) -> String = { it }): (String) -> String {
    val res = LocalContext.current.resources
    return remember(res, nameOf) {
        { text ->
            text.split("; ").joinToString("; ") { part ->
                NOTES[part]?.let(res::getString)
                    ?: PREFIXED.entries.firstOrNull { part.startsWith(it.key) }?.let { entry ->
                        val rest = part.removePrefix(entry.key)
                        if (entry.key == "inactive: " && ExtensionScan.parseEngineDetail(rest) == EngineDetail.NoDetail) {
                            res.getString(R.string.ext_reason_inactive)
                        } else {
                            val localizedRest = formatEngineDetail(res, rest, nameOf) ?: rest
                            res.getString(entry.value, localizedRest)
                        }
                    }
                    ?: formatEngineDetail(res, part, nameOf)
                    ?: part
            }
        }
    }
}

@Composable
private fun Head(text: String, color: Color) = Text(
    text,
    color = color,
    fontSize = 15.sp,
    fontWeight = FontWeight.Bold,
    modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 2.dp),
)

@Composable
private fun Line(text: String, color: Color) = Text(
    text,
    color = color,
    fontSize = 14.sp,
    modifier = Modifier.padding(horizontal = 20.dp, vertical = 3.dp),
)

/** What the player's decoder reported ("audio/flac · 44.1 kHz · 2 ch"), or null: its input, not proof of a bit-perfect output. */
fun detectedLabel(f: androidx.media3.common.Format?): String? {
    f ?: return null
    val parts = listOfNotNull(
        f.sampleMimeType ?: f.codecs,
        f.sampleRate.takeIf { it > 0 }?.let { r -> if (r % 1000 == 0) "${r / 1000} kHz" else "%.1f kHz".format(java.util.Locale.US, r / 1000.0) },
        f.channelCount.takeIf { it > 0 }?.let { "$it ch" },
        f.bitrate.takeIf { it > 0 }?.let { "${it / 1000} kbit/s" },
    )
    return parts.joinToString(" · ").ifBlank { null }
}
