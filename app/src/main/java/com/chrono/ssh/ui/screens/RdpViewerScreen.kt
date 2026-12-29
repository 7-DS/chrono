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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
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
import com.chrono.ssh.core.model.PortForwardRule
import com.chrono.ssh.core.model.PortForwardType
import com.chrono.ssh.core.model.ServerProfile
import com.chrono.ssh.core.rdp.MouseButton
import com.chrono.ssh.core.rdp.RdpSession
import com.chrono.ssh.core.rdp.SocksProxyConfig
import com.chrono.ssh.core.rdp.typeRdpText
import com.chrono.ssh.core.service.SshTransport
import com.chrono.ssh.ui.design.CircleIconButton
import com.chrono.ssh.ui.design.DeckCard
import com.chrono.ssh.ui.design.DeckColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.abs

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun RdpViewerScreen(
    server: ServerProfile,
    credentials: List<Credential>,
    sshTransport: SshTransport,
    onBack: () -> Unit,
    onConnectionEvent: (ConnectionEventLevel, String) -> Unit,
    onLoadCredentialPayload: suspend (Credential) -> String
) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val touchSlop = ViewConfiguration.get(LocalView.current.context).scaledTouchSlop
    var session by remember(server.id) { mutableStateOf<RdpSession?>(null) }
    var isConnecting by remember(server.id) { mutableStateOf(false) }
    var connectJob by remember(server.id) { mutableStateOf<Job?>(null) }
    var frame by remember(server.id) { mutableStateOf<Bitmap?>(null) }
    var status by remember(server.id) { mutableStateOf("Ready") }
    var remoteText by remember(server.id) { mutableStateOf("") }
    var diagnosticsText by remember(server.id) { mutableStateOf("") }
    var cursorBitmap by remember(server.id) { mutableStateOf<Bitmap?>(null) }
    var cursorHotspot by remember(server.id) { mutableStateOf(0 to 0) }
    var lastRemotePoint by remember(server.id) { mutableStateOf<Pair<Int, Int>?>(null) }
    var viewerSize by remember { mutableStateOf(IntSize.Zero) }
    var activeForwardId by remember(server.id) { mutableStateOf<String?>(null) }
    var dragActive by remember(server.id) { mutableStateOf(false) }
    var downScreenPoint by remember(server.id) { mutableStateOf<Pair<Float, Float>?>(null) }
    var downAtMillis by remember(server.id) { mutableLongStateOf(0L) }
    val credential = server.credentialId?.let { id -> credentials.firstOrNull { it.id == id } }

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
        connectJob?.cancel()
        connectJob = null
        val toClose = session
        session = null
        isConnecting = false
        dragActive = false
        downScreenPoint = null
        frame = null
        cursorBitmap = null
        lastRemotePoint = null
        val forwardToStop = activeForwardId
        activeForwardId = null
        if (toClose != null || forwardToStop != null) {
            RdpViewerCleanupScope.launch {
                runCatching { toClose?.close() }
                if (forwardToStop != null) {
                    runCatching { sshTransport.stopForward(forwardToStop) }
                }
            }
        }
        status = nextStatus
    }

    fun connect() {
        if (session != null || isConnecting) return
        val passwordCredential = credential?.takeIf { it.type == CredentialType.Password && it.secretBacked }
        if (passwordCredential == null) {
            status = "Saved password required"
            onConnectionEvent(ConnectionEventLevel.Warning, "RDP requires a saved password credential.")
            return
        }
        isConnecting = true
        status = "Connecting"
        val job = scope.launch {
            var createdSession: RdpSession? = null
            var createdForwardId: String? = null
            val errorReported = java.util.concurrent.atomic.AtomicBoolean(false)
            try {
                val password = withContext(Dispatchers.IO) { onLoadCredentialPayload(passwordCredential) }
                val (targetHost, targetPort, socksProxy) = withContext(Dispatchers.IO) {
                    if (server.rdpConfig.tunnelOverSsh) {
                        val forwardId = "viewer-${server.id}-${UUID.randomUUID()}"
                        createdForwardId = forwardId
                        val forwardStatus = sshTransport.startDynamicSocksForward(
                            profile = server.copy(port = server.rdpConfig.sshBootstrapPort),
                            credential = passwordCredential,
                            rule = PortForwardRule(
                                id = forwardId,
                                serverId = server.id,
                                type = PortForwardType.DynamicSocks,
                                localHost = "127.0.0.1",
                                localPort = 0,
                                remoteHost = "",
                                remotePort = 0,
                                enabled = false,
                                autoStart = false,
                                label = "RDP SOCKS ${server.name}"
                            )
                        )
                        val socksPort = forwardStatus.boundAddress.substringAfterLast(":").toIntOrNull()
                            ?.takeIf { it in 1..65535 }
                            ?: error("SOCKS tunnel did not return a valid local port.")
                        Triple(server.host, server.port, SocksProxyConfig("127.0.0.1", socksPort.toUShort()))
                    } else {
                        Triple(server.host, server.port, null)
                    }
                }
                activeForwardId = createdForwardId
                val verboseBuffer = ConcurrentLinkedQueue<String>()
                val nextSession = RdpSession(
                    sessionId = UUID.randomUUID().toString(),
                    host = targetHost,
                    port = targetPort,
                    username = server.username,
                    password = password,
                    domain = server.rdpConfig.domain,
                    width = server.rdpConfig.width,
                    height = server.rdpConfig.height,
                    useNla = server.rdpConfig.useNla,
                    colorDepth = server.rdpConfig.colorDepth,
                    onDisconnected = {
                        scope.launch {
                            if (session === createdSession) {
                                diagnosticsText = appendViewerDiagnostics(diagnosticsText, drainViewerDiagnostics(verboseBuffer).orEmpty())
                                disconnect("Disconnected")
                            }
                        }
                    },
                    verboseBuffer = verboseBuffer,
                    socksProxy = socksProxy
                )
                createdSession = nextSession
                nextSession.onConnected = { width, height ->
                    scope.launch {
                        if (session === nextSession) {
                            isConnecting = false
                            status = "Connected ${width}x$height"
                            onConnectionEvent(ConnectionEventLevel.Success, "RDP connected to ${server.host}:${server.port}.")
                        }
                    }
                }
                nextSession.onFrameUpdate = { bitmap ->
                    scope.launch {
                        if (session === nextSession) frame = bitmap
                    }
                }
                nextSession.onCursorUpdate = { bitmap, hotX, hotY ->
                    scope.launch {
                        if (session === nextSession) {
                            cursorBitmap = bitmap
                            cursorHotspot = hotX to hotY
                        }
                    }
                }
                nextSession.onCursorPosition = { x, y ->
                    scope.launch {
                        if (session === nextSession) lastRemotePoint = x to y
                    }
                }
                nextSession.onError = { error ->
                    scope.launch {
                        if (session === nextSession && errorReported.compareAndSet(false, true)) {
                            val chunk = nextSession.drainVerboseLog().orEmpty()
                            diagnosticsText = appendViewerDiagnostics(diagnosticsText, chunk)
                            val message = error.message ?: error::class.java.simpleName
                            status = message
                            isConnecting = false
                            onConnectionEvent(ConnectionEventLevel.Error, "RDP failed: $message")
                        }
                    }
                }
                session = nextSession
                withContext(Dispatchers.IO) { nextSession.start() }
            } catch (e: CancellationException) {
                val toClose = createdSession
                val forwardToStop = createdForwardId
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                    runCatching { toClose?.close() }
                    if (forwardToStop != null) runCatching { sshTransport.stopForward(forwardToStop) }
                }
                throw e
            } catch (error: Exception) {
                val message = error.message ?: error::class.java.simpleName
                if (errorReported.compareAndSet(false, true)) {
                    onConnectionEvent(ConnectionEventLevel.Error, "RDP failed: $message")
                }
                val toClose = createdSession
                val forwardToStop = createdForwardId ?: activeForwardId
                session = null
                activeForwardId = null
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
    LaunchedEffect(session) {
        while (session != null) {
            session?.drainVerboseLog()?.let { chunk ->
                diagnosticsText = appendViewerDiagnostics(diagnosticsText, chunk)
            }
            delay(750L)
        }
    }

    DisposableEffect(server.id) {
        onDispose {
            inputQueue.close()
            connectJob?.cancel()
            val toClose = session
            val forwardToStop = activeForwardId
            session = null
            activeForwardId = null
            if (toClose != null || forwardToStop != null) {
                Thread({
                    runCatching { toClose?.close() }
                    if (forwardToStop != null) {
                        kotlinx.coroutines.runBlocking {
                            runCatching { sshTransport.stopForward(forwardToStop) }
                        }
                    }
                }, "rdp-dispose").apply { isDaemon = true; start() }
            }
        }
    }

    val activeSession = session != null || isConnecting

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
                Text("RDP ${server.host}:${server.port} · $status", color = DeckColors.SecondaryText, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
                    val activeRdp = session ?: return@pointerInteropFilter false
                    if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
                        if (dragActive) enqueueInput { activeRdp.sendMouseButton(MouseButton.LEFT, false) }
                        dragActive = false
                        downScreenPoint = null
                        return@pointerInteropFilter true
                    }
                    val remote = remotePoint(event.x, event.y)
                    if (remote == null) {
                        if (event.actionMasked == MotionEvent.ACTION_UP) {
                            if (dragActive) enqueueInput { activeRdp.sendMouseButton(MouseButton.LEFT, false) }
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
                            enqueueInput { activeRdp.sendMouseMove(remote.first, remote.second) }
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val start = downScreenPoint
                            if (!dragActive && start != null && (abs(event.x - start.first) > touchSlop || abs(event.y - start.second) > touchSlop)) {
                                dragActive = true
                                enqueueInput { activeRdp.sendMouseButton(MouseButton.LEFT, true) }
                            }
                            lastRemotePoint = remote
                            enqueueInput { activeRdp.sendMouseMove(remote.first, remote.second) }
                            true
                        }
                        MotionEvent.ACTION_UP -> {
                            val wasDrag = dragActive
                            val isLongPress = event.eventTime - downAtMillis >= ViewConfiguration.getLongPressTimeout()
                            lastRemotePoint = remote
                            enqueueInput {
                                activeRdp.sendMouseMove(remote.first, remote.second)
                                when {
                                    wasDrag -> activeRdp.sendMouseButton(MouseButton.LEFT, false)
                                    isLongPress -> activeRdp.sendMouseClick(remote.first, remote.second, MouseButton.RIGHT)
                                    else -> activeRdp.sendMouseClick(remote.first, remote.second, MouseButton.LEFT)
                                }
                            }
                            dragActive = false
                            downScreenPoint = null
                            true
                        }
                        MotionEvent.ACTION_SCROLL -> {
                            val vscroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                            if (vscroll == 0f) return@pointerInteropFilter false
                            val delta = if (vscroll > 0f) 120 else -120
                            lastRemotePoint = remote
                            enqueueInput {
                                activeRdp.sendMouseMove(remote.first, remote.second)
                                activeRdp.sendMouseWheel(vertical = true, delta = delta)
                            }
                            true
                        }
                        MotionEvent.ACTION_BUTTON_PRESS -> {
                            if (event.actionButton == MotionEvent.BUTTON_SECONDARY) {
                                lastRemotePoint = remote
                                enqueueInput { activeRdp.sendMouseClick(remote.first, remote.second, MouseButton.RIGHT) }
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
                Image(bitmap = bitmap.asImageBitmap(), contentDescription = "RDP framebuffer", modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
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
                diagnosticsText.takeIf { it.isNotBlank() }?.let { diagnostics ->
                    Text(diagnostics, color = DeckColors.SecondaryText, fontSize = 11.sp, maxLines = 4, overflow = TextOverflow.Ellipsis)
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
                        val activeRdp = session
                        val text = remoteText
                        if (activeRdp != null && text.isNotEmpty()) {
                            enqueueInput {
                                typeRdpText(
                                    text = text,
                                    sendKey = { scancode, pressed -> activeRdp.sendKey(scancode, pressed) },
                                    sendUnicode = { codepoint ->
                                        activeRdp.sendUnicodeKey(codepoint, true)
                                        activeRdp.sendUnicodeKey(codepoint, false)
                                    }
                                )
                            }
                        }
                    }
                    CircleIconButton("clip", "Set remote clipboard", modifier = Modifier.size(48.dp)) {
                        val activeRdp = session
                        val text = remoteText
                        if (activeRdp != null) {
                            enqueueInput { activeRdp.sendClipboardText(text) }
                        }
                    }
                }
            }
        }
    }
}

internal fun appendViewerDiagnostics(existing: String, chunk: String, maxChars: Int = 4096): String {
    val next = listOf(existing, chunk.trim())
        .filter { it.isNotBlank() }
        .joinToString("\n")
    return next.takeLast(maxChars.coerceAtLeast(1))
}

internal fun drainViewerDiagnostics(buffer: ConcurrentLinkedQueue<String>): String? {
    if (buffer.isEmpty()) return null
    val lines = mutableListOf<String>()
    while (true) {
        lines += buffer.poll() ?: break
    }
    return lines.joinToString("\n").takeIf { it.isNotBlank() }
}

private val RdpViewerCleanupScope = kotlinx.coroutines.CoroutineScope(
    kotlinx.coroutines.SupervisorJob() + Dispatchers.IO
)
