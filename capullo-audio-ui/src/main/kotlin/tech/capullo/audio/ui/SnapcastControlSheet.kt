package tech.capullo.audio.ui

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Hearing
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.QrCode
import androidx.compose.material.icons.filled.SettingsBackupRestore
import androidx.compose.material.icons.filled.VolumeDown
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import tech.capullo.audio.calibration.LevelReport
import tech.capullo.audio.snapcast.Group
import tech.capullo.audio.snapcast.deviceState
import tech.capullo.audio.snapcast.isLocal
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt

private enum class KnobMode { LATENCY, VOLUME }

/** A speaker played alone ([SnapcastControlSheet]'s solo), and every mute as it was before. */
private data class Solo(val id: String, val mutedBefore: Map<String, Boolean>)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun SnapcastControlSheet(
    groups: List<Group>,
    snapclientChannel: String = "stereo",
    onClientVolumeChange: (clientId: String, muted: Boolean, percent: Int) -> Unit,
    onClientLatencyChange: (clientId: String, latencyMs: Int) -> Unit = { _, _ -> },
    onSetChannel: (String) -> Unit = {},
    onChangeClientChannel: (clientId: String, channel: String) -> Unit = { _, _ -> },
    isBroadcaster: Boolean = false,
    // The QR button that invites listeners. A device that only listens has no station of its own
    // to invite anyone to, so it follows [isBroadcaster]. An app whose broadcaster has neither
    // reset nor lock leaves [isBroadcaster] false and passes this while it broadcasts.
    showInvite: Boolean = isBroadcaster,
    isStreamLocked: Boolean = false,
    onToggleStreamLock: () -> Unit = {},
    // This device's own snapclient id. When the stream is locked and this device is NOT the
    // broadcaster, every card except this one is read-only (a non-server client may only touch
    // its own row). Empty string ⇒ unknown ⇒ nothing is treated as "self".
    localClientId: String = "",
    // Broadcaster-only reset. Short press resets THIS device (own snapclient → stereo/100/0 and
    // clears its persisted spatial role); long press resets EVERY connected client.
    onResetSelf: () -> Unit = {},
    onResetAll: () -> Unit = {},
    // Mic sync calibration (null hides the button). Records the room, cross-correlates against the
    // PCM being played, and trims each client's latency automatically. NOT broadcaster-only: a
    // client can run it too, and measuring from where someone actually listens is the point of
    // doing so. Pass null when this device cannot obtain reference PCM.
    onCalibrateSync: (() -> Unit)? = null,
    calibrationRunning: Boolean = false,
    // Long press on the calibrate button: "Start fresh" after a confirmation ([StartFreshDialog]).
    // Null: the long press does nothing.
    onStartFresh: (() -> Unit)? = null,
    // The line under the buttons: [calibrationStatusText] of the calibration's state.
    calibrationStatus: String = "",
    // What the last ultrasound run heard of each speaker's level at this phone: a line on each
    // card while the volumes it was made at hold ([LevelReport.cardText]). Null: no line.
    levelReport: LevelReport? = null,
    httpPort: Int = 1680,
    // Broadcaster's public (tunnel) link, shown by the QR dialog's Cloudflare chip.
    publicLink: PublicLinkState = PublicLinkState.Off,
    // Turns that link on or off; picking the Cloudflare chip is what calls it. Pass it only
    // while this device is broadcasting and the app ships a tunnel; null offers no chip.
    onSetPublicLink: ((Boolean) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val connectedClients = remember(groups) {
        groups.flatMap { it.clients }.filter { it.connected }
    }

    // Solo: one speaker alone, to hear it by ear. Every mute as it was when it began comes back
    // on a second tap and when the sheet closes, also for a client that dropped meanwhile (the
    // server keeps its mute for when it comes back); another card's solo moves it there. Not
    // while a calibration runs, which owns the mutes then, and a calibration waits for it to end.
    var solo by remember { mutableStateOf<Solo?>(null) }
    val knownClients by rememberUpdatedState(groups.flatMap { it.clients })
    val sendVolume by rememberUpdatedState(onClientVolumeChange)
    fun soloOn(id: String) {
        val before = solo?.mutedBefore ?: connectedClients.associate { it.id to it.config.volume.muted }
        // Mutes first: never a second speaker on beside the one alone.
        connectedClients.sortedBy { it.id == id }.forEach { sendVolume(it.id, it.id != id, it.config.volume.percent) }
        solo = Solo(id, before)
    }
    fun soloOff() {
        val ended = solo ?: return
        solo = null
        knownClients.filter { it.id in ended.mutedBefore }
            .sortedBy { ended.mutedBefore[it.id] == false }
            .forEach { sendVolume(it.id, ended.mutedBefore.getValue(it.id), it.config.volume.percent) }
    }
    DisposableEffect(Unit) { onDispose { soloOff() } }
    // A run started elsewhere (the rig's hook) journals the mutes it finds and puts them back
    // itself; a restore after it would undo that.
    LaunchedEffect(calibrationRunning) { if (calibrationRunning) solo = null }
    val soloAllowed = connectedClients.size > 1 && !calibrationRunning && !(isStreamLocked && !isBroadcaster)
    val sheetState = rememberModalBottomSheetState()
    // When a 3rd client connects (second row), expand the sheet so both rows are
    // immediately visible without the user needing to drag up manually.
    // Never auto-collapses - user can drag down, but new arrivals won't shrink it.
    LaunchedEffect(connectedClients.size) {
        if (connectedClients.size > 2) sheetState.expand()
    }

    var showQr by remember { mutableStateOf(false) }
    if (showQr) {
        val ips = remember { usefulLocalIps() }
        ListenQrDialog(
            ips = ips,
            httpPort = httpPort,
            publicLink = publicLink,
            onSetPublicLink = onSetPublicLink,
            onDismiss = { showQr = false },
        )
    }

    var confirmStartFresh by remember { mutableStateOf(false) }
    if (confirmStartFresh && onStartFresh != null) {
        StartFreshDialog(onConfirm = onStartFresh, onDismiss = { confirmStartFresh = false })
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        // Darken the backdrop to match the web player's snapcontrol overlay
        // (`.mbg { background: rgba(0,0,0,.65) }`). The M3 default scrim is much
        // lighter; the callers additionally blur their own content behind the sheet
        // (web `backdrop-filter: blur`), which the sheet's own window can't reach.
        scrimColor = Color.Black.copy(alpha = 0.6f),
        // Compact handle: the default M3 one pads 22dp top+bottom, pushing the
        // QR/lock row far down (web parity: slim grab bar close to content)
        dragHandle = {
            Box(
                Modifier
                    .padding(top = 10.dp, bottom = 2.dp)
                    .size(width = 36.dp, height = 4.dp)
                    .background(
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                        RoundedCornerShape(2.dp),
                    ),
            )
        },
    ) {
        // Reset (broadcaster only, left) · QR invite ([showInvite]) + stream lock (broadcaster
        // only) on the right. Channel is set per-card via the channel badge - the L/Stereo/R
        // segment was removed. SpaceBetween keeps the QR/lock group right-aligned whether or
        // not the left reset slot is present.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // RESET is broadcaster-only; CALIBRATION is not. They used to share this block, which
            // is what hid the mic button from clients — an accident of layout, not a decision.
            //
            // A client can calibrate as soon as it can obtain reference PCM (it starts a silent
            // second snapclient for that), and it is usually the BETTER place to run from: the
            // calibration balances the room at the microphone, so measuring from a device sitting
            // where someone listens beats measuring from wherever the server phone was left.
            //
            // Visibility is therefore the caller's answer to "can this device calibrate?", passed
            // as a non-null [onCalibrateSync], and no longer tied to being the broadcaster.
            if (isBroadcaster || onCalibrateSync != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (isBroadcaster) {
                        // Short press = reset this device; long press = reset all clients. An
                        // IconButton can't distinguish long-press, so use a combinedClickable Box
                        // sized like one.
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(CircleShape)
                                .combinedClickable(onClick = onResetSelf, onLongClick = onResetAll),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Default.SettingsBackupRestore,
                                contentDescription = "Reset this device (long-press: reset all)",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    onCalibrateSync?.let { start ->
                        // Short press = calibrate; long press = start fresh, like the reset beside
                        // it, hence a combinedClickable Box sized like an IconButton.
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(CircleShape)
                                .combinedClickable(
                                    enabled = !calibrationRunning && solo == null,
                                    onClick = start,
                                    onLongClick = onStartFresh?.let { { confirmStartFresh = true } },
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Default.Mic,
                                contentDescription = if (onStartFresh != null) {
                                    "Calibrate speaker sync with the microphone (long-press: start fresh)"
                                } else {
                                    "Calibrate speaker sync with the microphone"
                                },
                                tint = if (calibrationRunning) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                    }
                }
            } else {
                // Keep SpaceBetween pushing the QR/lock group to the right edge.
                Spacer(Modifier.size(1.dp))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (showInvite) {
                    IconButton(onClick = { showQr = true }, modifier = Modifier.size(40.dp)) {
                        Icon(
                            imageVector = Icons.Default.QrCode,
                            contentDescription = "Invite listeners",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (isBroadcaster) {
                    IconButton(onClick = onToggleStreamLock, modifier = Modifier.size(40.dp)) {
                        Icon(
                            imageVector = if (isStreamLocked) Icons.Default.Lock else Icons.Default.LockOpen,
                            contentDescription = if (isStreamLocked) "Unlock stream control" else "Lock stream control",
                            tint = if (isStreamLocked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        // One-line calibration progress/result, only while there is something to say.
        if (calibrationStatus.isNotEmpty()) {
            Text(
                text = calibrationStatus,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 2.dp),
            )
        }

        // Group volume slider
        val serverAvg = if (connectedClients.isEmpty()) {
            1f
        } else {
            connectedClients.map { it.config.volume.percent }.average().toFloat() / 100f
        }
        var groupVolume by remember { mutableFloatStateOf(serverAvg) }
        var isDragging by remember { mutableStateOf(false) }
        // Snapshot of each client's volume at the moment the drag started
        var dragStartGroupVol by remember { mutableFloatStateOf(serverAvg) }
        var dragStartClientVols by remember { mutableStateOf<Map<String, Float>>(emptyMap()) }
        // Mirror server state when not dragging; brief settle delay after release lets all
        // ClientOnVolumeChanged echoes arrive before the slider re-syncs
        LaunchedEffect(serverAvg) {
            if (!isDragging) groupVolume = serverAvg
        }
        val sliderScope = rememberCoroutineScope()
        var debounceJob by remember { mutableStateOf<Job?>(null) }
        var settleJob by remember { mutableStateOf<Job?>(null) }
        var dragClientVols by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
        var lastGrpSentMs by remember { mutableStateOf(0L) }

        // Slim bar like the web player's group slider (thin track, small round
        // thumb) instead of the tall M3 pill style. Disabled for a locked-out
        // non-broadcaster - the group slider drives EVERY client, so leaving it live
        // would bypass the per-card lock gating (parity with the web group slider).
        val sliderEnabled = connectedClients.isNotEmpty() && !(isStreamLocked && !isBroadcaster)
        val sliderColor = (
            if (!isBroadcaster) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.primary
            }
            )
            .copy(alpha = if (sliderEnabled) 1f else 0.4f)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                Icons.Default.VolumeDown,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Slider(
                value = groupVolume,
                onValueChange = { v ->
                    settleJob?.cancel()
                    if (!isDragging) {
                        isDragging = true
                        dragStartGroupVol = serverAvg
                        dragStartClientVols = connectedClients.associate {
                            it.id to it.config.volume.percent.toFloat() / 100f
                        }
                    }
                    groupVolume = v
                    // Proportional scaling from drag-start snapshot
                    val startGroup = dragStartGroupVol
                    // Compute new per-client volumes synchronously so cards update immediately
                    dragClientVols = connectedClients.associate { client ->
                        val startVol = dragStartClientVols[client.id] ?: v
                        val newVol = when {
                            startGroup <= 0f -> v
                            v <= 0f -> 0f
                            v >= 1f -> 1f
                            v < startGroup -> startVol * (v / startGroup)
                            else -> startVol + (1f - startVol) * ((v - startGroup) / (1f - startGroup))
                        }
                        client.id to round(newVol.coerceIn(0f, 1f) * 100f).toInt()
                    }
                    // THROTTLE the server send (not debounce): emit every ~80ms
                    // DURING the drag so other clients (web + app) track live.
                    // A debounce only fired after the drag stopped, so remote
                    // cards/sliders jumped to the final value on release.
                    val sendVols = {
                        val vols = dragClientVols
                        connectedClients.forEach { client ->
                            val pct = vols[client.id] ?: return@forEach
                            onClientVolumeChange(client.id, client.config.volume.muted, pct)
                        }
                    }
                    val now = System.currentTimeMillis()
                    debounceJob?.cancel()
                    if (now - lastGrpSentMs >= 80) {
                        lastGrpSentMs = now
                        sendVols()
                    } else {
                        debounceJob = sliderScope.launch {
                            delay(80 - (now - lastGrpSentMs))
                            lastGrpSentMs = System.currentTimeMillis()
                            sendVols()
                        }
                    }
                },
                onValueChangeFinished = {
                    debounceJob?.cancel()
                    // Send final proportional values immediately on release
                    val startGroup = dragStartGroupVol
                    val finalVol = groupVolume
                    connectedClients.forEach { client ->
                        val startVol = dragStartClientVols[client.id] ?: finalVol
                        val newVol = when {
                            startGroup <= 0f -> finalVol
                            finalVol <= 0f -> 0f
                            finalVol >= 1f -> 1f
                            finalVol < startGroup -> startVol * (finalVol / startGroup)
                            else -> startVol + (1f - startVol) * ((finalVol - startGroup) / (1f - startGroup))
                        }
                        onClientVolumeChange(
                            client.id,
                            client.config.volume.muted,
                            round(newVol.coerceIn(0f, 1f) * 100f).toInt(),
                        )
                    }
                    // Wait for all server echoes before re-enabling server sync
                    settleJob = sliderScope.launch {
                        delay(300)
                        isDragging = false
                        dragClientVols = emptyMap()
                    }
                },
                enabled = sliderEnabled,
                modifier = Modifier.weight(1f).height(28.dp),
                thumb = {
                    Box(Modifier.size(14.dp).background(sliderColor, CircleShape))
                },
                track = { state ->
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(sliderColor.copy(alpha = 0.25f)),
                    ) {
                        Box(
                            Modifier
                                .fillMaxWidth(state.value.coerceIn(0f, 1f))
                                .fillMaxHeight()
                                .background(sliderColor),
                        )
                    }
                },
            )
            Icon(
                Icons.Default.VolumeUp,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "${round(groupVolume * 100f).toInt()}%",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.width(36.dp),
            )
        }

        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))

        if (groups.isEmpty()) {
            Row(
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 24.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                Text(
                    "Connecting to server…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else if (connectedClients.isEmpty()) {
            Text(
                "No devices connected",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 24.dp),
            )
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                contentPadding = PaddingValues(16.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier.heightIn(max = 520.dp),
            ) {
                items(connectedClients, key = { it.id }) { client ->
                    val rawName = client.config.name.ifBlank { client.host.name.ifBlank { client.host.ip } }
                    val channelTag = Regex("\\s*\\[([LRS])\\]$").find(rawName)?.groupValues?.get(1)
                    val displayName = if (channelTag != null) {
                        rawName.replace(Regex("\\s*\\[[LRS]\\]$"), "").trim()
                            .ifBlank { client.host.name.ifBlank { client.host.ip } }
                    } else {
                        rawName
                    }
                    // Lock gating: when the stream is locked and this device is NOT the broadcaster,
                    // only this device's OWN row is editable (server stays fully editable via its own
                    // broadcaster sheet). Note this is COOPERATIVE - the real snapserver has no lock/ACL
                    // concept, so this UI gate is the enforcement for our own clients.
                    val isSelf = client.isLocal(localClientId)
                    val editable = !(isStreamLocked && !isBroadcaster && !isSelf)
                    val deviceState = client.deviceState
                    val clientSolo = solo
                    ClientCard(
                        name = displayName,
                        output = deviceState.outputLabel,
                        volumeZero = deviceState.outputVolume == 0,
                        channelTag = channelTag,
                        muted = client.config.volume.muted,
                        volume = (dragClientVols[client.id]?.toFloat() ?: client.config.volume.percent.toFloat()) / 100f,
                        latency = client.config.latency,
                        level = levelReport?.cardText(client.id) { id ->
                            connectedClients.firstOrNull { it.id == id }?.let { it.config.volume.percent to it.deviceState.outputVolume }
                        },
                        isSnapclient = !isBroadcaster,
                        editable = editable,
                        onVolumeChange = { percent ->
                            onClientVolumeChange(client.id, client.config.volume.muted, percent)
                        },
                        // Mute must preserve the volume the knob is CURRENTLY showing, not the
                        // server-state percent: while a drag value (dragClientVols) or an optimistic
                        // update is in flight, client.config.volume.percent can lag/diverge, so
                        // reading it here made mute snap the volume to the stale value. The card
                        // passes up its displayed percent instead (single source of truth).
                        onMutedToggle = { muted, percent ->
                            onClientVolumeChange(client.id, muted, percent)
                        },
                        onLatencyChange = { latencyMs ->
                            onClientLatencyChange(client.id, latencyMs)
                        },
                        onChannelCycle = if (channelTag != null && editable) {
                            {
                                val nextChannel = when (channelTag) {
                                    "S" -> "left"
                                    "L" -> "right"
                                    else -> "stereo"
                                }
                                onChangeClientChannel(client.id, nextChannel)
                            }
                        } else {
                            null
                        },
                        soloed = clientSolo?.id == client.id,
                        onSolo = if (soloAllowed) {
                            { if (clientSolo?.id == client.id) soloOff() else soloOn(client.id) }
                        } else {
                            null
                        },
                    )
                }
            }
        }

        Spacer(Modifier.height(16.dp))
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
private fun ClientCard(
    name: String,
    // What the client's phone reports about itself, shown after the name: where it plays, and
    // that its media volume is 0 (nothing the server sends is heard then). Null and false for a
    // client that reports nothing. The web player shows the same (`cState` in its index.html).
    output: String? = null,
    volumeZero: Boolean = false,
    // The level report's line for this speaker, under the name; null for none.
    level: String? = null,
    channelTag: String?,
    muted: Boolean,
    volume: Float,
    latency: Int,
    isSnapclient: Boolean = false,
    editable: Boolean = true,
    onVolumeChange: (Int) -> Unit,
    onMutedToggle: (Boolean, Int) -> Unit,
    onLatencyChange: (Int) -> Unit,
    onChannelCycle: (() -> Unit)? = null,
    // Solo: this speaker alone ([soloed]), or back; null hides the button.
    soloed: Boolean = false,
    onSolo: (() -> Unit)? = null,
) {
    var mutedState by remember(muted) { mutableStateOf(muted) }
    var volumeState by remember(volume) { mutableFloatStateOf(volume) }
    var latencyState by remember(latency) { mutableStateOf(latency) }
    var knobMode by remember { mutableStateOf(KnobMode.LATENCY) }

    Box {
        ElevatedCard(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                // Locked non-owner rows read dimmed and non-interactive.
                .then(if (editable) Modifier else Modifier.alpha(0.45f)),
            shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp, bottomEnd = 32.dp, bottomStart = 8.dp),
        ) {
            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                val knobBaseSize = maxWidth * 0.75f
                Column(
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        modifier = Modifier
                            .fillMaxWidth()
                            // The channel badge (28 dp, 12 dp from the edge) lies over the end
                            // of this line: the name keeps clear of it and scrolls sooner.
                            .padding(start = 16.dp, top = 14.dp, end = if (channelTag != null) 48.dp else 16.dp)
                            // long names scroll instead of truncating (web parity)
                            .basicMarquee(iterations = Int.MAX_VALUE),
                        text = buildAnnotatedString {
                            append(name)
                            if (output != null) {
                                withStyle(SpanStyle(fontWeight = FontWeight.Normal, color = MaterialTheme.colorScheme.onSurfaceVariant)) {
                                    append(" · $output")
                                }
                            }
                            if (volumeZero) {
                                withStyle(SpanStyle(color = MaterialTheme.colorScheme.error)) { append(" · volume 0") }
                            }
                        },
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold),
                        maxLines = 1,
                    )
                    if (level != null) {
                        Text(
                            text = level,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        )
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(bottom = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        ClientKnob(
                            mode = knobMode,
                            onModeToggle = { knobMode = if (knobMode == KnobMode.LATENCY) KnobMode.VOLUME else KnobMode.LATENCY },
                            latency = latencyState,
                            onLatencyChange = { v ->
                                latencyState = v
                                onLatencyChange(v)
                            },
                            volume = round(volumeState * 100f).toInt(),
                            onVolumeChange = { v ->
                                volumeState = v / 100f
                                onVolumeChange(v)
                            },
                            muted = mutedState,
                            onMutedToggle = {
                                mutedState = !mutedState
                                // Send the percent the knob is showing (volumeState), so toggling
                                // mute never changes the volume value.
                                onMutedToggle(mutedState, round(volumeState * 100f).toInt())
                            },
                            baseSize = knobBaseSize,
                            isSnapclient = isSnapclient,
                            interactive = editable,
                        )
                    }
                }
            }
        }

        if (channelTag != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 12.dp, end = 12.dp)
                    .size(28.dp)
                    // Clip BEFORE clickable so the tap ripple is bounded to the circle
                    // (without this the indication draws as a square around the badge).
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.error)
                    .then(if (onChannelCycle != null) Modifier.clickable(onClick = onChannelCycle) else Modifier),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = channelTag,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onError,
                    fontWeight = FontWeight.Bold,
                )
            }
        }

        if (onSolo != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 8.dp, bottom = 8.dp)
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(if (soloed) MaterialTheme.colorScheme.primary else Color.Transparent)
                    .clickable(onClick = onSolo),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Default.Hearing,
                    contentDescription = if (soloed) "End solo: every speaker as before" else "Solo: hear this speaker alone",
                    tint = if (soloed) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
private fun ClientKnob(
    mode: KnobMode,
    onModeToggle: () -> Unit,
    latency: Int,
    onLatencyChange: (Int) -> Unit,
    volume: Int,
    onVolumeChange: (Int) -> Unit,
    muted: Boolean,
    onMutedToggle: () -> Unit,
    baseSize: Dp = 124.dp,
    isSnapclient: Boolean = false,
    interactive: Boolean = true,
) {
    val minLatency = -500
    val maxLatency = 1000
    val degreesPerStep = 7f
    val minActiveRadiusRatio = 0.28f
    val tinyMotionDeadzoneDeg = 0.18f
    val maxEventDeltaDeg = 10f
    val smoothingPrevWeight = 0.35f
    val smoothingCurrentWeight = 0.65f
    val angularGain = 1.35f

    var isActive by remember { mutableStateOf(false) }
    var displayLatency by remember(latency) { mutableStateOf(latency) }
    var displayVolume by remember(volume) { mutableStateOf(volume) }
    var center by remember { mutableStateOf(Offset.Zero) }
    var knobRadiusPx by remember { mutableStateOf(0f) }
    var prevSmoothedDelta by remember { mutableStateOf(0f) }
    var accDelta by remember { mutableStateOf(0f) }

    val knobSize by animateDpAsState(if (isActive) baseSize * 1.28f else baseSize, label = "knobSize")
    val indicatorScale by animateFloatAsState(if (isActive) 1.06f else 1f, label = "indScale")

    val knobFillColor = if (isSnapclient) {
        when {
            isActive && mode == KnobMode.LATENCY -> MaterialTheme.colorScheme.errorContainer
            isActive && mode == KnobMode.VOLUME -> MaterialTheme.colorScheme.error
            else -> MaterialTheme.colorScheme.errorContainer
        }
    } else {
        when {
            isActive && mode == KnobMode.LATENCY -> MaterialTheme.colorScheme.primaryContainer
            isActive && mode == KnobMode.VOLUME -> MaterialTheme.colorScheme.tertiary
            mode == KnobMode.LATENCY -> MaterialTheme.colorScheme.secondaryContainer
            else -> MaterialTheme.colorScheme.tertiaryContainer
        }
    }
    val knobEdgeColor = if (isSnapclient) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary
    val indicatorColor = if (isSnapclient) {
        when (mode) {
            KnobMode.LATENCY -> MaterialTheme.colorScheme.onErrorContainer
            KnobMode.VOLUME -> MaterialTheme.colorScheme.onError
        }
    } else {
        when (mode) {
            KnobMode.LATENCY -> MaterialTheme.colorScheme.onPrimaryContainer
            KnobMode.VOLUME -> MaterialTheme.colorScheme.onTertiary
        }
    }
    val centerTextColor = if (isSnapclient) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        when (mode) {
            KnobMode.LATENCY -> MaterialTheme.colorScheme.onSecondaryContainer
            KnobMode.VOLUME -> MaterialTheme.colorScheme.onTertiaryContainer
        }
    }

    Box(
        modifier = Modifier
            .size(knobSize)
            .onSizeChanged { size ->
                center = Offset(size.width / 2f, size.height / 2f)
                knobRadiusPx = minOf(size.width, size.height) / 2f
            }
            .pointerInput(mode, interactive) {
                if (!interactive) return@pointerInput
                detectTapGestures(
                    onTap = { onModeToggle() },
                    onDoubleTap = {
                        isActive = false
                        prevSmoothedDelta = 0f
                        accDelta = 0f
                        when (mode) {
                            KnobMode.LATENCY -> if (displayLatency != 0) {
                                displayLatency = 0
                                onLatencyChange(0)
                            }
                            KnobMode.VOLUME -> onMutedToggle()
                        }
                    },
                )
            }
            .pointerInput(mode, interactive) {
                if (!interactive) return@pointerInput
                detectDragGesturesAfterLongPress(
                    onDragStart = {
                        isActive = true
                        prevSmoothedDelta = 0f
                        accDelta = 0f
                    },
                    onDragEnd = {
                        isActive = false
                        prevSmoothedDelta = 0f
                        accDelta = 0f
                    },
                    onDragCancel = {
                        isActive = false
                        prevSmoothedDelta = 0f
                        accDelta = 0f
                    },
                    onDrag = { change, dragAmount ->
                        change.consume()
                        val delta = computeAngularDelta(
                            center,
                            change.position,
                            dragAmount,
                            knobRadiusPx,
                            minActiveRadiusRatio,
                            tinyMotionDeadzoneDeg,
                            maxEventDeltaDeg,
                        )
                        val smoothed = prevSmoothedDelta * smoothingPrevWeight + delta * smoothingCurrentWeight
                        prevSmoothedDelta = smoothed
                        accDelta += smoothed * angularGain
                        while (accDelta >= degreesPerStep) {
                            when (mode) {
                                KnobMode.LATENCY -> if (displayLatency < maxLatency) {
                                    val v = (displayLatency + 1).coerceAtMost(maxLatency)
                                    displayLatency = v
                                    onLatencyChange(v)
                                }
                                KnobMode.VOLUME -> if (displayVolume < 100) {
                                    val v = (displayVolume + 1).coerceAtMost(100)
                                    displayVolume = v
                                    onVolumeChange(v)
                                }
                            }
                            accDelta -= degreesPerStep
                        }
                        while (accDelta <= -degreesPerStep) {
                            when (mode) {
                                KnobMode.LATENCY -> if (displayLatency > minLatency) {
                                    val v = (displayLatency - 1).coerceAtLeast(minLatency)
                                    displayLatency = v
                                    onLatencyChange(v)
                                }
                                KnobMode.VOLUME -> if (displayVolume > 0) {
                                    val v = (displayVolume - 1).coerceAtLeast(0)
                                    displayVolume = v
                                    onVolumeChange(v)
                                }
                            }
                            accDelta += degreesPerStep
                        }
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(knobSize * indicatorScale)) {
            val radius = size.minDimension / 2f
            val edgeStroke = size.minDimension * 0.045f
            val shadowRadius = radius * 0.86f

            val indicatorAngle = when (mode) {
                KnobMode.LATENCY -> {
                    val range = (maxLatency - minLatency).toFloat()
                    val normalized = (displayLatency - minLatency).toFloat() / range
                    val zeroNorm = (0 - minLatency).toFloat() / range
                    (normalized - zeroNorm) * 360f
                }
                KnobMode.VOLUME -> -135f + (displayVolume / 100f) * 270f
            }

            val indRad = ((indicatorAngle - 90f) * PI / 180f).toFloat()
            val indRadius = radius * 0.67f
            val indCenter = Offset(center.x + cos(indRad) * indRadius, center.y + sin(indRad) * indRadius)

            drawCircle(color = knobFillColor, radius = shadowRadius)
            drawCircle(color = knobEdgeColor, radius = shadowRadius, style = Stroke(width = edgeStroke))
            drawCircle(color = knobEdgeColor.copy(alpha = 0.14f), radius = shadowRadius * 0.76f)
            drawCircle(color = indicatorColor, radius = size.minDimension * 0.055f, center = indCenter)
        }

        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = if (mode == KnobMode.LATENCY) "LAT" else "VOL",
                style = MaterialTheme.typography.labelSmall,
                textAlign = TextAlign.Center,
                color = centerTextColor.copy(alpha = 0.5f),
            )
            when (mode) {
                KnobMode.LATENCY -> {
                    Text("$displayLatency", style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center, color = centerTextColor)
                    Text("ms", style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center, color = centerTextColor.copy(alpha = 0.8f))
                }
                KnobMode.VOLUME -> {
                    Text("$displayVolume%", style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center, color = centerTextColor.copy(alpha = if (muted) 0.4f else 1f))
                    Text(if (muted) "muted" else " ", style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center, color = centerTextColor.copy(alpha = 0.6f))
                }
            }
        }
    }
}

private fun computeAngularDelta(
    center: Offset,
    pointerPosition: Offset,
    dragAmount: Offset,
    knobRadiusPx: Float,
    minActiveRadiusRatio: Float,
    tinyMotionDeadzoneDeg: Float,
    maxEventDeltaDeg: Float,
): Float {
    val v = pointerPosition - center
    val r = sqrt(v.x * v.x + v.y * v.y)
    if (r < knobRadiusPx * minActiveRadiusRatio || r <= 0f) return 0f
    val tx = -v.y / r
    val ty = v.x / r
    val tangentialPx = dragAmount.x * tx + dragAmount.y * ty
    val deg = (tangentialPx / r) * (180f / PI.toFloat())
    if (abs(deg) < tinyMotionDeadzoneDeg) return 0f
    return deg.coerceIn(-maxEventDeltaDeg, maxEventDeltaDeg)
}
