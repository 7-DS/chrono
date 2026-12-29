package com.chrono.ssh.ui.screens

import android.graphics.Bitmap
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.chrono.ssh.core.model.ConnectionEventLevel
import com.chrono.ssh.core.model.Credential
import com.chrono.ssh.core.model.CredentialType
import com.chrono.ssh.core.model.HostKeyTrustState
import com.chrono.ssh.core.model.KnownHost
import com.chrono.ssh.core.model.PortForwardRule
import com.chrono.ssh.core.model.PortForwardType
import com.chrono.ssh.core.model.ServerProfile
import com.chrono.ssh.core.service.SshTransport
import com.chrono.ssh.core.vnc.ColorDepth
import com.chrono.ssh.core.vnc.VncClient
import com.chrono.ssh.core.vnc.VncConfig
import com.chrono.ssh.ui.design.CircleIconButton
import com.chrono.ssh.ui.design.DeckCard
import com.chrono.ssh.ui.design.DeckColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.util.UUID
import kotlin.math.abs

private data class PendingVncTlsCert(
    val host: String,
    val port: Int,
    val algorithm: String,
    val fingerprint: String,
    val changed: Boolean,
    val decision: CompletableDeferred<Boolean>
)

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun VncViewerScreen(
    server: ServerProfile,
    credentials: List<Credential>,
    sshTransport: SshTransport,
    onBack: () -> Unit,
    onConnectionEvent: (ConnectionEventLevel, String) -> Unit,
    onLoadCredentialPayload: suspend (Credential) -> String,
    knownHosts: List<KnownHost> = emptyList(),
    onUpsertKnownHost: (KnownHost) -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    val currentKnownHosts by androidx.compose.runtime.rememberUpdatedState(knownHosts)
    val density = LocalDensity.current
    val touchSlop = ViewConfiguration.get(LocalView.current.context).scaledTouchSlop
    var client by remember(server.id) { mutableStateOf<VncClient?>(null) }
    var isConnected by remember(server.id) { mutableStateOf(false) }
    var isConnecting by remember(server.id) { mutableStateOf(false) }
    var connectJob by remember(server.id) { mutableStateOf<Job?>(null) }
    var frame by remember(server.id) { mutableStateOf<Bitmap?>(null) }
    var status by remember(server.id) { mutableStateOf("Ready") }
    var remoteText by remember(server.id) { mutableStateOf("") }
    var bandwidthHint by remember(server.id) { mutableStateOf<String?>(null) }
    var cursorBitmap by remember(server.id) { mutableStateOf<Bitmap?>(null) }
    var cursorHotspot by remember(server.id) { mutableStateOf(0 to 0) }
    var lastRemotePoint by remember(server.id) { mutableStateOf<Pair<Int, Int>?>(null) }
    var viewerSize by remember { mutableStateOf(IntSize.Zero) }
    var activeForwardId by remember(server.id) { mutableStateOf<String?>(null) }
    var dragActive by remember(server.id) { mutableStateOf(false) }
    var downScreenPoint by remember(server.id) { mutableStateOf<Pair<Float, Float>?>(null) }
    var downAtMillis by remember(server.id) { mutableLongStateOf(0L) }
    var pendingTlsCert by remember(server.id) { mutableStateOf<PendingVncTlsCert?>(null) }
    val credential = server.credentialId?.let { id -> credentials.firstOrNull { it.id == id } }

    // Ordered background dispatcher for pointer/key/clipboard writes so we never hit
    // NetworkOnMainThreadException or ANRs while preserving strict on-wire event ordering.
    val inputQueue = remember(server.id) { Channel<() -> Unit>(Channel.UNLIMITED) }
    LaunchedEffect(inputQueue) {
        withContext(Dispatchers.IO) {
            for (action in inputQueue) {
                runCatching { action() }
            }
        }
    }

    fun enqueueInput(action: () -> Unit) {
        inputQueue.trySend(action)
    }

    fun remotePoint(screenX: Float, screenY: Float): Pair<Int, Int>? {
        val bitmap = frame ?: return null
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return null
        val size = viewerSize.takeIf { it.width > 0 && it.height > 0 } ?: return null
        val scale = minOf(size.width / bitmap.width.toFloat(), size.height / bitmap.height.toFloat())
        if (scale <= 0f) return null
        val drawnWidth = bitmap.width * scale
        val drawnHeight = bitmap.height * scale
        val left = (size.width - drawnWidth) / 2f
        val top = (size.height - drawnHeight) / 2f
        val x = ((screenX - left) / scale).toInt().coerceIn(0, bitmap.width - 1)
        val y = ((screenY - top) / scale).toInt().coerceIn(0, bitmap.height - 1)
        return x to y
    }

    fun screenPoint(remote: Pair<Int, Int>, hotspot: Pair<Int, Int>): IntOffset? {
        val bitmap = frame ?: return null
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return null
        val size = viewerSize.takeIf { it.width > 0 && it.height > 0 } ?: return null
        val scale = minOf(size.width / bitmap.width.toFloat(), size.height / bitmap.height.toFloat())
        if (scale <= 0f) return null
        val drawnWidth = bitmap.width * scale
        val drawnHeight = bitmap.height * scale
        val left = (size.width - drawnWidth) / 2f
        val top = (size.height - drawnHeight) / 2f
        return IntOffset(
            x = (left + ((remote.first - hotspot.first) * scale)).toInt(),
            y = (top + ((remote.second - hotspot.second) * scale)).toInt()
        )
    }

    fun disconnect(nextStatus: String = "Disconnected") {
        pendingTlsCert?.decision?.complete(false)
        pendingTlsCert = null
        connectJob?.cancel()
        connectJob = null
        val toClose = client
        client = null
        isConnected = false
        isConnecting = false
        dragActive = false
        downScreenPoint = null
        frame = null
        cursorBitmap = null
        lastRemotePoint = null
        val forwardToStop = activeForwardId
        activeForwardId = null
        if (toClose != null || forwardToStop != null) {
            VncViewerCleanupScope.launch {
                runCatching { toClose?.close() }
                if (forwardToStop != null) {
                    runCatching { sshTransport.stopForward(forwardToStop) }
                }
            }
        }
        status = nextStatus
    }

    fun connect() {
        if (isConnected || isConnecting) return
        val passwordCredential = credential?.takeIf { it.type == CredentialType.Password && it.secretBacked }
        if (passwordCredential == null) {
            status = "Saved password required"
            onConnectionEvent(ConnectionEventLevel.Warning, "VNC requires a saved password credential.")
            return
        }
        isConnecting = true
        status = "Connecting"
        bandwidthHint = null
        val job = scope.launch {
            var createdClient: VncClient? = null
            var createdForwardId: String? = null
            val activeConnectJob = coroutineContext[Job]
            val logicalHost = vncTlsHostKey(server.host)
            val logicalPort = server.port
            try {
                val password = withContext(Dispatchers.IO) { onLoadCredentialPayload(passwordCredential) }
                val nextClient = VncClient(VncConfig().apply {
                    passwordSupplier = { password }
                    usernameSupplier = { server.username }
                    shared = server.vncConfig.shared
                    targetFps = server.vncConfig.targetFps
                    colorDepth = when (server.vncConfig.colorDepthBits) {
                        8 -> ColorDepth.BPP_8_TRUE
                        16 -> ColorDepth.BPP_16_TRUE
                        else -> ColorDepth.BPP_24_TRUE
                    }
                    tlsCertVerifier = { _, _, algorithm, fingerprint ->
                        val existing = findVncTlsKnownHost(currentKnownHosts, logicalHost, logicalPort)
                        if (existing != null && existing.trusted && existing.fingerprint == fingerprint) {
                            true
                        } else if (activeConnectJob?.isActive == false) {
                            false
                        } else {
                            val decision = CompletableDeferred<Boolean>()
                            val pending = PendingVncTlsCert(
                                host = server.host,
                                port = logicalPort,
                                algorithm = algorithm,
                                fingerprint = fingerprint,
                                changed = existing != null && existing.fingerprint != fingerprint,
                                decision = decision
                            )
                            val completionHandle = activeConnectJob?.invokeOnCompletion {
                                decision.complete(false)
                            }
                            scope.launch {
                                if (activeConnectJob?.isActive == false) {
                                    decision.complete(false)
                                } else {
                                    pendingTlsCert = pending
                                }
                            }
                            try {
                                runBlocking { decision.await() }
                            } finally {
                                completionHandle?.dispose()
                                scope.launch {
                                    if (pendingTlsCert?.decision === decision) {
                                        pendingTlsCert = null
                                    }
                                }
                            }
                        }
                    }
                    onScreenUpdate = { bitmap ->
                        scope.launch {
                            if (client === createdClient) {
                                frame = bitmap
                            }
                        }
                    }
                    onCursorUpdate = { bitmap, hotX, hotY ->
                        scope.launch {
                            if (client === createdClient) {
                                cursorBitmap = bitmap
                                cursorHotspot = hotX to hotY
                            }
                        }
                    }
                    onBandwidthSuggestion = { depth ->
                        scope.launch {
                            if (client === createdClient) {
                                val hint = vncBandwidthHint(depth)
                                bandwidthHint = hint
                                onConnectionEvent(ConnectionEventLevel.Warning, hint)
                            }
                        }
                    }
                    onError = { error ->
                        scope.launch {
                            if (client === createdClient) {
                                val message = error.message ?: error::class.java.simpleName
                                onConnectionEvent(ConnectionEventLevel.Error, "VNC failed: $message")
                                disconnect(message)
                            }
                        }
                    }
                    onDisconnected = {
                        scope.launch {
                            if (client === createdClient && isConnected) {
                                disconnect("Disconnected")
                            }
                        }
                    }
                })
                createdClient = nextClient
                client = nextClient

                val (targetHost, targetPort) = withContext(Dispatchers.IO) {
                    if (server.vncConfig.tunnelOverSsh) {
                        val forwardId = "viewer-${server.id}-${UUID.randomUUID()}"
                        createdForwardId = forwardId
                        val forwardStatus = sshTransport.startLocalForward(
                            profile = server.copy(port = server.vncConfig.sshBootstrapPort),
                            credential = passwordCredential,
                            rule = PortForwardRule(
                                id = forwardId,
                                serverId = server.id,
                                type = PortForwardType.Local,
                                localHost = "127.0.0.1",
                                localPort = 0,
                                remoteHost = server.host,
                                remotePort = server.port,
                                enabled = false,
                                autoStart = false,
                                label = "VNC ${server.name}"
                            )
                        )
                        val localPort = forwardStatus.boundAddress.substringAfterLast(":").toIntOrNull()
                            ?.takeIf { it in 1..65535 }
                            ?: error("Tunnel did not return a valid local port.")
                        "127.0.0.1" to localPort
                    } else {
                        server.host to server.port
                    }
                }
                activeForwardId = createdForwardId
                withContext(Dispatchers.IO) {
                    nextClient.start(targetHost, targetPort)
                }
                if (client === nextClient && nextClient.running) {
                    isConnected = true
                    isConnecting = false
                    status = "Connected"
                    onConnectionEvent(ConnectionEventLevel.Success, "VNC connected to ${server.host}:${server.port}.")
                }
            } catch (e: CancellationException) {
                val toClose = createdClient
                val forwardToStop = createdForwardId
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                    runCatching { toClose?.close() }
                    if (forwardToStop != null) runCatching { sshTransport.stopForward(forwardToStop) }
                }
                throw e
            } catch (error: Exception) {
                val message = error.message ?: error::class.java.simpleName
                onConnectionEvent(ConnectionEventLevel.Error, "VNC failed: $message")
                val toClose = createdClient
                val forwardToStop = createdForwardId ?: activeForwardId
                client = null
                activeForwardId = null
                isConnected = false
                isConnecting = false
                status = message
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                    runCatching { toClose?.close() }
                    if (forwardToStop != null) runCatching { sshTransport.stopForward(forwardToStop) }
                }
            }
        }
        connectJob = job
    }

    LaunchedEffect(server.id) { connect() }

    DisposableEffect(server.id) {
        onDispose {
            pendingTlsCert?.decision?.complete(false)
            pendingTlsCert = null
            inputQueue.close()
            connectJob?.cancel()
            val toClose = client
            val forwardToStop = activeForwardId
            client = null
            activeForwardId = null
            if (toClose != null || forwardToStop != null) {
                Thread({
                    runCatching { toClose?.close() }
                    if (forwardToStop != null) {
                        kotlinx.coroutines.runBlocking {
                            runCatching { sshTransport.stopForward(forwardToStop) }
                        }
                    }
                }, "vnc-dispose").apply { isDaemon = true; start() }
            }
        }
    }

    val activeSession = isConnected || isConnecting

    Column(
        Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircleIconButton("<", "Back", modifier = Modifier.size(50.dp), onClick = onBack)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(server.name, color = DeckColors.PrimaryText, fontSize = 24.sp, fontWeight = FontWeight.Black, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("VNC ${server.host}:${server.port} · $status", color = DeckColors.SecondaryText, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            CircleIconButton(if (activeSession) "x" else "play", if (activeSession) "Disconnect" else "Connect", modifier = Modifier.size(50.dp)) {
                if (activeSession) disconnect() else connect()
            }
        }

        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(DeckColors.SurfaceMuted)
                .border(1.dp, DeckColors.CardStroke, RoundedCornerShape(18.dp))
                .onSizeChanged { viewerSize = it }
                .pointerInteropFilter { event ->
                    if (server.vncConfig.viewOnly) return@pointerInteropFilter false
                    val activeClient = client ?: return@pointerInteropFilter false
                    if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
                        val wasDrag = dragActive
                        if (wasDrag) enqueueInput { activeClient.updateMouseButton(1, false) }
                        dragActive = false
                        downScreenPoint = null
                        return@pointerInteropFilter true
                    }
                    val remote = remotePoint(event.x, event.y)
                    if (remote == null) {
                        if (event.actionMasked == MotionEvent.ACTION_UP) {
                            if (dragActive) enqueueInput { activeClient.updateMouseButton(1, false) }
                            dragActive = false
                            downScreenPoint = null
                        }
                        return@pointerInteropFilter false
                    }
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            downScreenPoint = event.x to event.y
                            downAtMillis = event.eventTime
                            dragActive = false
                            lastRemotePoint = remote
                            enqueueInput { activeClient.moveMouse(remote.first, remote.second) }
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val start = downScreenPoint
                            if (!dragActive && start != null && (abs(event.x - start.first) > touchSlop || abs(event.y - start.second) > touchSlop)) {
                                dragActive = true
                                enqueueInput { activeClient.updateMouseButton(1, true) }
                            }
                            lastRemotePoint = remote
                            enqueueInput { activeClient.moveMouse(remote.first, remote.second) }
                            true
                        }
                        MotionEvent.ACTION_UP -> {
                            val wasDrag = dragActive
                            val isLongPress = event.eventTime - downAtMillis >= ViewConfiguration.getLongPressTimeout()
                            lastRemotePoint = remote
                            enqueueInput {
                                activeClient.moveMouse(remote.first, remote.second)
                                when {
                                    wasDrag -> activeClient.updateMouseButton(1, false)
                                    isLongPress -> activeClient.click(3)
                                    else -> activeClient.click(1)
                                }
                            }
                            dragActive = false
                            downScreenPoint = null
                            true
                        }
                        MotionEvent.ACTION_SCROLL -> {
                            val vscroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                            if (vscroll == 0f) return@pointerInteropFilter false
                            val wheelButton = if (vscroll > 0f) 4 else 5
                            lastRemotePoint = remote
                            enqueueInput {
                                activeClient.moveMouse(remote.first, remote.second)
                                activeClient.click(wheelButton)
                            }
                            true
                        }
                        MotionEvent.ACTION_BUTTON_PRESS -> {
                            if (event.actionButton == MotionEvent.BUTTON_SECONDARY) {
                                lastRemotePoint = remote
                                enqueueInput {
                                    activeClient.moveMouse(remote.first, remote.second)
                                    activeClient.click(3)
                                }
                                true
                            } else {
                                false
                            }
                        }
                        else -> false
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            val bitmap = frame
            if (bitmap == null || bitmap.isRecycled) {
                Text(status, color = DeckColors.SecondaryText, fontSize = 14.sp)
            } else {
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = "VNC framebuffer",
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Fit
                )
                val cursor = cursorBitmap
                val cursorScale = if (bitmap.width > 0 && bitmap.height > 0 && viewerSize.width > 0 && viewerSize.height > 0) {
                    minOf(viewerSize.width / bitmap.width.toFloat(), viewerSize.height / bitmap.height.toFloat()).takeIf { it > 0f } ?: 1f
                } else {
                    1f
                }
                val cursorAt = lastRemotePoint?.let { screenPoint(it, cursorHotspot) }
                if (cursor != null && !cursor.isRecycled && cursorAt != null) {
                    Image(
                        bitmap = cursor.asImageBitmap(),
                        contentDescription = "Remote cursor",
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .offset { cursorAt }
                            .size(
                                width = with(density) { (cursor.width * cursorScale).toDp() },
                                height = with(density) { (cursor.height * cursorScale).toDp() }
                            )
                    )
                }
            }
        }

        DeckCard(padding = PaddingValues(12.dp), radius = 18.dp) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                bandwidthHint?.let { hint ->
                    Text(hint, color = DeckColors.SecondaryText, fontSize = 12.sp)
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = remoteText,
                        onValueChange = { remoteText = it },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        label = { Text("Send text") },
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = DeckColors.PrimaryText,
                            unfocusedTextColor = DeckColors.PrimaryText,
                            focusedBorderColor = DeckColors.Cyan,
                            unfocusedBorderColor = DeckColors.CardStroke,
                            focusedLabelColor = DeckColors.SecondaryText,
                            unfocusedLabelColor = DeckColors.SecondaryText,
                            cursorColor = DeckColors.Cyan
                        )
                    )
                    CircleIconButton("send", "Type text", modifier = Modifier.size(48.dp)) {
                        val activeClient = client
                        val text = remoteText
                        if (!server.vncConfig.viewOnly && activeClient != null && text.isNotEmpty()) {
                            enqueueInput { activeClient.typeText(text) }
                        }
                    }
                    CircleIconButton("clip", "Set remote clipboard", modifier = Modifier.size(48.dp)) {
                        val activeClient = client
                        val text = remoteText
                        if (!server.vncConfig.viewOnly && activeClient != null) {
                            enqueueInput { activeClient.copyText(text) }
                        }
                    }
                }
            }
        }
    }

    pendingTlsCert?.let { pending ->
        val logicalHost = vncTlsHostKey(pending.host)
        AlertDialog(
            onDismissRequest = {
                if (pendingTlsCert?.decision === pending.decision) pendingTlsCert = null
                pending.decision.complete(false)
            },
            containerColor = DeckColors.SurfaceRaised,
            titleContentColor = DeckColors.PrimaryText,
            textContentColor = DeckColors.SecondaryText,
            title = {
                Text(
                    if (pending.changed) "VNC TLS certificate changed" else "Trust VNC TLS certificate?",
                    color = if (pending.changed) DeckColors.Red else DeckColors.PrimaryText,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        if (pending.changed) {
                            "The certificate presented by ${pending.host}:${pending.port} does not match the previously trusted certificate. Only continue if you expected this change."
                        } else {
                            "The certificate presented by ${pending.host}:${pending.port} is not trusted by the system certificate store."
                        },
                        color = DeckColors.SecondaryText,
                        fontSize = 13.sp
                    )
                    Text(
                        "Algorithm: ${pending.algorithm}",
                        color = DeckColors.PrimaryText,
                        fontSize = 12.sp
                    )
                    Text(
                        pending.fingerprint,
                        color = DeckColors.PrimaryText,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = {
                        if (pendingTlsCert?.decision === pending.decision) pendingTlsCert = null
                        pending.decision.complete(true)
                    }) {
                        Text("Trust once", color = DeckColors.SecondaryText)
                    }
                    TextButton(onClick = {
                        val existing = findVncTlsKnownHost(currentKnownHosts, logicalHost, pending.port)
                        onUpsertKnownHost(
                            buildVncTlsKnownHost(
                                host = pending.host,
                                port = pending.port,
                                algorithm = pending.algorithm,
                                fingerprint = pending.fingerprint,
                                existing = existing
                            )
                        )
                        if (pendingTlsCert?.decision === pending.decision) pendingTlsCert = null
                        pending.decision.complete(true)
                    }) {
                        Text("Trust & remember", color = DeckColors.Cyan, fontWeight = FontWeight.SemiBold)
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    if (pendingTlsCert?.decision === pending.decision) pendingTlsCert = null
                    pending.decision.complete(false)
                }) {
                    Text("Reject", color = DeckColors.Red)
                }
            }
        )
    }
}

internal fun vncTlsHostKey(host: String): String {
    return "vnc-tls:${host.trim().trimEnd('.').lowercase()}"
}

internal fun findVncTlsKnownHost(
    knownHosts: List<KnownHost>,
    logicalHost: String,
    port: Int
): KnownHost? {
    return knownHosts.firstOrNull {
        it.host.equals(logicalHost, ignoreCase = true) && it.port == port
    }
}

internal fun buildVncTlsKnownHost(
    host: String,
    port: Int,
    algorithm: String,
    fingerprint: String,
    existing: KnownHost? = null,
    nowEpochMillis: Long = System.currentTimeMillis()
): KnownHost {
    val logicalHost = vncTlsHostKey(host)
    val safePort = port.coerceIn(1, 65535)
    val safeAlgo = "TLS-${algorithm.trim().ifBlank { "X509" }}".take(64)
    return KnownHost(
        id = existing?.id ?: "$logicalHost:$safePort",
        host = logicalHost,
        port = safePort,
        algorithm = safeAlgo,
        fingerprint = fingerprint.trim().take(160),
        trusted = true,
        firstSeenEpochMillis = existing?.firstSeenEpochMillis ?: nowEpochMillis,
        lastSeenEpochMillis = nowEpochMillis,
        trustState = HostKeyTrustState.Trusted
    )
}

internal fun vncBandwidthHint(depth: ColorDepth): String {
    return "Slow VNC link detected. Try ${depth.depth}-bit colour."
}

private val VncViewerCleanupScope = kotlinx.coroutines.CoroutineScope(
    kotlinx.coroutines.SupervisorJob() + Dispatchers.IO
)
