package org.pjdv.android;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Single-pass RAR reader. All output goes through GameModStore's ZIP/folder visitor. */
final class GameModArchive extends InputStream {
    static final class InvalidRar extends IOException {
        InvalidRar(String message) { super(message); }
    }
    static final class UnknownFormat extends IOException {
        UnknownFormat() { super("Choose a ZIP or RAR archive"); }
    }

    // Limit probing to the main header. In particular, a split archive can contain
    // complete files in the first volume that look like a complete Mod in isolation.
    static boolean isRar(BufferedInputStream input) throws IOException {
        input.mark(128);
        try {
            DataInputStream header = new DataInputStream(input);
            int magic = header.readInt();
            if (magic == 0x504b0304 || magic == 0x504b0506) return false;
            if (magic != 0x52617221 || header.readUnsignedShort() != 0x1a07) throw new UnknownFormat();
            int version = header.readUnsignedByte();
            if (version == 0) {
                header.readUnsignedShort();
                if (header.readUnsignedByte() != 0x73 || (header.readUnsignedByte() & 0x81) != 0)
                    throw new InvalidRar("Unsupported RAR4 header");
            } else if (version == 1 && header.readUnsignedByte() == 0) {
                header.readInt(); // CRC, checked by the reader
                vint(header); // main header size
                if (vint(header) != 1) throw new InvalidRar("Expected unencrypted RAR5 main header");
                long flags = vint(header);
                if ((flags & 1) != 0) vint(header);
                if ((flags & 2) != 0) vint(header);
                if ((vint(header) & 1) != 0) throw new InvalidRar("Split RAR5 archive");
            } else throw new InvalidRar("Unsupported RAR version");
            return true;
        } catch (EOFException truncated) {
            throw new InvalidRar("Truncated archive header");
        } finally {
            input.reset();
        }
    }

    private static long vint(DataInputStream input) throws IOException {
        long value = 0;
        for (int shift = 0; shift <= 63; shift += 7) {
            int b = input.readUnsignedByte();
            if (shift == 63 && b > 1) break;
            value |= (long)(b & 127) << shift;
            if (b < 128) return value;
        }
        throw new InvalidRar("Invalid RAR header length");
    }

    private final GameModStore.Visitor visitor;
    private final Set<String> names = new HashSet<>();
    private long handle, expanded;
    private GameModArchive(GameModStore.Visitor visitor) { this.visitor = visitor; }

    static void visit(InputStream source, GameModStore.Visitor visitor) throws IOException {
        System.loadLibrary("pjdv_rar");
        walk(source, new GameModArchive(visitor));
    }

    private static native void walk(InputStream source, GameModArchive sink) throws IOException;
    private static native int readData(long handle, byte[] bytes, int offset, int count) throws IOException;

    // Called synchronously by ModRar.c. The handle never outlives the visitor call.
    private void entry(long current, byte[] path, boolean directory, long size) throws IOException {
        if (size < 0 || size > GameModAnalysis.MAX_BYTES - expanded) throw new IOException("Mod exceeds import limit");
        expanded += size;
        String name;
        try {
            name = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(path)).toString();
        } catch (CharacterCodingException invalid) {
            throw new InvalidRar("Invalid RAR filename");
        }
        name = Normalizer.normalize(name.replace('\\', '/'), Normalizer.Form.NFC);
        if (!directory && !names.add(name.toLowerCase(Locale.ROOT)))
            throw new GameModAnalysis.Problem(GameModAnalysis.Kind.CONFLICT, "Repeated RAR entry: " + name);
        handle = current;
        try {
            visitor.file(name, directory, size, -1, () -> directory ? new ByteArrayInputStream(new byte[0]) : this);
        } finally {
            handle = 0;
        }
    }

    @Override public int read(byte[] bytes, int offset, int count) throws IOException {
        if (offset < 0 || count < 0 || offset > bytes.length - count) throw new IndexOutOfBoundsException();
        if (count == 0) return 0;
        if (handle == 0) throw new IOException("RAR entry is closed");
        return readData(handle, bytes, offset, count);
    }

    @Override public int read() throws IOException {
        byte[] one = new byte[1];
        return read(one, 0, 1) == -1 ? -1 : one[0] & 255;
    }
}
