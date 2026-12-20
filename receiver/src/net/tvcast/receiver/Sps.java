package net.tvcast.receiver;

import java.io.ByteArrayOutputStream;

/**
 * Rewrites an H.264 SPS so the decoder may output every picture the moment it is decoded.
 * It also states the frame rate: without one this TV's decoder "guesses" and holds frames back.
 *
 * Without VUI "bitstream restriction" a decoder must assume frames can be reordered and may keep
 * up to a full picture buffer before showing anything. We never use B-frames, so we state that
 * outright: max_num_reorder_frames = 0, max_dec_frame_buffering = number of reference frames.
 * (Game streaming clients such as Moonlight do the same for the same reason.)
 */
final class Sps {
    private Sps() { }

    /** Takes an Annex-B blob (SPS, PPS, ...) and returns it with the SPS rewritten; on any doubt, the input. */
    /** The frame rate we declare to the decoder (see Receiver.startDecoder). */
    static final int FPS = 60;

    static byte[] lowLatency(byte[] annexB) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(annexB.length + 16);
            int i = 0;
            while (i < annexB.length) {
                int start = nextStart(annexB, i);
                if (start < 0) break;
                int sc = annexB[start + 2] == 1 ? 3 : 4;
                int body = start + sc;
                int end = nextStart(annexB, body);
                if (end < 0) end = annexB.length;
                out.write(new byte[]{0, 0, 0, 1});
                byte[] nal = java.util.Arrays.copyOfRange(annexB, body, end);
                if (nal.length > 0 && (nal[0] & 0x1f) == 7) nal = rewrite(nal);
                out.write(nal);
                i = end;
            }
            return out.toByteArray();
        } catch (Exception e) {
            return annexB;
        }
    }

    private static int nextStart(byte[] d, int from) {
        for (int i = from; i + 3 <= d.length; i++) {
            if (d[i] == 0 && d[i + 1] == 0 && (d[i + 2] == 1 || (i + 3 < d.length && d[i + 2] == 0 && d[i + 3] == 1)))
                return i;
        }
        return -1;
    }

    private static byte[] rewrite(byte[] nal) {
        byte[] rbsp = unescape(nal, 1);
        R r = new R(rbsp);
        W w = new W();
        int profile = r.u(8); w.u(profile, 8);
        w.u(r.u(8), 8);  // constraint flags
        w.u(r.u(8), 8);  // level
        w.ue(r.ue());    // sps id
        if (profile == 100 || profile == 110 || profile == 122 || profile == 244 || profile == 44 || profile == 83
                || profile == 86 || profile == 118 || profile == 128 || profile == 138 || profile == 139
                || profile == 134 || profile == 135) {
            int chroma = r.ue(); w.ue(chroma);
            if (chroma == 3) w.u(r.u(1), 1);
            w.ue(r.ue()); w.ue(r.ue());       // bit depths
            w.u(r.u(1), 1);                   // qpprime_y_zero_transform_bypass
            int scaling = r.u(1); w.u(scaling, 1);
            if (scaling == 1) {
                for (int k = 0; k < (chroma != 3 ? 8 : 12); k++) {
                    int present = r.u(1); w.u(present, 1);
                    if (present == 1) {
                        int last = 8, next = 8;
                        for (int j = 0; j < (k < 6 ? 16 : 64); j++) {
                            if (next != 0) { int delta = r.se(); w.se(delta); next = (last + delta + 256) % 256; }
                            last = next == 0 ? last : next;
                        }
                    }
                }
            }
        }
        w.ue(r.ue());                         // log2_max_frame_num
        int poc = r.ue(); w.ue(poc);
        if (poc == 0) w.ue(r.ue());
        else if (poc == 1) {
            w.u(r.u(1), 1); w.se(r.se()); w.se(r.se());
            int n = r.ue(); w.ue(n);
            for (int k = 0; k < n; k++) w.se(r.se());
        }
        int refs = r.ue(); w.ue(refs);
        w.u(r.u(1), 1);                       // gaps_in_frame_num_allowed
        w.ue(r.ue()); w.ue(r.ue());           // width / height in macroblocks
        int frameMbsOnly = r.u(1); w.u(frameMbsOnly, 1);
        if (frameMbsOnly == 0) w.u(r.u(1), 1);
        w.u(r.u(1), 1);                       // direct_8x8_inference
        int crop = r.u(1); w.u(crop, 1);
        if (crop == 1) { w.ue(r.ue()); w.ue(r.ue()); w.ue(r.ue()); w.ue(r.ue()); }
        int vui = r.u(1);
        w.u(1, 1);
        if (vui == 1) {
            int ar = r.u(1); w.u(ar, 1);
            if (ar == 1) { int idc = r.u(8); w.u(idc, 8); if (idc == 255) { w.u(r.u(16), 16); w.u(r.u(16), 16); } }
            int ov = r.u(1); w.u(ov, 1);
            if (ov == 1) w.u(r.u(1), 1);
            int vs = r.u(1); w.u(vs, 1);
            if (vs == 1) {
                w.u(r.u(3), 3); w.u(r.u(1), 1);
                int cd = r.u(1); w.u(cd, 1);
                if (cd == 1) w.u(r.u(24), 24);
            }
            int cl = r.u(1); w.u(cl, 1);
            if (cl == 1) { w.ue(r.ue()); w.ue(r.ue()); }
            int ti = r.u(1);                  // the sender's timing info is replaced by ours
            if (ti == 1) { r.u(32); r.u(32); r.u(1); }
            timing(w);
            int nal_hrd = r.u(1); w.u(nal_hrd, 1);
            if (nal_hrd == 1) hrd(r, w);
            int vcl_hrd = r.u(1); w.u(vcl_hrd, 1);
            if (vcl_hrd == 1) hrd(r, w);
            if (nal_hrd == 1 || vcl_hrd == 1) w.u(r.u(1), 1);
            w.u(r.u(1), 1);                   // pic_struct_present
            r.u(1);                           // old bitstream_restriction_flag: replaced below
        } else {
            w.u(0, 1); w.u(0, 1); w.u(0, 1); w.u(0, 1);             // aspect, overscan, signal, chroma loc
            timing(w);
            w.u(0, 1); w.u(0, 1); w.u(0, 1);                       // nal hrd, vcl hrd, pic_struct
        }
        w.u(1, 1);            // bitstream_restriction_flag
        w.u(1, 1);            // motion_vectors_over_pic_boundaries
        w.ue(2);              // max_bytes_per_pic_denom
        w.ue(1);              // max_bits_per_mb_denom
        w.ue(16); w.ue(16);   // log2_max_mv_length h/v
        w.ue(0);              // max_num_reorder_frames
        w.ue(Math.max(1, refs)); // max_dec_frame_buffering
        w.u(1, 1);            // rbsp stop bit
        byte[] body = w.bytes();
        byte[] withHeader = new byte[body.length + 1];
        withHeader[0] = nal[0];
        System.arraycopy(body, 0, withHeader, 1, body.length);
        return escape(withHeader);
    }

    /** timing_info: rate = time_scale / (2 * num_units_in_tick); not fixed, frames may come less often. */
    private static void timing(W w) {
        w.u(1, 1); w.u(1, 32); w.u(FPS * 2, 32); w.u(0, 1);
    }

    private static void hrd(R r, W w) {
        int cnt = r.ue(); w.ue(cnt);
        w.u(r.u(4), 4); w.u(r.u(4), 4);
        for (int k = 0; k <= cnt; k++) { w.ue(r.ue()); w.ue(r.ue()); w.u(r.u(1), 1); }
        w.u(r.u(5), 5); w.u(r.u(5), 5); w.u(r.u(5), 5); w.u(r.u(5), 5);
    }

    private static byte[] unescape(byte[] d, int from) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(d.length);
        int zeros = 0;
        for (int i = from; i < d.length; i++) {
            int b = d[i] & 0xff;
            if (zeros >= 2 && b == 3) { zeros = 0; continue; }
            o.write(b);
            zeros = b == 0 ? zeros + 1 : 0;
        }
        return o.toByteArray();
    }

    private static byte[] escape(byte[] d) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(d.length + 8);
        int zeros = 0;
        for (int i = 0; i < d.length; i++) {
            int b = d[i] & 0xff;
            if (i > 0 && zeros >= 2 && b <= 3) { o.write(3); zeros = 0; }
            o.write(b);
            zeros = b == 0 ? zeros + 1 : 0;
        }
        return o.toByteArray();
    }

    private static final class R {
        final byte[] d; int pos;
        R(byte[] d) { this.d = d; }
        int bit() {
            if (pos >= d.length * 8) throw new IllegalStateException("sps too short");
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
