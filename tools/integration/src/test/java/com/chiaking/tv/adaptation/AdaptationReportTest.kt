// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.adaptation

import com.chiaking.tv.common.SyntheticHost
import com.chiaking.tv.BuildConfig
import com.chiaking.tv.common.AudioRouteStatus
import com.chiaking.tv.platform.compat.HostPlatform
import com.chiaking.tv.platform.packs.PackType
import com.chiaking.tv.platform.packs.ProfileFixture
import com.chiaking.tv.session.*
import com.chiaking.tv.ui.screens.settings.adaptation.Page
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.detector.Detector
import com.google.zxing.qrcode.decoder.Decoder
import com.metallic.chiaki.lib.Codec
import com.squareup.moshi.Moshi
import org.junit.Assert.*
import org.junit.Test

class AdaptationReportTest {
    private val recent = PlaybackSnapshotSet(
        PlaybackVideo(Codec.CODEC_H265_HDR, 1920, 1080, 60, 6, 72, 2, 3, 7, 10, 4100),
        PlaybackSnapshot(AudioRouteStatus.FALLBACK, false, 8, 2),
        GripSnapshot(true, 200, 8, 1, 2, 0, DiagnosticRoute.WRITE_ACCEPTED, OutputLink.BLUETOOTH,
            256, 3, 2, 3, FeedbackPacking.PAIRED)
    )
    private val profiles = ProfileFixture.installed
    private fun pack(type: PackType) = ExtensionFact.resolve(profiles, profiles.active.single { it.key.type == type }.rule)
    private val device = InputFacts(0x054c, 0x0ce6, 0x1000411, listOf(0, 1, 17, 18), true,
        InputRole.GAMEPAD, pack(PackType.CONTROLLER))
    private val host = ProfileFixture.tv.copy(model = "客厅示例机 Test Box", release = "14")
    private val facts = DeviceEvidence(host, pack(PackType.HOST), profiles.catalog?.serial,
        Selection.HOST, null, 1, 0)
    private val adapter = Moshi.Builder().build().adapter(Map::class.java)
    private fun parse(report: AdaptationReport) = checkNotNull(adapter.fromJson(report.json))
    private fun report(issue: Symptom, reply: Answer): AdaptationReport {
        val tested = reply != Answer.NOT_TESTED
        val trial = if(tested) issue.exercise?.let {
            val probe = LocalExercise(it, 0)
            when(it) {
                Exercise.TRIGGER -> {
                    probe.analog(5, TriggerAxis.RTRIGGER, 92, 100)
                    probe.analog(5, TriggerAxis.RTRIGGER, 0, 200)
                    probe.analog(5, TriggerAxis.RTRIGGER, 97, 284)
                    probe.digital(5, TriggerSide.RIGHT, true, 125)
                }
                Exercise.BACK -> probe.key(9, TestKey.BACK, 158, TestKey.BACK, true, 111)
                Exercise.FACE -> probe.key(7, TestKey.BUTTON_X, 30, null, true, 220)
                Exercise.POINTER -> probe.pointer(3, PointerSource.MOUSE, 310)
                Exercise.DIRECTION -> probe.key(1, TestKey.DPAD_UP, 103, null, true, 20)
            }
            probe.finish(8000, if(issue.type == PackType.CONTROLLER) device else
                InputFacts(1046, 769, 0x301, emptyList(), true, InputRole.REMOTE, pack(PackType.PERIPHERAL)))
        } else null
        val input = when {
            trial != null -> facts.copy(device = trial.device, selection = Selection.TEST_EVENT,
                padAccess = if(issue.type == PackType.CONTROLLER) PadAccess(true, 0, null) else null)
            tested && issue in listOf(Symptom.AUDIO, Symptom.HEADPHONES) ->
                facts.copy(ports = AudioPorts(listOf(2, 8), listOf(5), false),
                    selection = if(issue == Symptom.AUDIO) Selection.HOST else Selection.AUDIO_PORTS)
            else -> facts.copy(selection = if(issue.type == PackType.HOST) Selection.HOST else Selection.UNCONFIRMED)
        }
        return AdaptationReport(BuildConfig.VERSION_CODE, issue, reply, input, trial,
            recent.takeIf { tested && issue.usesSession })
    }

    private fun decode(matrix: BitMatrix): String {
        val size = matrix.width - 8
        val data = BitMatrix(size)
        for(y in 0 until matrix.height) for(x in 0 until matrix.width) {
            if(matrix[x, y]) data.set(x - 4, y - 4)
        }
        return Decoder().decode(data).text
    }

    @Test fun allChoicesProduceDistinctOfflineReportsAndRoundTripUnchangedThroughQr() {
        val seen = mutableSetOf<String>()
        assertEquals(11, Symptom.entries.size)
        for(issue in Symptom.entries) for(reply in issue.answers) {
            val report = report(issue, reply)
            val fields = parse(report)
            assertTrue(seen.add(report.json))
            assertEquals("ctp-adaptation/1", fields["format"])
            assertEquals(issue.type.path, fields["category"])
            assertEquals(issue.code, fields["symptom"])
            assertEquals(mapOf("answer" to reply.code), fields["user"])
            assertEquals(report.json, decode(checkNotNull(reportMatrix(report.json))))
            if(reply == Answer.NOT_TESTED) {
                assertNull(fields["observed"])
                assertFalse("vid" in (fields["device"] as Map<*, *>))
                assertTrue(Unverified.TEST_NOT_RUN in report.missing)
            } else assertNotNull(fields["observed"])
        }
        assertEquals(53, seen.size)
    }

    @Test fun qrCanBeFoundWithTheFullDarkBackgroundNotJustDecodedAsRawData() {
        for(issue in listOf(Symptom.UNKNOWN_HOST, Symptom.TRIGGER_HOLD, Symptom.UNRECOGNIZED)) {
            for(answer in issue.answers) {
                val text = report(issue, answer).json
                val matrix = checkNotNull(reportMatrix(text))
                val scale = 5
                val margin = 24
                val side = matrix.width * scale + 2 * margin
                val pixels = BitMatrix(side)
                for(y in 0 until side) for(x in 0 until side) {
                    if(x !in margin until side - margin || y !in margin until side - margin ||
                        matrix[(x - margin) / scale, (y - margin) / scale]) pixels.set(x, y)
                }
                val detected = Detector(pixels).detect().bits
                assertEquals(text, Decoder().decode(detected).text)
            }
        }
    }

    @Test fun hostIdentifiersComeFromSeparateFieldsAndAreNotGuessed() {
        val raw = AdaptationReport(60, Symptom.UNKNOWN_HOST, Answer.TV, facts.copy(host = ProfileFixture.tv), null, null)
        val host = (parse(raw)["host"] as Map<*, *>)["Build"] as Map<*, *>
        assertEquals("MT9655", host["DEVICE"])
        assertEquals("tcl9655_cn", host["BOARD"])
        assertEquals("MT9689", host["SOC_MODEL"])
        assertEquals("UTT2.250416.001", host["ID"])
        val old = AdaptationReport(60, Symptom.UNKNOWN_HOST, Answer.BOX,
            facts.copy(host = HostPlatform(28, device = "abc")), null, null)
        assertTrue(Unverified.SOC_MODEL in old.missing)
        assertNull(((parse(old)["host"] as Map<*, *>)["Build"] as Map<*, *>)["SOC_MODEL"])
    }

    @Test fun excludesIdentifiersInvalidStringsAndPrivateDataFromAllViews() {
        val mac = SyntheticHost.mac().toString()
        val unsafe = host.copy(brand = mac.uppercase(), socMaker = mac.replace(':', '-'),
            model = "user@example.com", device = SyntheticHost.address(), board = SyntheticHost.discoveryId(),
            firmware = "build\ninjected", hardware = "unknown", abi = "x".repeat(100), socModel = "\u202Etv")
        val safe = AdaptationReport(60, Symptom.UNKNOWN_HOST, Answer.TV, facts.copy(host = unsafe), null, null)
        assertEquals(HostPlatform(34, release = "14"), safe.host)
        val fields = (parse(safe)["host"] as Map<*, *>)["Build"] as Map<*, *>
        assertEquals(setOf(34.0, "14", null), fields.values.toSet())
        assertNull(InputFacts.knownId(0))
        assertNull(InputFacts.knownId(65536))
        assertEquals("000a", InputFacts.knownId(10))
        for(issue in Symptom.entries) {
            val json = report(issue, issue.answers.first()).json
            for(banned in listOf("androidId", "descriptor", "rawBytes", "ssid", "address", "account",
                "timestamp", "fingerprint", "serialNumber", "pairing", "https:", "deviceId", "example", "token"))
                assertFalse(banned, json.contains(banned, true))
        }
    }

    @Test fun acceptedWritesDoNotCountAsPhysicalEvidenceOrIdentifyOneImpact() {
        val report = report(Symptom.GRIP, Answer.NONE)
        assertEquals(Answer.NONE, report.reply)
        assertTrue(report.json.contains("write_accepted"))
        assertTrue(report.json.contains("\"motorAck\":null"))
        assertTrue(Unverified.MOTOR_ACK in report.missing)
        assertTrue(Unverified.EXACT_MOMENT in report.missing)
        assertTrue(Unverified.TRANSPORT in report.missing)
        assertFalse(report.json.contains("lastJitterUs"))
        assertFalse(report.json.contains("decoderTransfer"))
    }

    @Test fun unavailableAndSkippedAreDifferentFromMeasuredZero() {
        val absent = AdaptationReport(60, Symptom.STUTTER, Answer.SMOOTH, facts, null, null)
        val unknown = report(Symptom.STUTTER, Answer.UNKNOWN)
        val skipped = report(Symptom.STUTTER, Answer.NOT_TESTED)
        assertTrue(Unverified.NO_RECENT_STREAM in absent.missing)
        assertNull((parse(absent)["observed"] as Map<*, *>)["lastStream"])
        assertNotNull((parse(unknown)["observed"] as Map<*, *>)["lastStream"])
        assertNull(parse(skipped)["observed"])
        assertFalse(unknown.json.contains("pcmEnabled"))
        assertFalse(report(Symptom.AUDIO, Answer.HEADSET).json.contains("micPermission"))
        assertTrue(report(Symptom.HEADPHONES, Answer.BT).json.contains("\"recorded\":false"))
    }

    @Test fun answersAreBoundToSymptomAndOversizeQrDoesNotTruncate() {
        assertThrows(IllegalArgumentException::class.java) { report(Symptom.COLOR, Answer.HELD) }
        assertThrows(IllegalArgumentException::class.java) {
            AdaptationReport(60, Symptom.GRIP, Answer.NOT_TESTED, facts, null, recent)
        }
        assertNull(reportMatrix(""))
        assertNull(reportMatrix("文".repeat(850)))
    }

    @Test fun newAttemptClearsOldSampleAndLateFinishCannotReplaceIt() {
        val cache = PlaybackCache()
        assertNull(cache.read(0))
        val first = cache.begin()
        cache.record(first, 50, recent)
        assertSame(recent, cache.read(100))
        val next = cache.begin()
        assertNull(cache.read(100))
        cache.record(first, 101, recent)
        assertNull(cache.read(102))
        cache.record(next, 105, recent)
        assertSame(recent, cache.read(104 + PlaybackCache.TTL_MS))
        assertNull(cache.read(105 + PlaybackCache.TTL_MS))
        assertNull(cache.read(106))
    }

    @Test fun dpadBackNeverRestartsATestNorCrossesIntoAnotherReport() {
        for(issue in Symptom.entries) {
            val q = Page.Question(issue, null)
            val preview = Page.Preview(q, report(issue, Answer.UNKNOWN))
            assertSame(preview, Page.Qr(preview).previous())
            assertSame(preview, Page.Raw(preview).previous())
            assertSame(q, preview.previous())
            assertSame(q, Page.Building(q).previous())
            if(issue.exercise != null) {
                assertTrue(Page.Testing(issue).previous() is Page.Prepare)
                assertTrue(q.previous() is Page.Prepare)
            }
            val issues = if(issue.exercise == null) q.previous() else q.previous().previous()
            assertEquals(issue.type, (issues as Page.Issues).type)
            assertSame(Page.Devices, issues.previous())
            assertSame(Page.Closed, issues.previous().previous())
        }
    }
}
