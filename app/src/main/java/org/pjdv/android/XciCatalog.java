package org.pjdv.android;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Random-access reader of the clear game-card directory. All offsets are 64-bit. */
final class XciCatalog {
    static final class Invalid extends IOException {}

    static final class Partition {
        final String name;
        final int files;
        final int ncas;
        private final List<Entry> members;

        Partition(String name, List<Entry> entries) {
            this.name = name;
            this.members = entries;
            this.files = entries.size();
            int archives = 0;
            for (Entry entry : entries) {
                if (entry.name.toLowerCase(Locale.ROOT).endsWith(".nca")) archives++;
            }
            this.ncas = archives;
        }
    }

    final long imageBytes;
    final long directoryBytesRead;
    final List<Partition> partitions;

    private XciCatalog(long size, long bytesRead, List<Partition> partitions) {
        this.imageBytes = size;
        this.directoryBytesRead = bytesRead;
        this.partitions = partitions;
    }

    static final class Entry {
        final String name;
        final long start;
        final long length;

        Entry(String name, long start, long length) {
            this.name = name;
            this.start = start;
            this.length = length;
        }
    }

    Entry secureMember(String name) {
        for (Partition partition:partitions) if (partition.name.equals("secure"))
            for (Entry entry:partition.members) if (entry.name.equals(name)) return entry;
        return null;
    }

    static XciCatalog inspect(FileChannel file) throws IOException {
        Reader reader = new Reader(file);
        long size = file.size();
        ByteBuffer head = reader.read(0, 512, size);
        if (head.getInt(0x100) != 0x44414548) throw new Invalid(); // HEAD
        long root = head.getLong(0x130);
        long declared = head.getLong(0x138);
        if (root < 512 || root > size || declared < 16 || declared > size - root) throw new Invalid();
        List<Entry> roots = reader.directory(root, size, 16, declared);
        if (roots.isEmpty()) throw new Invalid();
        List<Partition> result = new ArrayList<>();
        for (Entry partition : roots) {
            List<Entry> payload = reader.directory(partition.start, partition.start + partition.length,
                    8192, partition.length);
            result.add(new Partition(partition.name, payload));
        }
        return new XciCatalog(size, reader.bytesRead, result);
    }

    private static final class Reader {
        private final FileChannel file;
        private long bytesRead;

        Reader(FileChannel file) { this.file = file; }

        ByteBuffer read(long offset, int length, long end) throws IOException {
            if (offset < 0 || offset > end || length < 0 || length > end - offset
                    || bytesRead + length > 8 * 1024 * 1024) throw new Invalid();
            ByteBuffer result = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
            while (result.hasRemaining()) {
                int read = file.read(result, offset + result.position());
                if (read <= 0) throw new Invalid();
            }
            bytesRead += length;
            result.flip();
            return result;
        }

        List<Entry> directory(long start, long end, int maxEntries, long maxHeader) throws IOException {
            ByteBuffer header = read(start, 16, end);
            if (header.getInt() != 0x30534648) throw new Invalid(); // HFS0
            int count = header.getInt();
            int strings = header.getInt();
            if (count < 0 || count > maxEntries || strings < 0 || strings > 2 * 1024 * 1024)
                throw new Invalid();
            int names = count * 64;
            int bodyBytes = names + strings;
            if (16L + bodyBytes > maxHeader) throw new Invalid();
            ByteBuffer body = read(start + 16, bodyBytes, end);
            long data = start + 16 + bodyBytes;
            List<Entry> entries = new ArrayList<>(count);
            Set<String> unique = new HashSet<>();
            for (int i = 0; i < count; i++) {
                int record = 64 * i;
                long relative = body.getLong(record);
                long length = body.getLong(record + 8);
                int nameOffset = body.getInt(record + 16);
                long hashSize = Integer.toUnsignedLong(body.getInt(record + 20));
                if (relative < 0 || relative > end - data || length < 0 || length > end - data - relative
                        || hashSize > length || nameOffset < 0 || nameOffset >= strings) throw new Invalid();
                int first = names + nameOffset;
                int stop = first;
                while (stop < body.limit() && stop - first <= 255 && body.get(stop) != 0) stop++;
                if (stop == first || stop == body.limit() || stop - first > 255) throw new Invalid();
                String name;
                try {
                    name = StandardCharsets.UTF_8.newDecoder()
                            .decode(ByteBuffer.wrap(body.array(), first, stop - first)).toString();
                } catch (CharacterCodingException e) {
                    throw new Invalid();
                }
                if (!unique.add(name) || name.contains("/") || name.contains("\\")
                        || name.codePoints().anyMatch(Character::isISOControl)) throw new Invalid();
                entries.add(new Entry(name, data + relative, length));
            }
            List<Entry> ordered = new ArrayList<>(entries);
            ordered.sort(Comparator.comparingLong(e -> e.start));
            long previousEnd = data;
            for (Entry entry : ordered) {
                if (entry.length == 0) continue;
                if (entry.start < previousEnd) throw new Invalid();
                previousEnd = entry.start + entry.length;
            }
            return entries;
        }
    }
}
