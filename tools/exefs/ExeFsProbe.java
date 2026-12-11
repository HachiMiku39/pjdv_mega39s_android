package org.pjdv.qa;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Locale;

/** Read-only ExeFS inspection on Android. All input comes from stdin. */
public final class ExeFsProbe {
    private static final int SEGMENT_LIMIT = 32 * 1024 * 1024;
    private static final int FILE_LIMIT = 128 * 1024 * 1024;
    private static final int HEADER_SIZE = 0x100;
    private static final String[] NAMES = {"text", "ro", "data"};

    private static native boolean decodeLz4(byte[] input, byte[] output);

    private static void require(boolean condition, String error) throws IOException {
        if (!condition) throw new IOException(error);
    }

    private static String hex(byte[] data) {
        StringBuilder result = new StringBuilder(data.length * 2);
        for (byte b : data) result.append(String.format(Locale.ROOT, "%02x", b & 255));
        return result.toString();
    }

    private static long u32(ByteBuffer b, int at) {
        return Integer.toUnsignedLong(b.getInt(at));
    }

    private static void discard(DataInputStream input, long count) throws IOException {
        byte[] scratch = new byte[16 * 1024];
        while (count > 0) {
            int size = (int)Math.min(count, scratch.length);
            input.readFully(scratch, 0, size);
            count -= size;
        }
    }

    private static final class Segment {
        final int index, rawSize, storedSize;
        final long fileOffset, memoryOffset;
        final boolean compressed, hasDigest;
        final byte[] expected;

        Segment(ByteBuffer h, int i, int flags, long fileSize) throws IOException {
            index = i;
            fileOffset = u32(h, 0x10 + 16*i);
            memoryOffset = u32(h, 0x14 + 16*i);
            long raw = u32(h, 0x18 + 16*i);
            compressed = (flags & (1 << i)) != 0;
            hasDigest = (flags & (8 << i)) != 0;
            long stored = compressed ? u32(h, 0x60 + 4*i) : raw;
            require(raw <= SEGMENT_LIMIT && stored <= SEGMENT_LIMIT, "segment size exceeds QA limit");
            require(fileOffset >= HEADER_SIZE && fileOffset + stored <= fileSize, "segment outside file");
            require(memoryOffset + raw <= 0x100000000L, "segment outside module address range");
            rawSize = (int)raw;
            storedSize = (int)stored;
            expected = Arrays.copyOfRange(h.array(), 0xa0 + 32*i, 0xc0 + 32*i);
        }

        void read(DataInputStream input) throws Exception {
            byte[] stored = new byte[storedSize];
            input.readFully(stored);
            byte[] raw = stored;
            if (compressed) {
                raw = new byte[rawSize];
                require(decodeLz4(stored, raw), "invalid LZ4 block or decoded size");
            }
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(raw);
            require(!hasDigest || MessageDigest.isEqual(digest, expected), "segment SHA-256 mismatch");
            System.out.printf(Locale.ROOT, "segment %s %d %d %d %d %s %s %s%n", NAMES[index],
                fileOffset, memoryOffset, storedSize, rawSize, compressed ? "lz4" : "plain",
                hasDigest ? "header_verified" : "header_absent", hex(digest));
        }
    }

    private static void readModule(DataInputStream input, long size) throws Exception {
        require(size >= HEADER_SIZE && size <= FILE_LIMIT, "unsupported NSO size");
        byte[] header = new byte[HEADER_SIZE];
        input.readFully(header);
        ByteBuffer h = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
        require(h.getInt(0) == 0x304f534e && h.getInt(4) == 0, "expected NSO0 version 0");
        Segment[] segs = new Segment[3];
        for (int i=0; i<3; ++i) segs[i] = new Segment(h, i, h.getInt(12), size);
        long bss = u32(h, 0x3c);
        require(segs[2].memoryOffset + segs[2].rawSize + bss <= 0x100000000L, "BSS outside module");
        Arrays.sort(segs, Comparator.comparingLong(s -> s.memoryOffset));
        long memoryEnd = 0;
        for (Segment s : segs) {
            require(s.rawSize == 0 || s.memoryOffset >= memoryEnd, "overlapping memory segments");
            if (s.rawSize > 0) memoryEnd = s.memoryOffset + s.rawSize;
        }
        Arrays.sort(segs, Comparator.comparingLong(s -> s.fileOffset));
        long offset = HEADER_SIZE;
        for (Segment s : segs) {
            if (s.storedSize > 0) {
                require(s.fileOffset >= offset, "overlapping stored segments");
                discard(input, s.fileOffset - offset);
                offset = s.fileOffset + s.storedSize;
            }
            s.read(input);
        }
        discard(input, size - offset);
        System.out.printf(Locale.ROOT, "nso %s %d%n", hex(Arrays.copyOfRange(header, 0x40, 0x60)), bss);
    }

    private static void readNpdm(DataInputStream input, long size) throws Exception {
        require(size >= 0x80 && size <= 1024 * 1024, "unsupported NPDM size");
        byte[] bytes = new byte[(int)size];
        input.readFully(bytes);
        ByteBuffer b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        require(b.getInt(0) == 0x4154454d, "expected NPDM META");
        long aci = u32(b, 0x70), aciSize = u32(b, 0x74);
        long acid = u32(b, 0x78), acidSize = u32(b, 0x7c);
        require(aci >= 0x80 && aciSize >= 0x40 && aci + aciSize <= size, "ACI0 outside NPDM");
        require(acid >= 0x80 && acidSize >= 0x240 && acid + acidSize <= size, "ACID outside NPDM");
        require(aci + aciSize <= acid || acid + acidSize <= aci, "overlapping NPDM blocks");
        int ia = (int)aci, id = (int)acid + 0x200;
        require(b.getInt(ia) == 0x30494341 && b.getInt(id) == 0x44494341, "invalid ACI0 or ACID magic");
        long title = b.getLong(ia + 0x10);
        require(Long.compareUnsigned(title, b.getLong(id + 0x10)) >= 0 &&
                Long.compareUnsigned(title, b.getLong(id + 0x18)) <= 0, "title outside declared range");
        System.out.printf(Locale.ROOT, "title %016X%n", title);
    }

    public static void main(String[] args) {
        try {
            require(args.length == 3, "expected native-library nso|npdm byte-count");
            System.load(args[0]);
            long size = Long.parseLong(args[2]);
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            DataInputStream input = new DataInputStream(new DigestInputStream(System.in, digest));
            if ("npdm".equals(args[1])) readNpdm(input, size);
            else if ("nso".equals(args[1])) readModule(input, size);
            else throw new IOException("unknown input format");
            require(input.read() == -1, "trailing input beyond advertised size");
            System.out.printf(Locale.ROOT, "file %d %s%n", size, hex(digest.digest()));
        } catch (Exception error) {
            System.err.println("Rejected: " + error.getMessage());
            System.exit(2);
        }
    }
}
