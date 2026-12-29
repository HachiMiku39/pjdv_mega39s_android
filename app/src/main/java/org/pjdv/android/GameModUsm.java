package org.pjdv.android;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Pure-Java streaming CRI Sofdec2 (.usm) demuxer for unencrypted IVF/VP9 video streams.
 * Shared between Android's MediaCodec transcoder (GameModPcVideo) and JVM unit tests.
 */
final class GameModUsm {
    static final class Info {
        final int width, height, rate, scale, declaredFrames;
        Info(int width, int height, int rate, int scale, int declaredFrames) {
            this.width = width;
            this.height = height;
            this.rate = rate;
            this.scale = scale;
            this.declaredFrames = declaredFrames;
        }
    }

    interface FrameSink {
        void onHeader(Info info) throws IOException;
        void onFrame(byte[] vp9Data, long stamp, long fileOffset, long fileTotal) throws IOException;
    }

    private static int u16BE(byte[] b, int o) {
        return ((b[o] & 255) << 8) | (b[o + 1] & 255);
    }

    private static int u32BE(byte[] b, int o) {
        return ((b[o] & 255) << 24) | ((b[o + 1] & 255) << 16) | ((b[o + 2] & 255) << 8) | (b[o + 3] & 255);
    }

    private static int u16LE(byte[] b, int o) {
        return (b[o] & 255) | ((b[o + 1] & 255) << 8);
    }

    private static int u32LE(byte[] b, int o) {
        return (b[o] & 255) | ((b[o + 1] & 255) << 8) | ((b[o + 2] & 255) << 16) | ((b[o + 3] & 255) << 24);
    }

    private static long u64LE(byte[] b, int o) {
        return (u32LE(b, o) & 0xffffffffL) | ((u32LE(b, o + 4) & 0xffffffffL) << 32);
    }

    private static byte[] readExact(RandomAccessFile f, long at, int count, long total) throws IOException {
        if (at < 0 || count < 0 || count > (16 << 20) || at > total || count > total - at) {
            throw new IOException("Invalid USM read at " + at + " len " + count);
        }
        byte[] buf = new byte[count];
        f.seek(at);
        f.readFully(buf);
        return buf;
    }

    /** Streams every VP9 frame out of an unencrypted CRI Sofdec2 USM file. Returns decoded frame count. */
    static int demux(Path source, FrameSink sink) throws IOException {
        long total = Files.size(source);
        if (total <= 32 || total > (16L << 30)) throw new IOException("USM file size out of range");
        Info info = null;
        int frames = 0;
        long last = -1, step = 0;
        boolean ended = false;

        try (RandomAccessFile f = new RandomAccessFile(source.toFile(), "r")) {
            long offset = 0;
            while (offset < total) {
                byte[] h = readExact(f, offset, 32, total);
                String tag = new String(h, 0, 4, StandardCharsets.US_ASCII);
                if (offset == 0 && !"CRID".equals(tag)) {
                    throw new IOException("Not a CRI USM file: " + source.getFileName());
                }
                if (!"CRID".equals(tag) && !"@SFV".equals(tag) && !"@SFA".equals(tag)
                        && !"@SBT".equals(tag) && !"@CUE".equals(tag) && !"@ALP".equals(tag)) {
                    throw new IOException("Unsupported USM chunk tag: " + tag);
                }
                long length = u32BE(h, 4) & 0xffffffffL;
                int header = u16BE(h, 8);
                int padding = u16BE(h, 10);
                int enc = h[12] & 255;
                int dtype = h[15] & 255;
                long end = offset + 8 + length;
                long start = offset + 8 + header;
                long stop = end - padding;
                if (header < 24 || end > total || padding > length || start > stop || end <= offset) {
                    throw new IOException("Corrupt USM chunk bounds");
                }
                if ("@ALP".equals(tag) && dtype == 0) {
                    throw new IOException("Alpha-channel USM not supported: " + source.getFileName());
                }
                if ("@SFV".equals(tag) && dtype == 2) {
                    byte[] ctrl = readExact(f, start, (int) Math.min(32, stop - start), total);
                    String cs = new String(ctrl, StandardCharsets.US_ASCII);
                    if (cs.startsWith("#CONTENTS END")) ended = true;
                }
                if ("@SFV".equals(tag) && dtype == 0) {
                    if (enc != 0) {
                        throw new IOException("Encrypted USM stream not supported: " + source.getFileName());
                    }
                    long at = start;
                    if (info == null) {
                        if (stop - at < 32) throw new IOException("Truncated IVF header in USM");
                        byte[] b = readExact(f, at, 32, total);
                        at += 32;
                        if (!"DKIF".equals(new String(b, 0, 4, StandardCharsets.US_ASCII))
                                || !"VP90".equals(new String(b, 8, 4, StandardCharsets.US_ASCII))
                                || u16LE(b, 4) != 0 || u16LE(b, 6) != 32) {
                            throw new IOException("Unsupported USM video codec (expected IVF/VP90): " + source.getFileName());
                        }
                        int w = u16LE(b, 12), ht = u16LE(b, 14);
                        int rate = u32LE(b, 16), scale = u32LE(b, 20), declared = u32LE(b, 24);
                        if (w < 1 || w > 4096 || ht < 1 || ht > 4096 || rate <= 0 || scale <= 0) {
                            throw new IOException("Invalid IVF video parameters: " + w + "x" + ht + " " + rate + "/" + scale);
                        }
                        info = new Info(w, ht, rate, scale, declared);
                        sink.onHeader(info);
                    }
                    while (at < stop) {
                        if (stop - at < 12) throw new IOException("Truncated IVF frame header");
                        byte[] fh = readExact(f, at, 12, total);
                        at += 12;
                        int sz = u32LE(fh, 0);
                        long stamp = u64LE(fh, 4);
                        if (sz <= 0 || sz > (16 << 20) || sz > stop - at || stamp <= last || stamp > 1_000_000_000_000L) {
                            throw new IOException("Invalid IVF frame at offset " + at + " sz=" + sz + " stamp=" + stamp);
                        }
                        byte[] data = readExact(f, at, sz, total);
                        at += sz;
                        sink.onFrame(data, stamp, at, total);
                        if (last >= 0) step = stamp - last;
                        last = stamp;
                        frames++;
                        if (frames > 1_000_000) throw new IOException("USM frame limit exceeded");
                    }
                }
                offset = end;
            }
        }
        if (info == null || frames == 0) throw new IOException("No VP9 frames found in USM: " + source.getFileName());
        if (info.declaredFrames != 0 && info.declaredFrames != frames) {
            boolean okMs = info.rate == 1000 && info.scale == 1 && ended && step > 0
                    && info.declaredFrames >= last && (info.declaredFrames - last) <= step + 2;
            if (!okMs) {
                throw new IOException("USM frame count mismatch: declared=" + info.declaredFrames + " got=" + frames);
            }
        }
        return frames;
    }

    /** Header-only probe for JVM verification without transcoding. */
    static Info probe(Path source) throws IOException {
        final Info[] out = new Info[1];
        demux(source, new FrameSink() {
            @Override public void onHeader(Info info) { out[0] = info; }
            @Override public void onFrame(byte[] vp9Data, long stamp, long fileOffset, long fileTotal) {}
        });
        return out[0];
    }
}
