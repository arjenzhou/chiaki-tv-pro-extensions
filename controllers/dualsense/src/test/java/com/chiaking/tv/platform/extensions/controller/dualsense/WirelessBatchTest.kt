// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
package com.chiaking.tv.platform.extensions.controller.dualsense

import com.chiaking.tv.platform.transport.RadioSpec.*
import com.chiaking.tv.platform.extensions.controller.dualsense.OutputEvent.*
import com.chiaking.tv.platform.transport.WirelessFeatures
import com.chiaking.tv.session.DiagnosticRoute
import com.chiaking.tv.session.EffectLevel
import com.chiaking.tv.session.FeedbackPacking
import com.chiaking.tv.session.HostFeedback
import com.chiaking.tv.session.RemoteFeedbackDecoder
import com.chiaking.tv.session.WaveReceipt
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class WirelessBatchTest {
    private val ms = 1_000_000L
    // The two signed bytes of a unique frame index, stored in S16 stereo high bytes.
    private fun unit(id: Int) = ByteArray(120) { j ->
        val frame = (id-1) * 30 + 1 + j/4
        when(j % 4) { 1 -> frame.toByte(); 3 -> (frame shr 8).toByte(); else -> 0 }
    }
    private fun frames(p: ByteArray) = (p.indices step 2).map { (p[it].toInt() and 255) or
        ((p[it+1].toInt() and 255) shl 8) }

    @Test fun eachFeatureIsExplicitAndBatchingRequiresGripOutput() {
        for(triggers in listOf(true, false)) for(grip in listOf(true, false)) for(paired in listOf(true, false)) {
            val allowed = grip || (triggers && !paired)
            assertEquals(allowed, runCatching { WirelessFeatures(triggers, grip, paired) }.isSuccess)
        }
    }

    @Test fun mergeCarriesRemaindersAcrossUnitsWithoutChangingChannelOrder() {
        for(batch in listOf(false,true)) {
            val w = RadioWaves(batch)
            val seen = ArrayList<Int>()
            var reports = 0
            var time = 0L
            var next = 0
            var steps = 0
            // A unit can wait in the mailbox while an already complete block is paced.
            while(true) {
                assertTrue(++steps < 2000)
                while(w.canOffer && next < 320 && next * 10 * ms <= time) {
                    assertTrue(time - next * 10 * ms < 10 * ms)
                    assertEquals(0,w.offer(next + 1L, next * 10L, unit(next + 1)))
                    next++
                }
                assertEquals(0, w.expire(time / ms))
                val wait = w.waitNanos(time)
                if(wait == Long.MAX_VALUE && next == 320) break
                if(wait > 0) {
                    time = minOf(if(w.canOffer && next < 320) next * 10 * ms else Long.MAX_VALUE,
                        if(wait == Long.MAX_VALUE) Long.MAX_VALUE else time + wait)
                    continue
                }
                val packet = w.take()
                val paired = batch && reports % 8 != 7
                assertEquals(paired, packet.paired)
                assertEquals(0, packet.padding)
                assertEquals(if(paired) 64 else 32, packet.frames)
                assertTrue(time/ms - packet.at in 0L..35L)
                if(batch) assertEquals(20 * ms + seen.size * ms / 3, time)
                val late = w.accepted(packet,time)
                if(reports == 0) assertNull(late) else if(batch) assertEquals(0L, late)
                seen.addAll(frames(packet.samples))
                reports++
            }
            assertEquals(if(batch) 160 else 300, reports)
            assertEquals((1..9600).toList(), seen)
            assertEquals(0,w.clear())
        }
    }

    @Test fun idleTailPadsOnlyOnePartialBlockAndNeverReplaysIt() {
        for(n in 1..2) {
            val w = RadioWaves(true)
            for(i in 1..n) w.offer(i.toLong(),(i-1)*10L,unit(i))
            val end = (n*10L+9)*ms
            assertEquals(1L, w.waitNanos(end-1))
            assertEquals(0L, w.waitNanos(end))
            val tail = w.take()
            assertEquals(n*2,tail.padding)
            assertEquals((1..n*30).toList()+List(n*2) { 0 }, frames(tail.samples))
            w.accepted(tail,end)
            assertEquals(Long.MAX_VALUE,w.waitNanos(end+100*ms))
        }
    }

    @Test fun deadlineReleasesSingleWhenSecondBlockWouldBeLate() {
        val w = RadioWaves(true)
        w.offer(1,0,unit(1))
        w.offer(2,16,unit(2))
        assertEquals(ms,w.waitNanos(30*ms))
        assertEquals(0L,w.waitNanos(31*ms))
        val a = w.take()
        assertFalse(a.paired)
        assertEquals((1..32).toList(), frames(a.samples))
        w.accepted(a,31*ms)
        assertTrue(w.waitNanos(35*ms)>0L)
        assertEquals(0L,w.waitNanos(42*ms))
        val tail = w.take()
        assertEquals((33..60).toList()+List(4){0}, frames(tail.samples))
        assertEquals(16L,tail.at)
    }

    @Test fun expiryKeepsNewerBlockAndItsOwnTimestamp() {
        val w = RadioWaves(true)
        for(i in 1..3) w.offer(i.toLong(),(i-1)*10L,unit(i))
        assertEquals(0,w.expire(35))
        assertEquals(1,w.expire(36))
        assertEquals(0L,w.waitNanos(36*ms))
        val fresh = w.take()
        assertEquals(10L,fresh.at)
        assertEquals((31..62).toList(),frames(fresh.samples))
        assertEquals(1,w.expire(56))
        assertEquals(Long.MAX_VALUE,w.waitNanos(60*ms))
    }

    @Test fun sequenceGapClockJumpInvalidInputOrMuteBreaksBothKindsOfCarry() {
        for(edge in 0..4) {
            val w = RadioWaves(true)
            w.offer(1,10,unit(1)); w.offer(2,20,unit(2))
            val time = when(edge) { 1 -> 56L; 2 -> 19L; else -> 30L }
            val next = if(edge == 0) 4L else 3L
            if(edge == 3) assertEquals(2,w.clear())
            if(edge == 4) assertEquals(3,w.offer(3,25,ByteArray(119)))
            assertEquals(if(edge >= 3) 0 else 2,w.offer(next,time,unit(7)))
            w.offer(next+1,time+10,unit(8))
            w.offer(next+2,time+20,unit(9))
            assertEquals(0L,w.waitNanos((time+20)*ms))
            assertEquals((181..244).toList(),frames(w.take().samples))
        }
    }

    @Test fun shortControlStallsRecoverWithoutResettingTheMediaTimeline() {
        val c = RadioClock()
        assertEquals(0L,c.due(0)); c.sent()
        assertEquals(17*ms,c.due(17*ms)); c.sent()
        assertEquals(26_333_333L,c.due(17*ms)); c.sent()
        for(i in 3..8) { c.due(17*ms); c.sent() }
        assertEquals(96*ms,c.due(17*ms))
        c.clear()
        repeat(3000) {
            assertEquals(it*64_000_000L/3,c.due(0)); c.sent(64)
        }
        assertEquals(64_000*ms,c.due(0))
        assertEquals(64_030*ms,c.due(64_030*ms))
    }

    @Test fun batchingCannotBurstAfterASlowTriggerWrite() {
        val c = RadioClock(batch=true)
        assertEquals(20*ms,c.due(20*ms))
        c.sent(64)
        assertEquals(41_333_333L,c.due(20*ms))
        assertEquals(36*ms,c.due(20*ms,35*ms))
        c.sent(32)
        assertEquals(44*ms,c.due(36*ms,40*ms))
        assertEquals(52*ms,c.due(36*ms))
        assertEquals(57*ms,c.due(57*ms))
        c.sent(64)
        assertEquals(73*ms,c.due(59*ms,68*ms))
        assertEquals(73_333_333L,c.due(59*ms))
        c.clear()
        assertEquals(60*ms,c.due(60*ms))
    }

    @Test fun lostInputDoesNotEraseThePreviousWriteInterval() {
        for(reset in listOf("gap", "reject", "clear")) {
            val w = RadioWaves(true)
            for(i in 1..3) w.offer(i.toLong(), (i - 1) * 10L, unit(i))
            assertEquals(0L, w.waitNanos(20 * ms))
            w.accepted(w.take(), 20 * ms)
            if(reset == "reject") w.rejected()
            if(reset == "clear") w.clear()
            val next = if(reset == "reject") 4 else 6
            var n = next
            while(w.canOffer && n < next + 3) {
                w.offer(n.toLong(), 25, unit(n))
                n++
            }
            assertEquals(reset, 11 * ms, w.waitNanos(25 * ms))
            assertEquals(reset, 0L, w.waitNanos(36 * ms))
            val write = w.take()
            assertEquals(64, write.frames)
            assertNull(w.accepted(write, 36 * ms))
        }
    }

    @Test fun onlySlowCallsAdvanceAReadyPairWithoutShorteningTheIdleFlush() {
        for(slow in listOf(false, true)) {
            val w = RadioWaves(true)
            for(i in 1..3) w.offer(i.toLong(), (i - 1) * 10L, unit(i))
            assertEquals(0L, w.waitNanos(20 * ms))
            w.accepted(w.take(), 20 * ms, (if(slow) 23 else 8) * ms)
            w.offer(4, 30, unit(4))
            w.offer(5, 43, unit(5))
            assertEquals(0L, w.waitNanos(43 * ms))
            w.accepted(w.take(), 43 * ms, 6 * ms)
            w.offer(6, 51, unit(6))
            w.offer(7, 59, unit(7))
            assertEquals(if(slow) 0L else 3_666_666L, w.waitNanos(59 * ms))
            val sent = if(slow) 59 * ms else 62_666_666L
            assertEquals(0L, w.waitNanos(sent))
            w.accepted(w.take(), sent)
            assertEquals(3 * ms, w.waitNanos(75 * ms))
        }
    }

    @Test fun slowRadioCallFreesHeadroomAndGapsNeverSpanSilenceOrRebind() {
        val w=RadioWaves(true)
        for(i in 1..3) w.offer(i.toLong(),(i-1)*10L,unit(i))
        assertEquals(0L,w.waitNanos(20*ms))
        assertNull(w.accepted(w.take(),20*ms,30*ms))
        for(i in 4..5) w.offer(i.toLong(),(i-1)*10L,unit(i))
        assertEquals(0,w.expire(50))
        assertEquals(0L,w.waitNanos(50*ms))
        assertEquals(8666L,w.accepted(w.take(),50*ms))
        for(i in 6..7) w.offer(i.toLong(),(i-1)*10L,unit(i))
        // The guard reserves room for the next write, still respecting the 16 ms floor.
        assertEquals(6*ms,w.waitNanos(60*ms))
        assertEquals(0L,w.waitNanos(66*ms))
        w.take()
        w.rejected()
        for(i in 8..9) w.offer(i.toLong(),(i-1)*10L,unit(i))
        assertEquals(0L,w.waitNanos(80*ms))
        assertNull(w.accepted(w.take(),80*ms))
        w.clear()
        for(i in 1..3) w.offer(i.toLong(),100+(i-1)*10L,unit(i))
        assertEquals(0L,w.waitNanos(120*ms))
        assertNull(w.accepted(w.take(),120*ms))
    }

    private data class Message(val code:OutputEvent,val at:Long,val body:ByteArray?)
    private class Sink(private val waveStatus:Int = OK): RecordingPort() {
        val messages = LinkedBlockingQueue<Message>()
        override fun record(code:OutputEvent,at:Long,payload:ByteArray?,reduction:Int):Int {
            messages.add(Message(code,at,payload?.copyOf()))
            return if(code == PAIRED_SAMPLES) waveStatus else OK
        }
        fun next()=checkNotNull(messages.poll(2,TimeUnit.SECONDS))
        override fun close() = Unit
    }
    private val off = byteArrayOf(5)+ByteArray(10)
    private val active = byteArrayOf(38, -32, 3, 0, -128, -1, 63, 0, 0, 45, 0)

    @Test fun resetDuringBlockedControlGoesBeforeAnAlreadyCompletePair() = busyControlOrder(true)
    @Test fun successiveProgramsStillLeaveRoomForTheReadyGripWave() = busyControlOrder(false)

    private fun busyControlOrder(release: Boolean) {
        val sink = Sink()
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val port = object : RecordingPort() {
            override fun record(code: OutputEvent, at: Long, payload: ByteArray?, reduction: Int): Int {
                val result = sink.record(code, at, payload, reduction)
                if(code == EFFECT && payload?.first() == active[0]) {
                    entered.countDown()
                    check(unblock.await(3, TimeUnit.SECONDS))
                }
                return result
            }
            override fun close() = Unit
        }
        val now = AtomicLong(0)
        val out = WirelessOutput(port, true, true, DiagnosticRoute.READY, {}, now::get, FeedbackPacking.PAIRED)
        try {
            out.setActive(true)
            val pair = RemoteFeedbackDecoder.triggers(active + off) as HostFeedback.Triggers
            assertTrue(out.submitTriggers(pair, EffectLevel.STRONG))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertArrayEquals(active + off, sink.next().body)
            // Four 10 ms arrivals fit inside a 30 ms blocked write. Losing the first
            // would silently turn frames 1..64 into frames 31..94.
            for(i in 1..4) {
                now.set((i-1)*10*ms)
                out.submitPcm(unit(i))
            }
            if(release) out.releaseTriggers()
            else {
                val right = RemoteFeedbackDecoder.triggers(off + active) as HostFeedback.Triggers
                assertTrue(out.submitTriggers(right, EffectLevel.STRONG))
            }
            unblock.countDown()
            val first = sink.next()
            val second = sink.next()
            val program = if(release) first else second
            val wave = if(release) second else first
            assertEquals(EFFECT, program.code)
            assertArrayEquals(if(release) off + off else off + active, program.body)
            assertEquals(PAIRED_SAMPLES, wave.code)
            assertEquals((1..64).toList(), frames(wave.body!!))
            assertEquals(0, out.delivery().droppedPcm)
        } finally {
            unblock.countDown()
            out.close()
            assertTrue(out.awaitClosed())
        }
    }

    @Test fun triggerAndResetPreemptMergeAndSilenceCannotLeakAnOldHalf() {
        val sink=Sink()
        val now=AtomicLong(10*ms)
        val out=WirelessOutput(sink,true,true,DiagnosticRoute.READY,{},now::get,FeedbackPacking.PAIRED)
        try {
            out.setActive(true)
            out.submitPcm(unit(1)); out.submitPcm(unit(2))
            val trigger=RemoteFeedbackDecoder.triggers(active+off) as HostFeedback.Triggers
            assertTrue(out.submitTriggers(trigger,EffectLevel.STRONG))
            assertArrayEquals(active+off,sink.next().body)
            out.releaseTriggers()
            assertArrayEquals(off+off,sink.next().body)
            out.silencePcm()
            assertEquals(SILENCE,sink.next().code)
            now.set(40*ms)
            for(i in 5..7) out.submitPcm(unit(i))
            val p=sink.next()
            assertEquals(PAIRED_SAMPLES,p.code)
            assertEquals(40L,p.at)
            assertEquals((121..184).toList(),frames(p.body!!))
            out.silencePcm()
            assertEquals(SILENCE,sink.next().code)
            assertEquals(64L,out.delivery().writtenFrames)
            assertEquals(1L,out.delivery().pacing!!.pairs)
            assertEquals(2,out.delivery().triggerWrites)
        } finally { out.close(); assertTrue(out.awaitClosed()) }
    }

    @Test fun optionalIdleGatePassesBothChannelsAndTailsWithoutChangingBytes() {
        val gate = GripIdleFilter()
        val quiet = ByteArray(128) { if(it % 4 == 0) -1 else 1 }
        repeat(1000) {
            assertEquals(GripIdleFilter.Decision.SKIP, gate.decide(quiet, it * 20L))
        }
        val secondRight = quiet.copyOf().also { it[127] = -8 }
        val snapshot = secondRight.copyOf()
        assertEquals(GripIdleFilter.Decision.FORWARD, gate.decide(secondRight, 20000))
        assertArrayEquals(snapshot, secondRight)
        assertEquals(GripIdleFilter.Decision.FORWARD, gate.decide(quiet, 20300))
        assertEquals(GripIdleFilter.Decision.SILENCE, gate.decide(quiet, 20301))
        assertEquals(GripIdleFilter.Decision.SKIP, gate.decide(quiet, 20320))
        // A sustained weak texture without a sharp onset must also start playback.
        val active = ByteArray(64) { if(it % 4 == 0) 2 else -2 }
        repeat(500) { assertEquals(GripIdleFilter.Decision.FORWARD, gate.decide(active, 20400L + it * 10)) }
        gate.reset()
        assertEquals(GripIdleFilter.Decision.SKIP, gate.decide(quiet, 30000))
    }

    @Test fun optionalIdleGateSparesBluetoothAndStillDeliversTriggersAndNewOnsets() {
        val sink = Sink()
        val now = AtomicLong(0)
        val out = WirelessOutput(sink, true, true, DiagnosticRoute.READY, {}, now::get, FeedbackPacking.PAIRED, true)
        val trigger = RemoteFeedbackDecoder.triggers(active + off) as HostFeedback.Triggers
        try {
            out.setActive(true)
            repeat(3) { out.submitPcm(ByteArray(120)) }
            val until = System.nanoTime() + 2_000_000_000L
            while(out.delivery().pacing!!.idleBlocks != 2L && System.nanoTime() < until) Thread.sleep(1)
            assertEquals(2L, out.delivery().pacing!!.idleBlocks)
            assertTrue(out.submitTriggers(trigger, EffectLevel.STRONG))
            assertEquals(EFFECT, sink.next().code)
            assertEquals(0L, out.delivery().writtenFrames)
            assertEquals(0, out.delivery().droppedPcm)
            for(i in 4..6) out.submitPcm(unit(i))
            val message = sink.next()
            assertEquals(PAIRED_SAMPLES, message.code)
            assertEquals(List(26){0} + (91..128).toList(), frames(message.body!!))
        } finally { out.close(); assertTrue(out.awaitClosed()) }
    }

    @Test fun refusedBatchIsNeverRetriedThroughAnotherFormat() {
        val sink=Sink(DENIED)
        val fault=CountDownLatch(1)
        val out=WirelessOutput(sink,true,true,DiagnosticRoute.READY,{fault.countDown()},{10*ms},FeedbackPacking.PAIRED)
        try {
            out.setActive(true)
            for(i in 1..3) out.submitPcm(unit(i))
            assertTrue(fault.await(2,TimeUnit.SECONDS))
            assertEquals(PAIRED_SAMPLES,sink.next().code)
            assertTrue(sink.messages.isEmpty())
            assertFalse(out.hasTriggers)
            assertEquals(0L,out.delivery().writtenFrames)
            assertEquals(DiagnosticRoute.WIRELESS_PERMISSION,out.pcmStatus)
        } finally { out.close(); assertTrue(out.awaitClosed()) }
    }

    private fun waitForWriter(cond: () -> Boolean) {
        val timeout = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while(!cond() && System.nanoTime() < timeout) Thread.sleep(1)
        assertTrue(cond())
    }

    @Test fun abruptStopDrainsThePartialBlockAndSendsSilenceOnceWithoutResettingTriggers() {
        for(packing in listOf(FeedbackPacking.PAIRED, FeedbackPacking.SINGLE)) for(filter in listOf(false, true)) {
            val now = AtomicLong(100 * ms)
            val sink = Sink()
            val out = WirelessOutput(sink, true, true, DiagnosticRoute.READY, {}, now::get, packing, filter)
            try {
                out.setActive(true)
                val trigger = RemoteFeedbackDecoder.triggers(active + off) as HostFeedback.Triggers
                assertTrue(out.submitTriggers(trigger, EffectLevel.STRONG))
                assertArrayEquals(active + off, sink.next().body)
                out.submitPcm(unit(1))
                now.set(120 * ms)
                val wave = sink.next()
                assertEquals(SAMPLES, wave.code)
                assertEquals((1..30).toList() + listOf(0,0), frames(wave.body!!))
                waitForWriter { out.delivery().writtenFrames == 32L }
                now.set(209 * ms)
                assertTrue(out.pcmActive)
                assertNull(sink.messages.poll(15, TimeUnit.MILLISECONDS))
                now.set(210 * ms)
                assertEquals(SILENCE, sink.next().code)
                waitForWriter { out.delivery().pacing!!.quietStops == 1L }
                assertTrue(out.hasTriggers)
                assertFalse(out.pcmActive)
                now.set(400 * ms)
                assertTrue(out.submitTriggers(trigger, EffectLevel.STRONG))
                assertArrayEquals(active + off, sink.next().body)
                assertNull(sink.messages.poll(10, TimeUnit.MILLISECONDS))
                assertEquals(32L, out.delivery().writtenFrames)
                assertEquals(0, out.delivery().droppedPcm)
            } finally { out.close(); assertTrue(out.awaitClosed()) }
        }
    }

    @Test fun newDataBeforeTheQuietDeadlineHasPriorityAndResetsIt() {
        val now = AtomicLong(100 * ms)
        val sink = Sink()
        val out = WirelessOutput(sink, false, true, DiagnosticRoute.READY, {}, now::get, FeedbackPacking.PAIRED)
        try {
            out.setActive(true)
            out.submitPcm(unit(1))
            now.set(120 * ms)
            assertEquals(SAMPLES, sink.next().code)
            waitForWriter { out.delivery().writtenFrames == 32L }
            now.set(203 * ms)
            out.submitPcm(unit(2))
            now.set(223 * ms)
            assertEquals((31..60).toList() + listOf(0,0), frames(sink.next().body!!))
            waitForWriter { out.delivery().writtenFrames == 64L }
            assertEquals(0L, out.delivery().pacing!!.quietStops)
            now.set(313 * ms)
            assertEquals(SILENCE, sink.next().code)
            waitForWriter { out.delivery().pacing!!.quietStops == 1L }
            assertEquals(64L,out.delivery().writtenFrames)
        } finally { out.close(); assertTrue(out.awaitClosed()) }
    }

    @Test fun explicitSilenceAndFilteredIdleDoNotArmAnotherStop() {
        val now = AtomicLong(100 * ms)
        val sink = Sink()
        val out = WirelessOutput(sink, true, true, DiagnosticRoute.READY, {}, now::get,
            FeedbackPacking.PAIRED, true)
        try {
            out.setActive(true)
            out.submitPcm(unit(1))
            now.set(120 * ms)
            assertEquals(SAMPLES, sink.next().code)
            waitForWriter { out.delivery().writtenFrames == 32L }
            out.silencePcm()
            assertEquals(SILENCE, sink.next().code)
            now.set(300 * ms)
            out.submitPcm(ByteArray(120))
            now.set(320 * ms)
            waitForWriter { out.delivery().pacing!!.idleBlocks == 1L }
            now.set(450 * ms)
            out.releaseTriggers()
            assertEquals(EFFECT, sink.next().code)
            assertEquals(0L, out.delivery().pacing!!.quietStops)
            assertTrue(sink.messages.isEmpty())
        } finally { out.close(); assertTrue(out.awaitClosed()) }
    }

    @Test fun rebuiltIdlePairCarriesTheLastSamplesBeforeASecondCallWouldExpire() {
        for(backlog in listOf(false, true)) for(now in listOf(38L, 39L)) {
            val w = RadioWaves(true)
            val receipt = List(4) { WaveReceipt() }
            for(i in 1..3) w.offer(i.toLong(), (i-1) * 10L, unit(i), receipt[i-1])
            assertEquals(1, w.expire(now))
            assertFalse(w.canOffer)
            assertEquals(0L, w.waitNanos(now * ms, backlog))
            val write = w.take()
            write.account(true)
            w.accepted(write, now * ms)
            if(!backlog && now == 39L) {
                assertEquals(4, write.padding)
                assertEquals((31..90).toList() + List(4) { 0 }, frames(write.samples))
                assertEquals(listOf(0, 30, 30, 0), receipt.map { it.written })
                assertEquals(0, w.expire(60))
                assertEquals(Long.MAX_VALUE, w.waitNanos(60 * ms))
            } else {
                assertEquals(0, write.padding)
                assertEquals((31..62).toList(), frames(write.samples))
                assertEquals(listOf(0, 30, 2, 0), receipt.map { it.written })
                if(backlog) {
                    w.offer(4, 30, unit(4), receipt[3])
                    assertEquals(0L, w.waitNanos(50 * ms))
                    val after = w.take()
                    assertEquals((63..120).toList() + List(6) { 0 }, frames(after.samples))
                    after.account(true)
                    assertEquals(listOf(0, 30, 30, 30), receipt.map { it.written })
                }
            }
        }
    }

    @Test fun stalePairRebuildsOnlyWholeUnsentUnitsAndCountsTheirExactFrames() {
        for(age in 35L..56L) {
            val w = RadioWaves(true)
            val receipts = List(3) { WaveReceipt() }
            for(i in 1..3) w.offer(i.toLong(), (i-1)*10L, unit(i), receipts[i-1])
            val pair = w.take()
            assertEquals(age in 36L..55L, w.retainFreshSuffix(pair, age))
            assertFalse(w.retainFreshSuffix(pair, age))
            if(age !in 36L..55L) continue
            w.rejected()
            val seen = mutableListOf<Int>()
            var now = age * ms
            while(true) {
                w.expire(now/ms)
                val wait = w.waitNanos(now)
                if(wait == Long.MAX_VALUE) break
                if(wait > 0) { now += wait; continue }
                val write = w.take()
                assertTrue(now/ms - write.at in 0..35L)
                seen.addAll(frames(write.samples).dropLast(write.padding))
                write.account(true)
                w.accepted(write, now)
                assertFalse(w.retainFreshSuffix(write, now/ms + 36))
            }
            val two = age <= 45
            assertEquals(((if(two) 31 else 61)..90).toList(), seen)
            assertEquals(listOf(0,if(two) 30 else 0,30), receipts.map { it.written })
            assertEquals(if(two) 2L else 1L, w.rebuiltUnits)
        }
    }

    @Test fun splitSingleOnlyRestoresTheUnitThatStartedInsideTheExpiredBlock() {
        for(batch in listOf(false,true)) {
            val w = RadioWaves(batch)
            w.offer(1,0,unit(1))
            w.offer(2,10,unit(2))
            val a = w.take()
            w.accepted(a, 12*ms)
            w.offer(3,20,unit(3))
            assertEquals(1,w.expire(46))
            assertEquals(0L,w.waitNanos(46*ms))
            val b = w.take()
            assertEquals(20L, b.at)
            assertEquals((61..90).toList() + listOf(0,0),frames(b.samples))
            assertEquals(1L,w.rebuiltUnits)
            w.clear()
            assertFalse(w.retainFreshSuffix(b,60))
            assertEquals(Long.MAX_VALUE, w.waitNanos(80*ms))
        }
    }

    @Test fun aRebuiltPartialTailCannotCrossAMuteOrSequenceGap() {
        for(reset in listOf(true,false)) {
            val w = RadioWaves(true)
            w.offer(1,0,unit(1))
            w.offer(2,10,unit(2))
            val write = w.take()
            assertTrue(w.retainFreshSuffix(write,36))
            w.rejected()
            if(reset) w.clear()
            w.offer(7,37,unit(7))
            assertEquals(0L,w.waitNanos(56*ms))
            assertEquals((181..210).toList() + listOf(0,0),frames(w.take().samples))
        }
    }

    @Test fun anySplitPreservesTheFinalTwoChannelImpulseExactlyOnce() {
        // 30 and 32 frames cycle through all 15 non-empty, even carry lengths.
        // Run the production quantizer and quiet gate, without diagnostic receipts.
        for(n in 1..15) for(side in 0..1) for(index in 0..29) for(batch in listOf(false,true)) {
            val w = RadioWaves(batch)
            for(i in 1..n) {
                w.offer(i.toLong(), i*10L, ByteArray(120))
                if(!w.canOffer) w.take().also { w.accepted(it, i*10L*ms) }
            }
            // In paired mode an odd prior block may be waiting. Drain it
            // before testing the boundary between the old and new input.
            if(w.waitNanos(n*10L*ms) != Long.MAX_VALUE && batch && n % 2 == 0)
                w.take().also { w.accepted(it, n*10L*ms) }
            val pulse = ByteArray(120)
            pulse[4*index+2*side+1] = if(side == 0) 127 else -128
            val at = (n+1)*10L
            w.offer((n+1).toLong(), at, pulse)
            assertEquals(1, w.expire(at+26))
            assertEquals(0L, w.waitNanos((at+26)*ms))
            val fresh = w.take()
            assertEquals(at, fresh.at)
            assertEquals(2, fresh.padding)
            val expected = ByteArray(64)
            expected[index*2+side] = pulse[4*index+2*side+1]
            assertArrayEquals(expected, fresh.samples)
            assertEquals(GripIdleFilter.Decision.FORWARD, GripIdleFilter().decide(fresh.samples,at+26))
            w.accepted(fresh,(at+26)*ms)
            assertEquals(Long.MAX_VALUE,w.waitNanos((at+80)*ms))
        }
    }

    @Test fun bridgeAgeRejectionCannotTakeTheLastFreshImpactWithIt() {
        val clock = AtomicLong(0)
        val busy = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writes = LinkedBlockingQueue<Pair<Long,ByteArray>>()
        val sink = object : RecordingPort() {
            override fun record(code: OutputEvent, at: Long, payload: ByteArray?, reduction: Int): Int {
                when(code) {
                    EFFECT -> { busy.countDown(); check(release.await(2,TimeUnit.SECONDS)) }
                    PAIRED_SAMPLES -> { clock.set(36*ms); return STALE }
                    SAMPLES -> writes.add(at to checkNotNull(payload))
                    else -> Unit
                }
                return OK
            }
            override fun close() = Unit
        }
        val out = WirelessOutput(sink,true,true,DiagnosticRoute.READY,{},{clock.get()},FeedbackPacking.PAIRED)
        val receipts = List(3) { WaveReceipt() }
        try {
            out.setActive(true)
            out.releaseTriggers()
            assertTrue(busy.await(2,TimeUnit.SECONDS))
            for(i in 1..3) {
                clock.set((i-1)*10*ms)
                out.submitPcm(unit(i), receipts[i-1])
            }
            release.countDown()
            val (at, wave) = checkNotNull(writes.poll(2, TimeUnit.SECONDS))
            assertEquals(10L, at)
            assertEquals((31..62).toList(), frames(wave))
        } finally {
            release.countDown()
            out.close()
            assertTrue(out.awaitClosed())
        }
        assertTrue(writes.isEmpty())
        assertEquals(1L, out.delivery().pacing!!.retainedBlocks)
        assertEquals(1L, out.delivery().pacing!!.expiredBlocks)
        assertEquals(32L, out.delivery().writtenFrames)
        assertEquals(listOf(0,30,2), receipts.map { it.written })
    }

    @Test fun receiptsCountExactlyTheOriginalFramesAcrossAllCarryPositions() {
        for(paired in listOf(false,true)) for(count in 1..64) {
            val w = RadioWaves(paired)
            val receipts = List(count) { WaveReceipt() }
            var now = 0L
            var index = 0
            var guard = 0
            while(true) {
                check(++guard < 400)
                while(index < count && index*10*ms <= now && w.canOffer) {
                    assertEquals(0, w.offer(index+1L, index*10L, unit(index+1), receipts[index]))
                    index++
                }
                assertEquals(0, w.expire(now/ms))
                val wait = w.waitNanos(now)
                if(wait == Long.MAX_VALUE && index == count) break
                if(wait > 0) {
                    now = minOf(if(w.canOffer && index < count) index*10*ms else Long.MAX_VALUE,
                        if(wait == Long.MAX_VALUE) Long.MAX_VALUE else now+wait)
                    continue
                }
                val report = w.take()
                report.account(count % 2 == 0)
                w.accepted(report, now)
            }
            assertTrue(receipts.all { it.written == (if(count%2==0) 30 else 0) &&
                it.filtered == (if(count%2==0) 0 else 30) })
        }
    }

    @Test fun abruptFinalImpulseSurvivesPairingFilteringAndPaddingWithoutDuplication() {
        // All phase offsets of 30-frame units in 32- and 64-frame reports.
        val ms = 1_000_000L
        for(batch in listOf(false, true)) for(side in 0..1) for(count in 1..32) {
            val waves = RadioWaves(batch)
            val filter = GripIdleFilter()
            val last = WaveReceipt()
            var now = 0L
            var index = 0
            var hits = 0
            var steps = 0
            while(true) {
                check(++steps <= 200)
                while(waves.canOffer && index < count && index * 10 * ms <= now) {
                    val body = ByteArray(120)
                    val terminal = index == count - 1
                    if(terminal) body[117 + side*2] = (-93).toByte()
                    assertEquals(0, waves.offer(index+1L, index*10L, body, if(terminal) last else null))
                    index++
                }
                assertEquals(0, waves.expire(now/ms))
                val wait = waves.waitNanos(now)
                if(wait == Long.MAX_VALUE && index == count) break
                if(wait > 0) {
                    now = minOf(if(waves.canOffer && index < count) index*10*ms else Long.MAX_VALUE,
                        if(wait == Long.MAX_VALUE) Long.MAX_VALUE else now+wait)
                    continue
                }
                val write = waves.take()
                val send = filter.decide(write.samples, now/ms) == GripIdleFilter.Decision.FORWARD
                write.account(send)
                if(send) {
                    for((i,x) in write.samples.withIndex()) if(x.toInt() != 0) {
                        assertEquals(-93, x.toInt())
                        assertEquals(side, i % 2)
                        assertEquals(write.frames - write.padding - 1, i / 2)
                        hits++
                    }
                    waves.accepted(write, now)
                } else waves.rejected()
            }
            assertEquals(1, hits)
            assertEquals(30, last.written + last.filtered)
            assertTrue(last.written > 0)
        }
    }

    @Test fun stalePairDropsBothBlocksWithoutClosingOrSendingFakeRumble() {
        val sink=Sink(STALE)
        val out=WirelessOutput(sink,true,true,DiagnosticRoute.READY,{},{20*ms},FeedbackPacking.PAIRED)
        try {
            out.setActive(true)
            for(i in 1..3) out.submitPcm(unit(i))
            assertEquals(PAIRED_SAMPLES,sink.next().code)
            out.releaseTriggers()
            assertEquals(EFFECT,sink.next().code)
            assertTrue(out.hasTriggers)
            assertEquals(0L,out.delivery().writtenFrames)
            assertEquals(2L,out.delivery().pacing!!.expiredBlocks)
            assertEquals(2,out.delivery().droppedPcm)
        } finally { out.close(); assertTrue(out.awaitClosed()) }
    }
}
