package io.github.shaonialife.carptocar.carlife

import io.github.shaonialife.carptocar.carlife.CarLifeHuClient.FrameKind
import io.github.shaonialife.carptocar.video.AnnexBNals
import org.junit.Assert.*
import org.junit.Test

class CarLifeVideoFramesTest {
    private val aud = byteArrayOf(0, 0, 1, 9, 16)
    private val sei = byteArrayOf(0, 0, 0, 1, 6, 1)
    private val sps = byteArrayOf(0, 0, 1, 0x67, 66, 0, 31, 1)
    private val pps = byteArrayOf(0, 0, 0, 1, 0x68, 1)
    private val idr = byteArrayOf(0, 0, 1, 0x65, 1)
    private val delta = byteArrayOf(0, 0, 0, 1, 0x61, 1)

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
        source.read(idr, FrameKind.NO_PICTURE)
        source.read(pps, FrameKind.NO_PICTURE)
        val config = requireNotNull(source.config)
        assertArrayEquals(config + idr, source.read(idr, FrameKind.IDR))
        assertArrayEquals(config + idr, source.read(idr, FrameKind.IDR))
        val next = CarLifeVideoFrames()
        next.read(idr, FrameKind.NO_PICTURE)
        next.read(pps + idr, FrameKind.NO_PICTURE)
        assertNull(next.config)
    }

    @Test fun parameterOnlyInputAndTruncatedUnitsCannotBeginReplay() {
        val source = CarLifeVideoFrames()
        source.read(sps + pps, FrameKind.NO_PICTURE)
        source.read(aud + sei + delta, FrameKind.NO_PICTURE)
        for (length in 0 until idr.size) source.read(idr.copyOf(length), FrameKind.NO_PICTURE)
        source.read(byteArrayOf(0, 0, 0, 1), FrameKind.NO_PICTURE)
        source.read(sps + idr, FrameKind.NO_PICTURE)
        assertNull(source.config)
        source.read(sps + pps.copyOf(5) + idr, FrameKind.NO_PICTURE)
        source.read(sps.copyOf(6) + pps + idr, FrameKind.NO_PICTURE)
        source.read(idr, FrameKind.NO_PICTURE)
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
        source.read(newSps + idr, FrameKind.NO_PICTURE)
        source.read(delta, FrameKind.NO_PICTURE)
        source.read(pps, FrameKind.NO_PICTURE)
        source.read(delta, FrameKind.NO_PICTURE)
        source.read(idr, FrameKind.IDR)
        source.read(delta, FrameKind.DELTA)
    }
}
