package org.pjdv.android;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.UnaryOperator;
import java.util.zip.*;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Bounded classic Switch/FT FARC codec (FArc, FArC, counted FARC).
 * Mirrors Apple ModFormats.swift archive readers/writers with strict limits
 * and passthrough rewrite so large texture gzip blocks never inflate into heap.
 */
final class GameModFarc {
    static final int FILE_LIMIT = 64 << 20;
    private static final int INDEX_LIMIT = 16 << 20;
    private static final int TOTAL_LIMIT = 128 << 20;
    private static final int LARGE_TOTAL_LIMIT = 384 << 20;
    private static final int MAX_ENTRIES = 100_000;

    // Fixed format-level AES-128-CBC key for counted UI FARC (not a console key).
    private static final byte[] FARC_CBC_KEY = new byte[]{
            0x13, 0x72, (byte) 0xd5, 0x7b, 0x6e, (byte) 0x9e, 0x31, (byte) 0xeb,
            (byte) 0xa2, 0x39, (byte) 0xb8, 0x3c, 0x15, 0x57, (byte) 0xc6, (byte) 0xbb
    };

    private GameModFarc() {}

    static final class Block {
        final String name;
        final byte[] data;
        Block(String name, byte[] data) {
            this.name = name;
            this.data = data;
        }
    }

    static final class Entry {
        final String name;
        final int offset;
        final int packed;
        final int expanded;
        final boolean compressed;
        Entry(String name, int offset, int packed, int expanded, boolean compressed) {
            this.name = name;
            this.offset = offset;
            this.packed = packed;
            this.expanded = expanded;
            this.compressed = compressed;
        }
    }

    @FunctionalInterface
    interface EntryEdit {
        byte[] edit(String name, byte[] raw) throws IOException;
    }

    private static IOException invalid(String msg) {
        return new GameModAnalysis.Problem(GameModAnalysis.Kind.CONFLICT, "Conflict: archive / " + msg);
    }

    private static int u32be(byte[] b, int at) throws IOException {
        if (at < 0 || at > b.length - 4) throw invalid("truncated header");
        long v = ((b[at] & 0xffL) << 24) | ((b[at + 1] & 0xffL) << 16)
                | ((b[at + 2] & 0xffL) << 8) | (b[at + 3] & 0xffL);
        if (v > Integer.MAX_VALUE) throw invalid("offset overflow");
        return (int) v;
    }

    private static void put32be(byte[] b, int at, int value) {
        b[at] = (byte) (value >>> 24);
        b[at + 1] = (byte) (value >>> 16);
        b[at + 2] = (byte) (value >>> 8);
        b[at + 3] = (byte) value;
    }

    private static int indexOfZero(byte[] b, int from, int end) {
        for (int i = from; i < end; i++) {
            if (b[i] == 0) return i;
        }
        return -1;
    }

    static List<Entry> index(byte[] b) throws IOException {
        if (b.length < 12 || b.length > FILE_LIMIT) throw invalid("invalid FARC size");
        String sig = new String(b, 0, 4, StandardCharsets.US_ASCII);
        if (!"FArC".equals(sig) && !"FArc".equals(sig)) throw invalid("unsupported FARC magic: " + sig);
        int end = u32be(b, 4) + 8;
        if (end < 12 || end > Math.min(b.length, INDEX_LIMIT)) throw invalid("invalid FARC header length");
        boolean hasSize = "FArC".equals(sig);
        List<Entry> rows = new ArrayList<>();
        Set<String> names = new HashSet<>();
        int at = 12;
        long total = 0;
        while (at < end) {
            int zero = indexOfZero(b, at, end);
            if (zero < 0) throw invalid("unterminated entry name");
            String name = new String(b, at, zero - at, StandardCharsets.UTF_8);
            if (name.isEmpty()) break;
            if (!names.add(name) || rows.size() >= MAX_ENTRIES) throw invalid("duplicate or excessive entry");
            int metaLen = hasSize ? 12 : 8;
            if (zero + 1 + metaLen > end) throw invalid("truncated entry metadata");
            int off = u32be(b, zero + 1);
            int packed = u32be(b, zero + 5);
            int declared = hasSize ? u32be(b, zero + 9) : 0;
            int expanded = declared > 0 ? declared : packed;
            if (expanded < 0 || expanded > (256 << 20) || off < end || off > b.length - packed)
                throw invalid("invalid entry span");
            if (total > LARGE_TOTAL_LIMIT - expanded) throw invalid("archive exceeds expanded limit");
            total += expanded;
            rows.add(new Entry(name, off, packed, expanded, declared > 0));
            at = zero + 1 + metaLen;
        }
        return rows;
    }

    static byte[] readEntry(byte[] b, Entry e) throws IOException {
        if (e.expanded > FILE_LIMIT) throw invalid("entry exceeds file limit");
        if (e.offset < 0 || e.packed < 0 || e.offset > b.length - e.packed) throw invalid("entry out of bounds");
        if (!e.compressed) return Arrays.copyOfRange(b, e.offset, e.offset + e.packed);
        return gunzip(b, e.offset, e.packed, e.expanded);
    }

    static byte[] gunzip(byte[] src, int off, int len, int expected) throws IOException {
        if (expected < 0 || expected > FILE_LIMIT) throw invalid("gzip expanded size out of limit");
        try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(src, off, len), 8192)) {
            byte[] out = new byte[expected];
            int pos = 0;
            while (pos < expected) {
                int n = gis.read(out, pos, expected - pos);
                if (n < 0) break;
                pos += n;
            }
            if (pos != expected || gis.read() != -1) throw invalid("gzip length mismatch");
            return out;
        }
    }

    static byte[] gzip(byte[] data) throws IOException {
        if (data.length > FILE_LIMIT) throw invalid("gzip input exceeds limit");
        ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.min(data.length, 65536));
        try (GZIPOutputStream gos = new GZIPOutputStream(baos)) {
            gos.write(data);
        }
        return baos.toByteArray();
    }

    static List<Block> read(byte[] b) throws IOException {
        if (b.length < 12 || b.length > FILE_LIMIT) throw invalid("invalid FARC size");
        String sig = new String(b, 0, 4, StandardCharsets.US_ASCII);
        if ("FARC".equals(sig)) return readCounted(b);
        List<Entry> entries = index(b);
        List<Block> out = new ArrayList<>(entries.size());
        long total = 0;
        for (Entry e : entries) {
            if (e.expanded > FILE_LIMIT || total > TOTAL_LIMIT - e.expanded) throw invalid("archive exceeds memory limit");
            total += e.expanded;
            out.add(new Block(e.name, readEntry(b, e)));
        }
        return out;
    }

    private static byte[] farcCbc(byte[] data, int off, int len, byte[] iv, int ivOff) throws IOException {
        int aligned = (len / 16) * 16;
        if (aligned <= 0 || aligned > FILE_LIMIT) throw invalid("invalid encrypted FARC block");
        try {
            Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(FARC_CBC_KEY, "AES"), new IvParameterSpec(iv, ivOff, 16));
            return cipher.doFinal(data, off, aligned);
        } catch (Exception e) {
            throw invalid("FARC CBC decrypt failed");
        }
    }

    private static List<Block> readCounted(byte[] b) throws IOException {
        int end = u32be(b, 4) + 8;
        if (end < 32 || end > Math.min(b.length, INDEX_LIMIT)) throw invalid("invalid counted FARC header");
        int flags = u32be(b, 8);
        if ((flags & ~6) != 0) throw invalid("unsupported counted FARC flags");
        byte[] header = (flags & 4) != 0
                ? farcCbc(b, 32, end - 32, b, 16)
                : Arrays.copyOfRange(b, 16, end);
        int headSize = u32be(header, 0);
        int count = u32be(header, 8);
        int entrySize = u32be(header, 12);
        if (headSize < 16 || headSize > header.length || count > MAX_ENTRIES || entrySize < 16 || entrySize > 256)
            throw invalid("invalid counted FARC directory");
        int at = headSize;
        long total = 0;
        List<Block> out = new ArrayList<>(count);
        Set<String> names = new HashSet<>();
        List<int[]> regions = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int zero = indexOfZero(header, at, header.length);
            if (zero < 0) throw invalid("unterminated counted entry name");
            String name = new String(header, at, zero - at, StandardCharsets.UTF_8);
            if (name.isEmpty() || !names.add(name)) throw invalid("invalid or duplicate counted entry");
            int off = u32be(header, zero + 1);
            int packed = u32be(header, zero + 5);
            int size = u32be(header, zero + 9);
            int eflags = u32be(header, zero + 13);
            if ((eflags & ~6) != 0) throw invalid("unsupported entry flags");
            if (size > FILE_LIMIT || total > TOTAL_LIMIT - size || off < end) throw invalid("counted entry limit");
            total += size;
            int length = (eflags & 4) != 0 ? ((packed + 15) / 16) * 16 : packed;
            if (off > b.length - length) throw invalid("counted entry out of bounds");
            regions.add(new int[]{off, off + length});
            byte[] raw;
            if ((eflags & 4) != 0) {
                if (length < 32) throw invalid("truncated encrypted entry");
                raw = farcCbc(b, off + 16, length - 16, b, off);
            } else {
                raw = Arrays.copyOfRange(b, off, off + length);
            }
            if ((eflags & 2) != 0 && packed != size) {
                raw = gunzip(raw, 0, raw.length, size);
            } else {
                if (raw.length < size) throw invalid("truncated entry payload");
                if (raw.length > size) raw = Arrays.copyOf(raw, size);
            }
            out.add(new Block(name, raw));
            at = zero + 1 + entrySize;
            if (at > header.length) throw invalid("counted directory overflow");
        }
        regions.sort(Comparator.comparingInt(r -> r[0]));
        for (int i = 1; i < regions.size(); i++) {
            if (regions.get(i - 1)[1] > regions.get(i)[0]) throw invalid("overlapping counted entries");
        }
        return out;
    }

    /** Rewrite an archive, editing only *_obj.bin entries; other gzip blocks stay byte-for-byte intact. */
    static byte[] rewriteArchive(byte[] b, UnaryOperator<String> rename, EntryEdit edit) throws IOException {
        List<Entry> entries = index(b);
        List<String> names = new ArrayList<>(entries.size());
        List<byte[]> payloads = new ArrayList<>(entries.size());
        int[] expanded = new int[entries.size()];
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.get(i);
            byte[] changed = e.name.endsWith("_obj.bin") ? edit.edit(e.name, readEntry(b, e)) : null;
            if (changed != null) {
                names.add(rename.apply(e.name));
                payloads.add(gzip(changed));
                expanded[i] = changed.length;
            } else {
                names.add(rename.apply(e.name));
                payloads.add(Arrays.copyOfRange(b, e.offset, e.offset + e.packed));
                expanded[i] = e.compressed ? e.expanded : 0;
            }
        }
        return encodeTable("FArC", names, payloads, expanded);
    }

    static byte[] encodeFArc(List<Block> blocks) throws IOException {
        List<String> names = new ArrayList<>(blocks.size());
        List<byte[]> payloads = new ArrayList<>(blocks.size());
        for (Block blk : blocks) {
            names.add(blk.name);
            payloads.add(blk.data);
        }
        return encodeTable("FArc", names, payloads, null);
    }

    static byte[] encodeFArC(List<Block> blocks) throws IOException {
        List<String> names = new ArrayList<>(blocks.size());
        List<byte[]> payloads = new ArrayList<>(blocks.size());
        int[] expanded = new int[blocks.size()];
        for (int i = 0; i < blocks.size(); i++) {
            Block blk = blocks.get(i);
            names.add(blk.name);
            byte[] gz = gzip(blk.data);
            payloads.add(gz);
            expanded[i] = blk.data.length;
        }
        return encodeTable("FArC", names, payloads, expanded);
    }

    private static byte[] encodeTable(String sig, List<String> names, List<byte[]> payloads, int[] expanded) throws IOException {
        boolean hasSize = expanded != null;
        int metaLen = hasSize ? 12 : 8;
        long headerLen = 12;
        byte[][] nameBytes = new byte[names.size()][];
        for (int i = 0; i < names.size(); i++) {
            String n = names.get(i);
            if (n.isEmpty() || n.indexOf('\0') >= 0) throw invalid("invalid output entry name");
            nameBytes[i] = n.getBytes(StandardCharsets.UTF_8);
            headerLen += nameBytes[i].length + 1 + metaLen;
        }
        long alignedHeader = (headerLen + 15) & ~15L;
        long total = alignedHeader;
        for (byte[] p : payloads) {
            long pad = (-(total + p.length)) & 15L;
            total += p.length + pad;
            if (total > FILE_LIMIT) throw invalid("output archive exceeds limit");
        }
        byte[] out = new byte[(int) total];
        byte[] magic = sig.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(magic, 0, out, 0, 4);
        put32be(out, 4, (int) (headerLen - 8));
        put32be(out, 8, 16);
        int hp = 12;
        int dp = (int) alignedHeader;
        for (int i = 0; i < names.size(); i++) {
            byte[] nb = nameBytes[i];
            byte[] p = payloads.get(i);
            System.arraycopy(nb, 0, out, hp, nb.length);
            hp += nb.length + 1; // null terminator already 0
            put32be(out, hp, dp);
            put32be(out, hp + 4, p.length);
            if (hasSize) put32be(out, hp + 8, expanded[i]);
            hp += metaLen;
            System.arraycopy(p, 0, out, dp, p.length);
            int pad = (-(dp + p.length)) & 15;
            dp += p.length + pad;
        }
        return out;
    }
}
