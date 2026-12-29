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

    @Test
    fun appLockCrashRecoveryIgnoresUnrelatedFingerprintAndFutureCrashes() {
        val now = 10_000_000L
        val sshHostKeyCrash = com.chrono.ssh.core.model.CrashLogEntry(
            id = "ssh-1",
            atEpochMillis = now - 5_000L,
            threadName = "io",
            throwableClass = "java.lang.IllegalStateException",
            message = "Host key fingerprint mismatch",
            stackTrace = "com.chrono.ssh.core.service.SshjTransport"
        )
        val badBase64Crash = sshHostKeyCrash.copy(
            id = "b64-1",
            message = "Illegal base64 character",
            stackTrace = "com.chrono.ssh.core.service.HostShareQrCodec"
        )
        val futureLockCrash = sshHostKeyCrash.copy(
            id = "fut-1",
            atEpochMillis = now + 60_000L,
            message = "AppLockScreen failed",
            stackTrace = "com.chrono.ssh.ui.AppLockScreen"
        )
        assertFalse(AppLockCrashRecoveryPolicy.shouldDisableAppLockAfterCrash(listOf(sshHostKeyCrash), now))
        assertFalse(AppLockCrashRecoveryPolicy.shouldDisableAppLockAfterCrash(listOf(badBase64Crash), now))
        assertFalse(AppLockCrashRecoveryPolicy.shouldDisableAppLockAfterCrash(listOf(futureLockCrash), now))
    }

    @Test
    fun snippetShareLinkForcesSafeConfirmationDefaults() {
        val decoded = HostShareLinkCodec.decodeSnippet(
            "chronossh://snippet?id=s1&name=Check&command=ls+-la&autoRun=true&confirm=false"
        )
        checkNotNull(decoded)
        assertFalse(decoded.autoRun)
        assertTrue(decoded.confirmBeforeRun)
    }

    @Test
    fun wakeOnLanPolicyValidatesBroadcastSyntactically() {
        assertEquals("255.255.255.255", WakeOnLanPolicy.normalizeBroadcast(""))
        assertEquals("192.168.1.255", WakeOnLanPolicy.normalizeBroadcast("192.168.1.255"))
        assertEquals("router.local", WakeOnLanPolicy.normalizeBroadcast("router.local"))
        assertEquals(null, WakeOnLanPolicy.normalizeBroadcast("bad host with spaces!"))
    }

    @Test
    fun tmuxEscapeBinQuotesLeadingDash() {
        assertEquals("tmux", TmuxCommandBuilder.escapeBin("tmux"))
        assertEquals("'-L'", TmuxCommandBuilder.escapeBin("-L"))
    }

    @Test
    fun deleteTreeSafelyDoesNotFollowDirectorySymlink() {
        val tempRoot = kotlin.io.path.createTempDirectory("chrono-symlink-del-").toFile()
        try {
            val outsideDir = java.io.File(tempRoot, "outside").apply { mkdirs() }
            val outsideSentinel = java.io.File(outsideDir, "keep.txt").apply { writeText("safe") }
            val treeDir = java.io.File(tempRoot, "tree").apply { mkdirs() }
            val link = java.io.File(treeDir, "link")
            java.nio.file.Files.createSymbolicLink(link.toPath(), outsideDir.toPath())

            LocalProotRuntime.deleteTreeSafely(treeDir)

            assertFalse(treeDir.exists())
            assertTrue(outsideSentinel.exists())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun bootstrapToStringRedactsSecretsAndEndpointKeyNormalizes() {
        val et = EtBootstrap(serverHost = "example.com", port = 2022, clientId = "id1", passkey = "super-secret-passkey")
        assertFalse(et.toString().contains("super-secret-passkey"))
        val mosh = MoshBootstrap(serverIp = "127.0.0.1", port = 60001, key = "ABCDEFGHIJKLMNOPQRSTUV")
        assertFalse(mosh.toString().contains("ABCDEFGHIJKLMNOPQRSTUV"))
        assertEquals(
            com.chrono.ssh.core.data.openSshImportEndpointKey("example.com", 22, "admin"),
            com.chrono.ssh.core.data.openSshImportEndpointKey("EXAMPLE.COM.", 22, "Admin")
        )
    }

    @Test
    fun openSshConfigParserHandlesEqualsDelimiter() {
        val parsed = OpenSshConfigParser.parse(
            """
            Host=mybox
              HostName=example.com
              User=deploy
              Port=2222
            """.trimIndent()
        )
        assertEquals(1, parsed.size)
        assertEquals("mybox", parsed.first().alias)
        assertEquals("example.com", parsed.first().hostName)
        assertEquals("deploy", parsed.first().user)
        assertEquals(2222, parsed.first().port)
    }

    @Test
    fun hostOsDetectorUnescapesInSinglePass() {
        val os = HostOsDetector.parse("""PRETTY_NAME="Foo \\\"Bar\""""", "")
        assertEquals("""Foo \"Bar"""", os?.name)
    }

    @Test
    fun vnStatParserSurvivesStrayClosingBraceAndSaturatesOverflow() {
        val json = """
            } {"interfaces":[{"name":"eth0","traffic":{"day":[{"date":{"year":2026,"month":12,"day":28},"rx":{"value":999999999,"unit":"TiB"},"tx":1}]}}]}
        """.trimIndent()
        val usage = VnStatParser.parse(json)
        assertEquals(Long.MAX_VALUE, usage?.day?.receivedBytes)
        assertEquals(1L, usage?.day?.transmittedBytes)
    }

    @Test
    fun linuxMetricParsersHandleHugeStatFsAndSmartRawHours() {
        val disk = com.chrono.ssh.core.metrics.LinuxMetricParsers.parseStatFilesystem("10000000000000000 5000000000000000 4096")
        assertTrue(disk != null && disk.totalGb.isFinite() && disk.totalGb > 0f)

        val smart = com.chrono.ssh.core.metrics.LinuxMetricParsers.parseSmartDisks(
            """
            {
              "device": {"name": "/dev/sda"},
              "model_name": "SSD",
              "ata_smart_attributes": {"table": [{"name": "Power_On_Hours", "raw": {"string": "12345 (12 34 56)"}}]}
            }
            """.trimIndent()
        )
        assertEquals(12345, smart.firstOrNull()?.powerOnHours)
    }

    @Test
    fun extractTarSupportsGnuLongNameHeader() {
        val tempRoot = kotlin.io.path.createTempDirectory("chrono-tar-long-").toFile()
        try {
            val longPath = "a/".repeat(60) + "file.txt"
            val payload = "hello".toByteArray(Charsets.UTF_8)
            val baos = java.io.ByteArrayOutputStream()
            fun writeHeader(name: String, size: Int, type: Char) {
                val h = ByteArray(512)
                name.toByteArray(Charsets.UTF_8).copyInto(h, 0, 0, minOf(name.length, 100))
                "0000644\u0000".toByteArray().copyInto(h, 100)
                String.format("%011o\u0000", size).toByteArray().copyInto(h, 124)
                h[156] = type.code.toByte()
                baos.write(h)
            }
            fun writeData(bytes: ByteArray) {
                baos.write(bytes)
                val pad = (512 - (bytes.size % 512)) % 512
                if (pad > 0) baos.write(ByteArray(pad))
            }
            val longBytes = (longPath + "\u0000").toByteArray(Charsets.UTF_8)
            writeHeader("././@LongLink", longBytes.size, 'L')
            writeData(longBytes)
            writeHeader(longPath.take(99), payload.size, '0')
            writeData(payload)
            baos.write(ByteArray(1024))

            LocalProotRuntime.extractTar(java.io.ByteArrayInputStream(baos.toByteArray()), tempRoot)
            assertEquals("hello", java.io.File(tempRoot, longPath).readText())
        } finally {
            LocalProotRuntime.deleteTreeSafely(tempRoot)
        }
    }

    @Test
    fun rcloneConfigParserStripsBom() {
        val parsed = com.chrono.ssh.core.rclone.RcloneConfigParser.parse("\uFEFF[gdrive]\ntype = drive\n")
        assertTrue(parsed is com.chrono.ssh.core.rclone.RcloneConfigParseResult.Success)
        val remotes = (parsed as com.chrono.ssh.core.rclone.RcloneConfigParseResult.Success).remotes
        assertEquals(1, remotes.size)
        assertEquals("gdrive", remotes.first().name)
        assertEquals("drive", remotes.first().type)
    }

    @Test
    fun metricFormattersHandleDashNoSpaceAndIecUnits() {
        assertEquals("5.00 G", MetricFormatters.homeUsageOrRateLabel("--", "5.00 G"))
        assertEquals("512.00" to "B/s", MetricFormatters.amountAndUnitLabel("512B/s"))
        assertTrue(MetricFormatters.isTinyRateLabel("512 KiB/s".replace("512", "0.5")))
        assertEquals("1.00" to "M/s", MetricFormatters.amountAndUnitLabel("1.00 MiB/s"))
        assertTrue(MetricFormatters.rateMagnitude("512B/s") > 0f)
    }

    @Test
    fun vncProtocolVersionUsesAsciiDigitsAndClientCutTextIsBounded() {
        val prevLocale = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale("ar", "EG"))
            val out = java.io.ByteArrayOutputStream()
            com.chrono.ssh.core.vnc.protocol.ProtocolVersion(3, 8).encode(out)
            assertEquals("RFB 003.008\n", out.toString(Charsets.US_ASCII.name()))
        } finally {
            java.util.Locale.setDefault(prevLocale)
        }

        val badHeader = runCatching {
            com.chrono.ssh.core.vnc.protocol.ProtocolVersion.decode(
                java.io.ByteArrayInputStream("RFB 003.008X".toByteArray(Charsets.US_ASCII))
            )
        }
        assertTrue(badHeader.isFailure)

        val hugeCut = java.io.ByteArrayOutputStream()
        com.chrono.ssh.core.vnc.protocol.ClientCutText("A".repeat(4 * 1024 * 1024 + 100)).encode(hugeCut)
        val encoded = hugeCut.toByteArray()
        assertEquals(8 + 4 * 1024 * 1024, encoded.size)
    }

    @Test
    fun backupSettingsImportPreservesUnexportedFields() {
        val existing = com.chrono.ssh.core.model.AppSettings(
            themeModeName = "System",
            themeFamilyId = "default",
            appAccentColorHex = "#33AAFF",
            homeHeadingFontPath = "/data/user/0/com.chrono.ssh/files/heading-fonts/home.ttf",
            serverCardLatencyVisible = false
        )
        val fields = listOf("Dark", "default", "14", "12000", "Block", "Tokyo Night", "JetBrains Mono", "true", "true")
        val imported = com.chrono.ssh.core.data.BackupSettingsImportPolicy.importedSettings(fields, existing)
        checkNotNull(imported)
        assertEquals("#33AAFF", imported.appAccentColorHex)
        assertEquals("/data/user/0/com.chrono.ssh/files/heading-fonts/home.ttf", imported.homeHeadingFontPath)
        assertEquals(false, imported.serverCardLatencyVisible)
    }

    @Test
    fun backupImportPrunesMultiHopProxyJumpCycles() {
        fun server(id: String, jumpTo: String?) = com.chrono.ssh.core.model.ServerProfile(
            id = id,
            name = id,
            host = "$id.example.com",
            port = 22,
            username = "root",
            group = "",
            tags = emptyList(),
            osName = "Linux",
            osVersion = "",
            accent = com.chrono.ssh.core.model.ServerAccent("Blue", 0xFF2563EB),
            credentialId = null,
            terminalProfileId = "term-default",
            monitoringConfig = com.chrono.ssh.core.model.MonitoringConfig(
                enabled = true,
                pollIntervalSeconds = 15,
                useOptionalAgent = false
            ),
            proxyJumpHostId = jumpTo
        )
        val result = com.chrono.ssh.core.data.BackupImportReferencePolicy.prune(
            servers = listOf(
                server("a", "b"),
                server("b", "c"),
                server("c", "a"),
                server("d", "b")
            ),
            credentials = emptyList(),
            forwards = emptyList(),
            terminalSessions = emptyList(),
            sftpBookmarks = emptyList(),
            transfers = emptyList()
        )
        val byId = result.servers.associateBy { it.id }
        for (s in result.servers) {
            val jump = s.proxyJumpHostId?.let { byId[it] } ?: continue
            assertFalse(com.chrono.ssh.core.service.ProxyJumpPolicy.createsCycle(s, jump, result.servers))
        }
        assertEquals("b", byId["d"]?.proxyJumpHostId)
        assertTrue(result.servers.any { it.id in setOf("a", "b", "c") && it.proxyJumpHostId == null })
    }

    @Test
    fun extractTarSkipsRootDotSlashAndKeepsOwnerWritable() {
        val tempRoot = java.nio.file.Files.createTempDirectory("chrono-tar-root-test").toFile()
        try {
            val baos = java.io.ByteArrayOutputStream()
            fun writeHeader(name: String, type: Char, size: Int, mode: String = "0000644") {
                val header = ByteArray(512)
                val nameBytes = name.toByteArray(Charsets.US_ASCII)
                System.arraycopy(nameBytes, 0, header, 0, nameBytes.size)
                System.arraycopy(mode.toByteArray(Charsets.US_ASCII), 0, header, 100, mode.length)
                val sizeStr = String.format(java.util.Locale.US, "%011o", size)
                System.arraycopy(sizeStr.toByteArray(Charsets.US_ASCII), 0, header, 124, sizeStr.length)
                header[156] = type.code.toByte()
                System.arraycopy("ustar".toByteArray(Charsets.US_ASCII), 0, header, 257, 5)
                baos.write(header)
            }
            writeHeader("./", '5', 0, "0000755")
            val content = "ok".toByteArray(Charsets.US_ASCII)
            writeHeader("./readonly.txt", '0', content.size, "0000444")
            baos.write(content)
            baos.write(ByteArray((512 - (content.size % 512)) % 512))
            baos.write(ByteArray(1024))

            LocalProotRuntime.extractTar(java.io.ByteArrayInputStream(baos.toByteArray()), tempRoot)
            val extracted = java.io.File(tempRoot, "readonly.txt")
            assertEquals("ok", extracted.readText())
            assertTrue(extracted.canWrite())
        } finally {
            LocalProotRuntime.deleteTreeSafely(tempRoot)
        }
    }

    @Test
    fun extractTarSupportsHardlinkInsideRootAndRejectsEscapingTarget() {
        val tempRoot = java.nio.file.Files.createTempDirectory("chrono-tar-hardlink-test").toFile()
        try {
            val baos = java.io.ByteArrayOutputStream()
            fun writeHeader(name: String, type: Char, size: Int, linkName: String = "") {
                val header = ByteArray(512)
                val nameBytes = name.toByteArray(Charsets.US_ASCII)
                System.arraycopy(nameBytes, 0, header, 0, nameBytes.size)
                System.arraycopy("0000755".toByteArray(Charsets.US_ASCII), 0, header, 100, 7)
                val sizeStr = String.format(java.util.Locale.US, "%011o", size)
                System.arraycopy(sizeStr.toByteArray(Charsets.US_ASCII), 0, header, 124, sizeStr.length)
                header[156] = type.code.toByte()
                if (linkName.isNotEmpty()) {
                    val linkBytes = linkName.toByteArray(Charsets.US_ASCII)
                    System.arraycopy(linkBytes, 0, header, 157, linkBytes.size)
                }
                System.arraycopy("ustar".toByteArray(Charsets.US_ASCII), 0, header, 257, 5)
                baos.write(header)
            }
            val content = "busybox-bin".toByteArray(Charsets.US_ASCII)
            writeHeader("./bin/busybox", '0', content.size)
            baos.write(content)
            baos.write(ByteArray((512 - (content.size % 512)) % 512))
            writeHeader("./bin/sh", '1', 0, "./bin/busybox")
            baos.write(ByteArray(1024))

            LocalProotRuntime.extractTar(java.io.ByteArrayInputStream(baos.toByteArray()), tempRoot)
            val linked = java.io.File(tempRoot, "bin/sh")
            assertTrue(linked.exists())
            assertEquals("busybox-bin", linked.readText())

            val escaped = runCatching {
                LocalProotRuntime.resolveHardlinkTarget(tempRoot.canonicalFile, "../etc/passwd")
            }
            assertTrue(escaped.isFailure)
        } finally {
            LocalProotRuntime.deleteTreeSafely(tempRoot)
        }
    }

    @Test
    fun vncTlsHostKeyNormalizesAndRoundTripsPersistencePolicy() {
        val logicalHost = com.chrono.ssh.ui.screens.vncTlsHostKey("  VNC.Example.COM. ")
        assertEquals("vnc-tls:vnc.example.com", logicalHost)
        val built = com.chrono.ssh.ui.screens.buildVncTlsKnownHost(
            host = "VNC.Example.COM.",
            port = 5900,
            algorithm = "SHA256withRSA",
            fingerprint = "SHA256:abc123def456",
            nowEpochMillis = 1234L
        )
        val normalized = KnownHostPersistencePolicy.normalizeLoaded(built)
        assertTrue(normalized != null && normalized.trusted)
        assertEquals("vnc-tls:vnc.example.com", normalized?.host)
        assertEquals(5900, normalized?.port)
        val matched = com.chrono.ssh.ui.screens.findVncTlsKnownHost(listOfNotNull(normalized), logicalHost, 5900)
        assertEquals(built.fingerprint, matched?.fingerprint)
        // Must not collide with an SSH known-host lookup on the same plain hostname.
        assertEquals(null, com.chrono.ssh.ui.screens.findVncTlsKnownHost(listOfNotNull(normalized), "vnc.example.com", 5900))
    }
}
