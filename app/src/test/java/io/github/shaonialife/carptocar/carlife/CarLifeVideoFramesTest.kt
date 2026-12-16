package io.github.shaonialife.carptocar.carlife

import io.github.shaonialife.carptocar.carlife.CarLifeHuClient.FrameKind
import io.github.shaonialife.carptocar.video.AnnexBNals
import io.github.shaonialife.carptocar.video.VideoIngressQueue
import org.junit.Assert.*
import org.junit.Test

class CarLifeVideoFramesTest {
    @Test fun onlyPicturesCountAfterFirstWriteInEitherStartupOrder() {
        for (prewarm in listOf(false, true)) {
            val stats = ReceivedPictures()
            if (prewarm) stats.record(FrameKind.IDR, 800)
            stats.record(FrameKind.IDR, 500)
            stats.snapshot { _, _, _ -> }
            stats.record(FrameKind.METADATA, 20)
            stats.record(FrameKind.MISSING_REFERENCE, 70)
            stats.record(FrameKind.NO_PICTURE, 10)
            stats.record(FrameKind.IDR, 300)
            stats.record(FrameKind.DELTA, 100)
            stats.snapshot { frames, keys, bytes ->
                assertEquals(2, frames)
                assertEquals(1, keys)
                assertEquals(400, bytes)
            }
            stats.record(FrameKind.DELTA, 60)
            stats.snapshot { frames, keys, bytes ->
                assertEquals(1, frames)
                assertEquals(0, keys)
                assertEquals(60, bytes)
            }
        }
    }

    @Test fun reconnectDiscardsUnreportedFramesAndCountsAcrossByteCounterWrap() {
        val stats = ReceivedPictures()
        stats.snapshot { _, _, _ -> }
        stats.record(FrameKind.IDR, Int.MAX_VALUE)
        stats.snapshot { _, _, _ -> }
        stats.record(FrameKind.DELTA, 90)
        stats.snapshot { frames, keys, bytes ->
            assertEquals(1, frames)
            assertEquals(0, keys)
            assertEquals(90, bytes)
        }
    }

    private val aud = byteArrayOf(0, 0, 1, 9, 16)
    private val sei = byteArrayOf(0, 0, 0, 1, 6, 1)
    private val sps = byteArrayOf(0, 0, 1, 0x67, 66, 0, 31, 1)
    private val pps = byteArrayOf(0, 0, 0, 1, 0x68, 1)
    private val idr = byteArrayOf(0, 0, 1, 0x65, 1)
    private val delta = byteArrayOf(0, 0, 0, 1, 0x61, 1)

    @Test fun cacheKeepsOnlyLatestCompleteChainAndMetadataDoesNotRefreshIt() {
        val gop = CarLifeVideoGop()
        val source = Any()
        gop.add(delta, FrameKind.DELTA, source, 1)
        assertTrue(gop.frames.isEmpty())
        gop.add(sps + pps + idr, FrameKind.IDR, source, 2)
        gop.add(delta, FrameKind.DELTA, source, 3)
        val latest = aud + sps + pps + idr
        gop.add(latest, FrameKind.IDR, source, 4)
        gop.add(delta, FrameKind.DELTA, source, 5)
        gop.add(sei, FrameKind.METADATA, source, 500)
        assertEquals(listOf(latest, delta), gop.frames.toList())
        assertEquals(4L, gop.firstAt)
        assertEquals(5L, gop.lastAt)
        gop.add(delta, FrameKind.DELTA, Any(), 501)
        assertTrue(gop.frames.isEmpty())
        assertNull(gop.source)
        gop.add(latest, FrameKind.IDR, source, 510)
        gop.add(sps, FrameKind.NO_PICTURE, source, 511)
        assertTrue(gop.frames.isEmpty())
    }

    @Test fun cacheLeavesSpaceForLiveFrameAndOverflowDoesNotTurnIntoLateSource() {
        val gop = CarLifeVideoGop()
        val source = Any()
        gop.add(sps + pps + idr, FrameKind.IDR, source, 0)
        repeat(VideoIngressQueue.MAX_FRAMES - 2) { gop.add(delta, FrameKind.DELTA, source, 1) }
        assertEquals(VideoIngressQueue.MAX_FRAMES - 1, gop.frames.size)
        gop.add(delta, FrameKind.DELTA, source, 2)
        gop.add(delta, FrameKind.DELTA, source, 3)
        assertTrue(gop.frames.isEmpty())
        assertSame(source, gop.source)
        gop.add(sps + pps + idr, FrameKind.IDR, source, 4)
        assertEquals(1, gop.frames.size)
    }

    private fun CarLifeVideoFrames.read(data: ByteArray, expected: FrameKind): ByteArray {
        var output: ByteArray? = null
        inspect(data) { frame, kind, _ ->
            assertEquals(expected, kind)
            output = frame
        }
        return requireNotNull(output)
    }

    @Test fun prefixedIdrAndMixedStartCodesPreserveOriginalBytes() {
        val source = CarLifeVideoFrames()
        val original = aud + sps + sei + pps + idr
        assertSame(original, source.read(original, FrameKind.IDR))
        assertSame(delta, source.read(delta, FrameKind.DELTA))
        val next = source.read(aud + sei + idr, FrameKind.IDR)
        assertEquals(listOf(9, 7, 8, 6, 5), AnnexBNals.split(next).map { it[0].toInt() and 31 })
        val withPps = source.read(pps + idr, FrameKind.IDR)
        assertEquals(listOf(7, 8, 5), AnnexBNals.split(withPps).map { it[0].toInt() and 31 })
    }

    @Test fun separateParametersAreNotPicturesAndDoNotMigrateBetweenConnections() {
        val source = CarLifeVideoFrames()
        source.read(sps, FrameKind.NO_PICTURE)
        source.read(idr, FrameKind.MISSING_REFERENCE)
        source.read(pps, FrameKind.NO_PICTURE)
        val config = requireNotNull(source.config)
        assertArrayEquals(config + idr, source.read(idr, FrameKind.IDR))
        assertArrayEquals(config + idr, source.read(idr, FrameKind.IDR))
        val next = CarLifeVideoFrames()
        next.read(idr, FrameKind.MISSING_REFERENCE)
        next.read(pps + idr, FrameKind.MISSING_REFERENCE)
        assertNull(next.config)
    }

    @Test fun parameterOnlyInputAndTruncatedUnitsCannotBeginReplay() {
        val source = CarLifeVideoFrames()
        source.read(sps + pps, FrameKind.NO_PICTURE)
        source.read(aud + sei + delta, FrameKind.MISSING_REFERENCE)
        for (length in 0 until idr.size) source.read(idr.copyOf(length), FrameKind.NO_PICTURE)
        source.read(byteArrayOf(0, 0, 0, 1), FrameKind.NO_PICTURE)
        source.read(sps + idr, FrameKind.MISSING_REFERENCE)
        assertNull(source.config)
        source.read(sps + pps.copyOf(5) + idr, FrameKind.MISSING_REFERENCE)
        source.read(sps.copyOf(6) + pps + idr, FrameKind.MISSING_REFERENCE)
        source.read(idr, FrameKind.MISSING_REFERENCE)
    }

    @Test fun metadataAndUnchangedParametersKeepTheReferenceChain() {
        val source = CarLifeVideoFrames()
        source.read(sps + pps + idr, FrameKind.IDR)
        source.read(sei, FrameKind.METADATA)
        source.read(aud, FrameKind.METADATA)
        source.read(sps + pps, FrameKind.METADATA)
        source.read(aud + sei + delta, FrameKind.DELTA)
        assertSame(delta, source.read(delta, FrameKind.DELTA))
    }

    @Test fun missingPpsBreaksReferenceUntilConfiguredIdr() {
        val source = CarLifeVideoFrames()
        source.read(sps + pps + idr, FrameKind.IDR)
        val newSps = sps.copyOf().apply { this[lastIndex] = 2 }
        source.read(newSps + idr, FrameKind.MISSING_REFERENCE)
        source.read(delta, FrameKind.MISSING_REFERENCE)
        source.read(pps, FrameKind.NO_PICTURE)
        source.read(delta, FrameKind.MISSING_REFERENCE)
        source.read(idr, FrameKind.IDR)
        source.read(delta, FrameKind.DELTA)
    }
}
