package net.tvcast.receiver;

import java.io.ByteArrayOutputStream;

/**
 * Builds "nothing changed" H.264 frames on the TV itself.
 *
 * The TV's decoder hands a picture over only when the start of the next picture arrives. Right
 * behind every real frame we queue a tiny non-reference P frame in which every macroblock is
 * skipped (an exact copy of the frame before it), so the real frame comes out at once. It is a
 * dozen bytes, costs the sender nothing, and works only for CAVLC streams (the skip run is one
 * Exp-Golomb number there; CABAC would need an arithmetic coder).
 */
final class Nudge {
    // From the SPS / PPS
    private int log2MaxFrameNum, pocType, log2MaxPocLsb, mbs, ppsId;
    private boolean frameMbsOnly, cavlc, bottomFieldPocPresent, deblockingControl, redundantPicCnt, weighted;
    private int numRefIdxDefault;
    private boolean ready;
    // From the last real frame
    private int lastRefFrameNum = -1, lastPocLsb;
    private boolean have;

    /** Reads the parameter sets (Annex-B SPS+PPS). Returns whether nudging is possible for this stream. */
    boolean configure(byte[] annexB, boolean enabled) {
        ready = false;
        have = false;
        if (!enabled) return false;
        try {
            boolean sps = false, pps = false;
            for (int[] n : nals(annexB, annexB.length)) {
                int type = annexB[n[0]] & 0x1f;
                byte[] rbsp = unescape(annexB, n[0] + 1, n[1]);
                if (type == 7) { readSps(rbsp); sps = true; }
                else if (type == 8) { readPps(rbsp); pps = true; }
            }
            ready = sps && pps && cavlc && frameMbsOnly && pocType != 1;
        } catch (Exception e) {
            ready = false;
        }
        return ready;
    }

    boolean ready() { return ready; }

    /** Notes the frame number / picture order of a real frame (Annex-B access unit at data[off..off+len)). */
    void observe(byte[] data, int off, int len) {
        if (!ready) return;
        try {
            // The first slice says it all, and it is near the start: no need to walk the whole frame.
            int end = off + len;
            for (int i = off; i + 3 < end; i++) {
                if (data[i] != 0 || data[i + 1] != 0 || data[i + 2] != 1) continue;
                int at = i + 3, h = data[at] & 0xff, type = h & 0x1f, refIdc = (h >> 5) & 3;
                if (type != 1 && type != 5) continue;
                Bits r = new Bits(unescape(data, at + 1, Math.min(end, at + 1 + 32)));
                r.ue(); r.ue(); r.ue();                 // first_mb, slice_type, pps_id
                int frameNum = r.u(log2MaxFrameNum);
                if (type == 5) r.ue();                  // idr_pic_id
                if (pocType == 0) lastPocLsb = r.u(log2MaxPocLsb);
                if (refIdc != 0) lastRefFrameNum = frameNum;
                have = true;
                return;
            }
        } catch (Exception e) {
            have = false;
        }
    }

    /** The skip frame to queue right after the last observed one, or null. */
    byte[] build() {
        if (!ready || !have || lastRefFrameNum < 0) return null;
        W w = new W();
        w.ue(0);                                            // first_mb_in_slice
        w.ue(5);                                            // slice_type: P (all slices)
        w.ue(ppsId);
        w.u((lastRefFrameNum + 1) & ((1 << log2MaxFrameNum) - 1), log2MaxFrameNum);
        if (pocType == 0) {
            w.u((lastPocLsb + 1) & ((1 << log2MaxPocLsb) - 1), log2MaxPocLsb);
            if (bottomFieldPocPresent) w.se(0);
        }
        if (redundantPicCnt) w.ue(0);
        w.u(1, 1);                                          // num_ref_idx_active_override_flag
        w.ue(0);                                            // one reference: the previous frame
        w.u(0, 1);                                          // ref_pic_list_modification_flag_l0
        if (weighted) {                                     // pred_weight_table with no weights
            w.ue(0);                                        // luma_log2_weight_denom
            w.ue(0);                                        // chroma_log2_weight_denom
            w.u(0, 1); w.u(0, 1);                           // luma/chroma weight flags for ref 0
        }
        // nal_ref_idc = 0: no dec_ref_pic_marking
        w.se(0);                                            // slice_qp_delta
        if (deblockingControl) w.ue(1);                     // disable_deblocking_filter_idc: off
        w.ue(mbs);                                          // mb_skip_run: every macroblock
        w.u(1, 1);                                          // rbsp_stop_one_bit
        byte[] rbsp = w.bytes();
        ByteArrayOutputStream o = new ByteArrayOutputStream(rbsp.length + 8);
        o.write(0); o.write(0); o.write(0); o.write(1);
        o.write(0x01);                                      // nal_ref_idc 0, non-IDR slice
        int zeros = 0;
        for (byte b0 : rbsp) {
            int b = b0 & 0xff;
            if (zeros >= 2 && b <= 3) { o.write(3); zeros = 0; }
            o.write(b);
            zeros = b == 0 ? zeros + 1 : 0;
        }
        return o.toByteArray();
    }

    private void readSps(byte[] d) {
        Bits r = new Bits(d);
        int profile = r.u(8); r.u(8); r.u(8); r.ue();
        if (profile == 100 || profile == 110 || profile == 122 || profile == 244 || profile == 44 || profile == 83
                || profile == 86 || profile == 118 || profile == 128 || profile == 138 || profile == 139
                || profile == 134 || profile == 135) {
            int chroma = r.ue();
            if (chroma == 3) r.u(1);
            r.ue(); r.ue(); r.u(1);
            if (r.u(1) == 1) throw new IllegalStateException("scaling lists"); // VideoToolbox never sends them
        }
        log2MaxFrameNum = r.ue() + 4;
        pocType = r.ue();
        if (pocType == 0) log2MaxPocLsb = r.ue() + 4;
        else if (pocType == 1) return;
        r.ue();            // max_num_ref_frames
        r.u(1);            // gaps
        int w = r.ue() + 1, h = r.ue() + 1;
        frameMbsOnly = r.u(1) == 1;
        mbs = w * h;
    }

    private void readPps(byte[] d) {
        Bits r = new Bits(d);
        ppsId = r.ue();
        r.ue();                                    // sps id
        cavlc = r.u(1) == 0;                       // entropy_coding_mode_flag
        bottomFieldPocPresent = r.u(1) == 1;
        if (r.ue() != 0) throw new IllegalStateException("slice groups");
        numRefIdxDefault = r.ue();
        r.ue();                                    // num_ref_idx_l1_default
        weighted = r.u(1) == 1;
        r.u(2);                                    // weighted_bipred_idc
        r.se(); r.se(); r.se();                    // pic_init_qp, pic_init_qs, chroma_qp_index_offset
        deblockingControl = r.u(1) == 1;
        r.u(1);                                    // constrained_intra_pred
        redundantPicCnt = r.u(1) == 1;
    }

    /** Positions [start, end) of each NAL unit's bytes (after its start code). */
    private static java.util.List<int[]> nals(byte[] d, int end) { return nals(d, 0, end); }

    private static java.util.List<int[]> nals(byte[] d, int from, int end) {
        java.util.ArrayList<int[]> out = new java.util.ArrayList<>();
        int i = from, start = -1;
        while (i + 2 < end) {
            if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) {
                if (start >= 0) out.add(new int[]{start, trimZeros(d, start, i)});
                start = i + 3;
                i += 3;
            } else i++;
        }
        if (start >= 0 && start < end) out.add(new int[]{start, end});
        return out;
    }

    private static int trimZeros(byte[] d, int start, int end) {
        while (end > start && d[end - 1] == 0) end--;
        return end;
    }

    private static byte[] unescape(byte[] d, int from, int to) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(Math.max(0, to - from));
        int zeros = 0;
        for (int i = from; i < to; i++) {
            int b = d[i] & 0xff;
            if (zeros >= 2 && b == 3) { zeros = 0; continue; }
            o.write(b);
            zeros = b == 0 ? zeros + 1 : 0;
        }
        return o.toByteArray();
    }

    private static final class Bits {
        final byte[] d; int pos;
        Bits(byte[] d) { this.d = d; }
        int bit() {
            if (pos >= d.length * 8) throw new IllegalStateException("short");
            int b = (d[pos >> 3] >> (7 - (pos & 7))) & 1; pos++; return b;
        }
        int u(int n) { int v = 0; for (int i = 0; i < n; i++) v = (v << 1) | bit(); return v; }
        int ue() { int z = 0; while (bit() == 0) { if (++z > 31) throw new IllegalStateException(); } return (1 << z) - 1 + u(z); }
        int se() { int k = ue(); return (k & 1) == 1 ? (k + 1) / 2 : -(k / 2); }
    }

    private static final class W {
        final ByteArrayOutputStream o = new ByteArrayOutputStream(); int cur, n;
        void bit(int b) { cur = (cur << 1) | (b & 1); if (++n == 8) { o.write(cur); cur = 0; n = 0; } }
        void u(int v, int bits) { for (int i = bits - 1; i >= 0; i--) bit(v >>> i); }
        void ue(int v) { int x = v + 1, len = 32 - Integer.numberOfLeadingZeros(x); u(0, len - 1); u(x, len); }
        void se(int v) { ue(v > 0 ? 2 * v - 1 : -2 * v); }
        byte[] bytes() { while (n != 0) bit(0); return o.toByteArray(); }
    }
}
