package app.retro.slingeur

import java.io.ByteArrayOutputStream

/**
 * Tells the video decoder that frames never need reordering.
 *
 * A ProHD's H.264 stream has no B-frames (every frame is shown as soon as it's
 * decoded, checked against a real capture), but its SPS (the stream's header)
 * doesn't say so: it has no VUI, the optional last part. A decoder then has to
 * assume the most reordering the declared level allows, 16 frames at the usual
 * resolutions, and may hold back that many before showing the first one. In
 * practice Android's own c2.android.avc.decoder never showed anything at all
 * on at least one phone: it stopped accepting input after 16 frames, still
 * waiting. With the change below it works.
 *
 * [withoutReordering] adds a VUI with max_num_reorder_frames=0. Field names
 * below are those of the H.264 specification (7.3.2.1.1 and E.1.1).
 */
object H264Sps {
    /**
     * [sps] is the (possibly unchanged) NAL unit; [note] says what was done,
     * for the log. [width]/[height] are the real size of the video, 0 if they
     * could not be read.
     */
    class Result(val sps: ByteArray, val note: String, val width: Int = 0, val height: Int = 0)

    // The profiles whose SPS has the chroma_format_idc etc. fields.
    private val HIGH_PROFILES = setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)

    /**
     * [nal] is a whole SPS NAL unit, without a start code. Returned unchanged
     * if it already has a VUI, allows more than one reference frame (so that
     * there could be B-frames after all), or can't be fully understood.
     */
    fun withoutReordering(nal: ByteArray): Result {
        return try {
            rewrite(nal)
        } catch (e: Exception) {
            Result(nal, "SPS left as is, could not parse it: $e")
        }
    }

    private fun rewrite(nal: ByteArray): Result {
        val rbsp = unescape(nal)
        val r = BitReader(rbsp)
        r.skip(8) // NAL header
        val profile = r.bits(8)
        r.skip(8) // constraint flags
        val level = r.bits(8)
        r.ue() // seq_parameter_set_id
        var chromaFormat = 1 // 4:2:0
        if (profile in HIGH_PROFILES) {
            chromaFormat = r.ue()
            if (chromaFormat == 3) r.skip(1) // separate_colour_plane_flag
            r.ue() // bit_depth_luma_minus8
            r.ue() // bit_depth_chroma_minus8
            r.skip(1) // qpprime_y_zero_transform_bypass_flag
            if (r.bits(1) == 1) return Result(nal, "SPS left as is, it has scaling matrices")
        }
        r.ue() // log2_max_frame_num_minus4
        when (r.ue()) { // pic_order_cnt_type
            0 -> r.ue() // log2_max_pic_order_cnt_lsb_minus4
            1 -> {
                r.skip(1) // delta_pic_order_always_zero_flag
                r.ue() // offset_for_non_ref_pic (signed, but the same length)
                r.ue() // offset_for_top_to_bottom_field
                repeat(r.ue()) { r.ue() } // offset_for_ref_frame
            }
        }
        val refFrames = r.ue() // max_num_ref_frames
        r.skip(1) // gaps_in_frame_num_value_allowed_flag
        var width = (r.ue() + 1) * 16 // pic_width_in_mbs_minus1
        var height = (r.ue() + 1) * 16 // pic_height_in_map_units_minus1
        val fieldsPerUnit = 2 - r.bits(1) // frame_mbs_only_flag
        height *= fieldsPerUnit
        if (fieldsPerUnit == 2) r.skip(1) // mb_adaptive_frame_field_flag
        r.skip(1) // direct_8x8_inference_flag
        if (r.bits(1) == 1) { // frame_cropping_flag
            val unitX = if (chromaFormat == 1 || chromaFormat == 2) 2 else 1
            val unitY = (if (chromaFormat == 1) 2 else 1) * fieldsPerUnit
            width -= (r.ue() + r.ue()) * unitX // left, right
            height -= (r.ue() + r.ue()) * unitY // top, bottom
        }
        val vuiFlagPos = r.pos
        val hasVui = r.bits(1) == 1

        val found = "${width}x$height profile=$profile level=$level refFrames=$refFrames vui=$hasVui"
        if (hasVui || refFrames > 1) return Result(nal, "SPS left as is ($found)", width, height)

        val w = BitWriter()
        w.copy(rbsp, vuiFlagPos)
        w.bits(1, 1) // vui_parameters_present_flag
        // None of: aspect ratio, overscan, video signal type, chroma location,
        // timing, NAL HRD, VCL HRD, pic_struct.
        w.bits(0, 8)
        w.bits(1, 1) // bitstream_restriction_flag
        w.bits(1, 1) // motion_vectors_over_pic_boundaries_flag
        w.ue(0) // max_bytes_per_pic_denom: no limit
        w.ue(0) // max_bits_per_mb_denom: no limit
        w.ue(15) // log2_max_mv_length_horizontal: the default
        w.ue(15) // log2_max_mv_length_vertical
        w.ue(0) // max_num_reorder_frames
        w.ue(refFrames) // max_dec_frame_buffering
        w.bits(1, 1) // rbsp_stop_one_bit
        return Result(escape(w.toByteArray()), "SPS: added max_num_reorder_frames=0 ($found)", width, height)
    }

    /** Removes the emulation prevention bytes (00 00 03 -> 00 00). */
    private fun unescape(nal: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(nal.size)
        var zeros = 0
        for (b in nal) {
            if (zeros >= 2 && b == 3.toByte()) {
                zeros = 0
                continue
            }
            out.write(b.toInt())
            zeros = if (b == 0.toByte()) zeros + 1 else 0
        }
        return out.toByteArray()
    }

    /** Puts them back, wherever the data would otherwise look like a start code. */
    private fun escape(rbsp: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(rbsp.size + 4)
        var zeros = 0
        for (b in rbsp) {
            if (zeros >= 2 && (b.toInt() and 0xFF) <= 3) {
                out.write(3)
                zeros = 0
            }
            out.write(b.toInt())
            zeros = if (b == 0.toByte()) zeros + 1 else 0
        }
        return out.toByteArray()
    }

    // Reading past the end throws, which leaves the SPS unchanged.
    private class BitReader(private val data: ByteArray) {
        var pos = 0
            private set

        fun bits(n: Int): Int {
            var v = 0
            repeat(n) {
                v = (v shl 1) or ((data[pos shr 3].toInt() shr (7 - (pos and 7))) and 1)
                pos++
            }
            return v
        }

        fun skip(n: Int) {
            bits(n)
        }

        /** Exp-Golomb code, ue(v). */
        fun ue(): Int {
            var zeros = 0
            while (bits(1) == 0) {
                zeros++
                require(zeros < 31) { "invalid Exp-Golomb code" }
            }
            return (1 shl zeros) - 1 + bits(zeros)
        }
    }

    private class BitWriter {
        private val out = ByteArrayOutputStream()
        private var current = 0
        private var count = 0

        fun bits(v: Int, n: Int) {
            for (i in n - 1 downTo 0) {
                current = (current shl 1) or ((v shr i) and 1)
                if (++count == 8) {
                    out.write(current)
                    current = 0
                    count = 0
                }
            }
        }

        fun ue(v: Int) {
            val length = 32 - Integer.numberOfLeadingZeros(v + 1)
            bits(0, length - 1)
            bits(v + 1, length)
        }

        fun copy(data: ByteArray, bitCount: Int) {
            val r = BitReader(data)
            repeat(bitCount) { bits(r.bits(1), 1) }
        }

        /** Pads the last byte with zero bits. */
        fun toByteArray(): ByteArray {
            while (count != 0) bits(0, 1)
            return out.toByteArray()
        }
    }
}
