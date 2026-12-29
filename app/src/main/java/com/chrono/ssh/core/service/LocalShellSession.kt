package com.chrono.ssh.core.service

import android.content.Context
import android.os.ParcelFileDescriptor
import com.chrono.ssh.core.model.ProotProfileConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class LocalShellSession(
    override val serverId: String,
    context: Context,
    label: String,
    prootConfig: ProotProfileConfig = ProotProfileConfig()
) : SshSession {
    override val id: String = "local-$serverId-${UUID.randomUUID()}"
    private val transcript = StringBuilder()
    @Volatile private var outputSink: (ByteArray) -> Unit = {}
    @Volatile private var closeHandler: () -> Unit = {}
    private val closed = AtomicBoolean(false)
    private val reaped = AtomicBoolean(false)
    private val readerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var masterFd = -1
    @Volatile private var childPid = -1
    private val masterPfd: ParcelFileDescriptor
    private val inputStream: FileInputStream
    private val outputStream: FileOutputStream
    val prootBacked: Boolean

    init {
        val command = LocalProotRuntime.command(context, label, prootConfig)
        prootBacked = command.prootBacked
        val fork = PtyBridge.nativeForkPty(
            cmd = command.cmd,
            args = command.args,
            env = command.env,
            rows = 24,
            cols = 80
        )
        if (fork[0] < 0) throw SshFailure.Network("Local PTY failed to start: errno=${fork[1]}")
        masterFd = fork[0]
        childPid = fork[1]
        var pfd: ParcelFileDescriptor? = null
        try {
            pfd = ParcelFileDescriptor.adoptFd(masterFd)
            masterPfd = pfd
            inputStream = FileInputStream(masterPfd.fileDescriptor)
            outputStream = FileOutputStream(masterPfd.fileDescriptor)
        } catch (error: Throwable) {
            val pid = childPid
            childPid = -1
            masterFd = -1
            if (pfd != null) runCatching { pfd.close() } else runCatching { ParcelFileDescriptor.adoptFd(fork[0]).close() }
            if (pid > 0) {
                runCatching { android.os.Process.killProcess(pid) }
                runCatching { PtyBridge.nativeWaitPid(pid) }
            }
            throw error
        }

        readerScope.launch {
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            try {
                while (!closed.get()) {
                    val read = runCatching { inputStream.read(buffer) }.getOrElse { -1 }
                    if (read <= 0) break
                    val bytes = buffer.copyOf(read)
                    synchronized(transcript) {
                        appendBoundedTranscript(transcript, bytes.toString(Charsets.UTF_8))
                    }
                    runCatching { outputSink(bytes) }
                }
            } finally {
                val pid = childPid
                closePty()
                reapChildOnce(pid)
                closeHandler()
                readerScope.cancel()
            }
        }
    }

    override val transcriptPreview: String
        get() = synchronized(transcript) { transcript.toString().takeLast(1200) }
    override val isConnected: Boolean get() = !closed.get()

    override suspend fun execute(command: String, timeoutSeconds: Long): CommandResult = withContext(Dispatchers.IO) {
        val proc = ProcessBuilder(resolveShell(), "-c", command).redirectErrorStream(false).start()
        val maxBytes = 2 * 1024 * 1024
        val stdoutOut = java.io.ByteArrayOutputStream()
        val stderrOut = java.io.ByteArrayOutputStream()
        val stdoutReader = Thread({
            runCatching { proc.inputStream.use { copyBounded(it, stdoutOut, maxBytes) } }
        }, "chrono-local-stdout").apply { isDaemon = true; start() }
        val stderrReader = Thread({
            runCatching { proc.errorStream.use { copyBounded(it, stderrOut, maxBytes) } }
        }, "chrono-local-stderr").apply { isDaemon = true; start() }
        try {
            val finished = proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                runCatching { proc.inputStream.close() }
                runCatching { proc.errorStream.close() }
                runCatching { stdoutReader.join(500) }
                runCatching { stderrReader.join(500) }
                return@withContext CommandResult(command, -1, "", "Command timed out after ${timeoutSeconds}s.")
            }
            runCatching { stdoutReader.join(2_000) }
            runCatching { stderrReader.join(2_000) }
            CommandResult(
                command = command,
                exitCode = proc.exitValue(),
                stdout = stdoutOut.toString(Charsets.UTF_8.name()),
                stderr = stderrOut.toString(Charsets.UTF_8.name())
            )
        } finally {
            if (proc.isAlive) proc.destroyForcibly()
            runCatching { proc.inputStream.close() }
            runCatching { proc.errorStream.close() }
        }
    }

    private val fdLock = Any()

    override suspend fun resizeTerminal(columns: Int, rows: Int) {
        synchronized(fdLock) {
            val fd = masterFd
            if (!closed.get() && fd >= 0) {
                PtyBridge.nativeSetSize(fd, rows, columns)
            }
        }
    }

    override suspend fun writeTerminal(input: String) = withContext(Dispatchers.IO) {
        if (closed.get()) throw SshFailure.Network("Local shell is closed.")
        outputStream.write(input.toByteArray(Charsets.UTF_8))
        outputStream.flush()
    }

    override fun setTerminalOutputSink(onData: (ByteArray) -> Unit) {
        outputSink = onData
    }

    override fun setTerminalCloseHandler(onClosed: () -> Unit) {
        closeHandler = onClosed
    }

    override suspend fun close(): Unit = withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
        val pid = childPid
        closePty()
        reapChildOnce(pid)
        readerScope.cancel()
        Unit
    }

    private fun reapChildOnce(pid: Int) {
        if (pid > 0 && reaped.compareAndSet(false, true)) {
            runCatching { PtyBridge.nativeWaitPid(pid) }
        }
    }

    private fun copyBounded(input: java.io.InputStream, output: java.io.ByteArrayOutputStream, maxBytes: Int) {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            val allowed = (maxBytes - total).coerceAtLeast(0)
            if (allowed > 0) {
                val writeLen = minOf(read, allowed)
                output.write(buffer, 0, writeLen)
                total += writeLen
            }
        }
    }

    private fun closePty() {
        val pid: Int
        synchronized(fdLock) {
            if (!closed.compareAndSet(false, true)) return
            pid = childPid
            masterFd = -1
            childPid = -1
            runCatching { outputStream.close() }
            runCatching { inputStream.close() }
            runCatching { masterPfd.close() }
        }
        if (pid > 0) runCatching { android.os.Process.killProcess(pid) }
    }

    companion object {
        fun resolveShell(): String = when {
            File("/system/bin/sh").canExecute() -> "/system/bin/sh"
            File("/bin/sh").canExecute() -> "/bin/sh"
            else -> "sh"
        }

        fun localShellEnvironment(label: String, home: String = "/", tmp: String = "/tmp"): Array<String> = arrayOf(
            "TERM=xterm-256color",
            "HOME=$home",
            "PWD=$home",
            "PATH=/system/bin:/system/xbin:/bin:/usr/bin",
            "SHELL=${resolveShell()}",
            "TMPDIR=$tmp",
            "CHRONOSSH_SESSION=$label"
        )
    }
}
