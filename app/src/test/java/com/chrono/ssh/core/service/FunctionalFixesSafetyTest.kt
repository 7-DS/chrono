package com.chrono.ssh.core.service

import com.chrono.ssh.core.model.DiskMetrics
import com.chrono.ssh.core.model.FilesystemMetric
import com.chrono.ssh.core.model.MemoryMetrics
import com.chrono.ssh.core.rclone.ConfigOption
import com.chrono.ssh.core.rclone.ConfigState
import com.chrono.ssh.core.rclone.RcloneConfigParseResult
import com.chrono.ssh.core.rclone.RcloneConfigParser
import com.chrono.ssh.core.rdp.typeRdpText
import com.chrono.ssh.core.service.rclone.RclonePathPolicy
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FunctionalFixesSafetyTest {
    @Test
    fun prootSafeOutputFileAndSymlinkRejectEscapes() {
        val root = Files.createTempDirectory("proot-safe-test").toFile()
        try {
            val valid = LocalProotRuntime.safeOutputFile(root, "bin/busybox")
            assertTrue(valid.canonicalPath.startsWith(root.canonicalPath + File.separator))

            var traversalFailed = false
            try {
                LocalProotRuntime.safeOutputFile(root, "../escape")
            } catch (_: IllegalArgumentException) {
                traversalFailed = true
            }
            assertTrue(traversalFailed)

            val linkFile = File(root, "bin/sh")
            LocalProotRuntime.validateSymlinkTarget(root.canonicalFile, linkFile, "busybox")
            LocalProotRuntime.validateSymlinkTarget(root.canonicalFile, linkFile, "/bin/busybox")

            var symlinkEscapeFailed = false
            try {
                LocalProotRuntime.validateSymlinkTarget(root.canonicalFile, linkFile, "../../etc/passwd")
            } catch (_: IllegalArgumentException) {
                symlinkEscapeFailed = true
            }
            assertTrue(symlinkEscapeFailed)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun etBootstrapProposalUsesUniqueTokens() {
        val first = EtBootstrapProposal.create()
        val second = EtBootstrapProposal.create()
        assertEquals(16, first.clientId.length)
        assertEquals(32, first.passkey.length)
        assertNotEquals(first.passkey, second.passkey)
    }

    @Test
    fun rcloneAndSmbStripPrefixesOnlyAtSegmentBoundaries() {
        assertEquals("backup/a", RclonePathPolicy.remotePath("drive", "/drive/backup/a"))
        assertEquals("drive-backup/a", RclonePathPolicy.remotePath("drive", "/drive-backup/a"))
        assertEquals("/", RclonePathPolicy.remotePath("drive", "/drive"))

        assertEquals("/docs/a.txt", SmbFileShareClient.stripSmbSharePrefix("/media/docs/a.txt", "media"))
        assertEquals("/media-archive/a.txt", SmbFileShareClient.stripSmbSharePrefix("/media-archive/a.txt", "media"))
        assertEquals("/", SmbFileShareClient.stripSmbSharePrefix("/media", "media"))
    }

    @Test
    fun metricsParseAddressesHandlesMissingInet() {
        val collector = SshMetricsCollector()
        val parsed = collector.parseAddresses(
            """
            1: lo: <LOOPBACK,UP> mtu 65536 inet 127.0.0.1/8 scope host lo
            2: eth0: <BROADCAST,MULTICAST,UP> mtu 1500 qdisc fq_codel
            """.trimIndent()
        )
        assertEquals("127.0.0.1/8", parsed["lo"])
        assertEquals("--", parsed["eth0"])
    }

    @Test
    fun rdpTypeTextCollapsesCrlfAndPreservesSurrogatePairs() {
        val keys = mutableListOf<Pair<Int, Boolean>>()
        val unicode = mutableListOf<Int>()
        typeRdpText(
            text = "a\r\n😀",
            sendKey = { sc, down -> keys += sc to down },
            sendUnicode = { cp -> unicode += cp }
        )
        // 'a' down/up + single Enter (0x1C) down/up
        assertEquals(listOf(0x1E to true, 0x1E to false, 0x1C to true, 0x1C to false), keys)
        // Full emoji code point U+1F600
        assertEquals(listOf(0x1F600), unicode)
    }

    @Test
    fun sftpFallbackPolicyRejectsGenericFailure() {
        assertFalse(SftpUploadFallbackPolicy.shouldTryDirectUpload(RuntimeException("Connection failure")))
        assertTrue(SftpUploadFallbackPolicy.shouldTryDirectUpload(RuntimeException("Cannot overwrite target file")))
    }

    @Test
    fun tmuxCommandBuilderQuotesCustomBinary() {
        val cmd = TmuxCommandBuilder.newSession("work", "/opt/my tmux/bin/tmux")
        assertTrue(cmd.contains("'/opt/my tmux/bin/tmux'"))
    }

    @Test
    fun rcloneAuthUrlTrimsTrailingPunctuationAndIgnoresEmptySection() {
        val state = ConfigState(
            state = "ok",
            option = ConfigOption(
                name = "token",
                help = "Visit https://example.com/oauth?x=1).",
                default = "",
                required = true,
                isPassword = false,
                type = "string"
            ),
            error = ""
        )
        assertEquals("https://example.com/oauth?x=1", state.authUrl)

        val parsed = RcloneConfigParser.parse("[]\ntype = drive\n\n[gdrive]\ntype = drive\n")
        assertTrue(parsed is RcloneConfigParseResult.Success)
        val remotes = (parsed as RcloneConfigParseResult.Success).remotes
        assertEquals(listOf("gdrive"), remotes.map { it.name })
    }

    @Test
    fun serverMetricsUsagePercentClampsAndGuardsNaN() {
        assertEquals(0, MemoryMetrics(usedMb = 100, totalMb = 0, swapUsedMb = 0, swapTotalMb = 0).usagePercent)
        assertEquals(100, MemoryMetrics(usedMb = 200, totalMb = 100, swapUsedMb = 0, swapTotalMb = 0).usagePercent)
        assertEquals(0, DiskMetrics(usedGb = Float.NaN, totalGb = 100f, readPerSecond = "", writePerSecond = "").usagePercent)
        assertEquals(0, FilesystemMetric("/", "ext4", usedGb = -10f, totalGb = 100f).usagePercent)
        assertEquals(100, FilesystemMetric("/", "ext4", usedGb = 150f, totalGb = 100f).usagePercent)
    }

    @Test
    fun sanitizeKeyLoaderErrorRedactsAllUserPaths() {
        val redacted = sanitizeKeyLoaderError("Failed /data/user/10/com.chrono.ssh/cache/ssh-keys/k.key and /data/data/com.chrono.ssh/cache/ssh-keys/k2.key")
        assertFalse(redacted.contains("k.key"))
        assertFalse(redacted.contains("k2.key"))
        assertTrue(redacted.contains("<temporary-key-file>"))
    }

    @Test
    fun dfParserPreservesSpacesInMountPoints() {
        val output = """
            Filesystem     Type  1024-blocks    Used Available Capacity Mounted on
            /dev/sdb1      ext4   104857600  10485760  94371840      10% /media/My Drive
        """.trimIndent()
        val parsed = com.chrono.ssh.core.metrics.LinuxMetricParsers.parseDfFilesystems(output)
        assertEquals(1, parsed.size)
        assertEquals("/media/My Drive", parsed.first().mountPoint)
    }

    @Test
    fun smartParserReturnsNullHealthWhenStatusAbsent() {
        val json = """
            {
              "device": {"name": "/dev/sda"},
              "model_name": "Samsung SSD",
              "ata_smart_attributes": {"table": [{"name": "Power_On_Hours", "raw": {"string": "1234"}}]}
            }
        """.trimIndent()
        val parsed = com.chrono.ssh.core.metrics.LinuxMetricParsers.parseSmartDisks(json)
        assertEquals(1, parsed.size)
        assertEquals(null, parsed.first().healthy)
    }

    @Test
    fun vnStatParserHandlesBracesInStringsAndLargeLongCounters() {
        val exactBytes = 9_007_199_254_740_993L // > 2^53 (would lose precision via Double)
        val json = """
            {
              "interfaces": [
                {
                  "name": "eth0",
                  "description": "ignored { [ ] } braces",
                  "traffic": {
                    "day": [
                      {"date": {"year": 2026, "month": 12, "day": 28}, "rx": $exactBytes, "tx": 42}
                    ]
                  }
                }
              ]
            }
        """.trimIndent()
        val usage = VnStatParser.parse(json)
        assertEquals(exactBytes, usage?.day?.receivedBytes)
        assertEquals(42L, usage?.day?.transmittedBytes)
        assertEquals(exactBytes + 42L, usage?.day?.totalBytes)
    }

    @Test
    fun sshKeyGeneratorProducesValidKeysAfterBufferZeroing() {
        val ed = SshKeyGenerator.ed25519("test@host")
        assertTrue(ed.privateKeyPem.startsWith("-----BEGIN OPENSSH PRIVATE KEY-----"))
        assertTrue(ed.authorizedPublicKey.startsWith("ssh-ed25519 "))
        val rsa = SshKeyGenerator.rsa("test@host", bits = 2048)
        assertTrue(rsa.privateKeyPem.startsWith("-----BEGIN OPENSSH PRIVATE KEY-----"))
        assertTrue(rsa.authorizedPublicKey.startsWith("ssh-rsa "))
    }

    @Test
    fun terminalViewportCellClampsToUpperBounds() {
        val cell = com.chrono.ssh.ui.terminal.terminalViewportCellForPoint(
            x = 10_000f,
            y = 10_000f,
            cellWidthPx = 10,
            cellHeightPx = 20,
            maxColumns = 80,
            maxRows = 24
        )
        assertEquals(79 to 23, cell)
    }

    @Test
    fun androidSshjCompatPrioritizesEd25519AheadOfLegacyRsa() {
        val config = net.schmizz.sshj.DefaultConfig()
        AndroidSshjCompat.prepare(config)
        val names = config.keyAlgorithms.map { it.name }
        assertTrue(names.indexOf("ssh-ed25519") in 0 until names.indexOf("ssh-rsa"))
    }
}
