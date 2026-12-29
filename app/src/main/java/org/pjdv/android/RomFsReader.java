package org.pjdv.android;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Read-only random-access reader for standard Switch RomFS images (e.g. GameProgram/game.romfs).
 * Wire layout matches switchbrew/switch-tools src/romfs.c (and ExtractedRomFs.java).
 */
final class RomFsReader implements Closeable {
    interface Lookup {
        boolean exists(String rel);
        byte[] read(String rel) throws IOException;
        List<String> listFiles(String relPrefix);
    }

    private static final int MAX_FILE = 64 << 20;

    private final RandomAccessFile raf;
    private final long dataOffset;
    private final Map<String, long[]> files = new TreeMap<>(); // rel -> {offset, size}

    RomFsReader(Path romfsImage) throws IOException {
        raf = new RandomAccessFile(romfsImage.toFile(), "r");
        try {
            byte[] hdr = new byte[80];
            raf.readFully(hdr);
            ByteBuffer hb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
            long hdrLen = hb.getLong(0);
            if (hdrLen != 0x50L) throw new IOException("Unsupported RomFS header length: " + hdrLen);
            long dirMetaOff = hb.getLong(24);
            long dirMetaSz = hb.getLong(32);
            long fileMetaOff = hb.getLong(56);
            long fileMetaSz = hb.getLong(64);
            dataOffset = hb.getLong(72);
            if (dirMetaSz <= 0 || dirMetaSz > (32L << 20) || fileMetaSz < 0 || fileMetaSz > (64L << 20)) {
                throw new IOException("RomFS metadata table out of range");
            }
            byte[] dirMeta = new byte[(int) dirMetaSz];
            raf.seek(dirMetaOff);
            raf.readFully(dirMeta);
            byte[] fileMeta = new byte[(int) fileMetaSz];
            raf.seek(fileMetaOff);
            raf.readFully(fileMeta);
            walkDir(ByteBuffer.wrap(dirMeta).order(ByteOrder.LITTLE_ENDIAN),
                    ByteBuffer.wrap(fileMeta).order(ByteOrder.LITTLE_ENDIAN), 0, "", 0);
        } catch (IOException | RuntimeException e) {
            try { raf.close(); } catch (IOException ignored) {}
            throw e;
        }
    }

    private void walkDir(ByteBuffer dm, ByteBuffer fm, int dirOff, String prefix, int depth) throws IOException {
        if (depth > 32 || dirOff < 0 || dirOff + 24 > dm.limit()) return;
        int childDir = dm.getInt(dirOff + 8);
        int childFile = dm.getInt(dirOff + 12);

        // Enumerate files in this directory
        int fOff = childFile;
        int guard = 0;
        while (fOff != -1 && guard++ < 200_000) {
            if (fOff < 0 || fOff + 32 > fm.limit()) break;
            int sibling = fm.getInt(fOff + 4);
            long offset = fm.getLong(fOff + 8);
            long size = fm.getLong(fOff + 16);
            int nameLen = fm.getInt(fOff + 28);
            if (nameLen >= 0 && fOff + 32 + nameLen <= fm.limit()) {
                byte[] nb = new byte[nameLen];
                fm.position(fOff + 32);
                fm.get(nb);
                String name = new String(nb, StandardCharsets.UTF_8);
                String rel = prefix.isEmpty() ? name : prefix + "/" + name;
                files.put(rel, new long[]{offset, size});
            }
            fOff = sibling;
        }

        // Recurse into subdirectories
        int dOff = childDir;
        guard = 0;
        while (dOff != -1 && guard++ < 200_000) {
            if (dOff < 0 || dOff + 24 > dm.limit()) break;
            int sibling = dm.getInt(dOff + 4);
            int nameLen = dm.getInt(dOff + 20);
            if (nameLen >= 0 && dOff + 24 + nameLen <= dm.limit()) {
                byte[] nb = new byte[nameLen];
                dm.position(dOff + 24);
                dm.get(nb);
                String name = new String(nb, StandardCharsets.UTF_8);
                String sub = prefix.isEmpty() ? name : prefix + "/" + name;
                walkDir(dm, fm, dOff, sub, depth + 1);
            }
            dOff = sibling;
        }
    }

    Lookup asLookup() {
        return new Lookup() {
            @Override public boolean exists(String rel) { return files.containsKey(rel); }
            @Override public byte[] read(String rel) throws IOException { return RomFsReader.this.read(rel); }
            @Override public List<String> listFiles(String relPrefix) {
                List<String> out = new ArrayList<>();
                for (String k : files.keySet()) {
                    if (k.startsWith(relPrefix)) out.add(k);
                }
                return out;
            }
        };
    }

    synchronized boolean exists(String rel) {
        return files.containsKey(rel);
    }

    synchronized byte[] read(String rel) throws IOException {
        long[] span = files.get(rel);
        if (span == null) throw new FileNotFoundException("Not in game.romfs: " + rel);
        if (span[1] < 0 || span[1] > MAX_FILE) throw new IOException("RomFS file exceeds limit: " + rel);
        byte[] buf = new byte[(int) span[1]];
        raf.seek(dataOffset + span[0]);
        raf.readFully(buf);
        return buf;
    }

    static Lookup fromDirectory(Path root) {
        return new Lookup() {
            @Override public boolean exists(String rel) {
                return Files.isRegularFile(root.resolve(rel), LinkOption.NOFOLLOW_LINKS);
            }
            @Override public byte[] read(String rel) throws IOException {
                Path p = root.resolve(rel);
                if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) throw new FileNotFoundException(rel);
                if (Files.size(p) > MAX_FILE) throw new IOException("File exceeds limit: " + rel);
                return Files.readAllBytes(p);
            }
            @Override public List<String> listFiles(String relPrefix) {
                List<String> out = new ArrayList<>();
                try (var s = Files.walk(root)) {
                    s.filter(Files::isRegularFile).forEach(p -> {
                        String rel = root.relativize(p).toString().replace('\\', '/');
                        if (rel.startsWith(relPrefix)) out.add(rel);
                    });
                } catch (IOException ignored) {}
                Collections.sort(out);
                return out;
            }
        };
    }

    @Override
    public synchronized void close() throws IOException {
        raf.close();
    }
}
