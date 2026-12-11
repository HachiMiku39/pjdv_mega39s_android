package org.pjdv.android;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;

/** A seekable read-only RomFS projected from a player's extracted files. Only
 * directory metadata is materialized. Wire layout: switchbrew/switch-tools src/romfs.c. */
public final class ExtractedRomFs {
    public interface Source {
        List<Entry> children(String directory) throws IOException;
        void read(String file, long size, long offset, byte[] output, int start, int length) throws IOException;
    }
    public static final class Entry {
        final String id, name;
        final boolean directory;
        final long size;
        public Entry(String id, String name, boolean directory, long size) {
            this.id = id; this.name = name; this.directory = directory; this.size = size;
        }
    }
    private static final class Node {
        final Entry entry;
        final byte[] name;
        final int parent, offset;
        int sibling = -1, childDir = -1, childFile = -1;
        long imageOffset;
        Node(Entry entry, int parent, int offset) {
            this.entry = entry; this.parent = parent; this.offset = offset;
            this.name = entry.name.getBytes(StandardCharsets.UTF_8);
        }
    }
    private static final int MAX_ENTRIES = 65_536, MAX_META = 16 << 20;
    private static final long MAX_VOLUME = 1L << 40;
    private static final int DATA = 0x200;
    private final Source source;
    private final List<Node> dirs = new ArrayList<>(), files = new ArrayList<>();
    private final TreeMap<Long,Node> payloads = new TreeMap<>();
    private final byte[] header = new byte[80];
    private byte[] tables;
    private long tableStart, totalSize;
    private int directoryBytes = 24, fileBytes;

    public ExtractedRomFs(Source source, String root) throws IOException {
        this.source = source;
        dirs.add(new Node(new Entry(root,"",true,0),0,0));
        Set<String> seen = new HashSet<>();
        seen.add(root);
        enumerate(dirs.get(0), seen, 0);
        if (files.isEmpty()) throw new IOException("Empty game resource tree");
        buildTables();
    }
    private static boolean resourceDirectory(String name) {
        switch (name) {
            case "rom": case "shader": case "rom_switch": case "rom_ps4": case "rom_ps4_dlc":
            case "rom_ps4_patch": case "rom_switch_dlc": case "rom_switch_cn": case "rom_switch_tw":
            case "rom_switch_kr": return true;
            default: return false;
        }
    }
    private void enumerate(Node dir, Set<String> seen, int depth) throws IOException {
        if (depth > 32) throw new IOException("Game directory too deep");
        List<Entry> children = new ArrayList<>(source.children(dir.entry.id));
        if (children.size() > MAX_ENTRIES) throw new IOException("Directory too large");
        for (Entry entry : children)
            if (entry == null || entry.name == null || entry.id == null) throw new IOException("Invalid document");
        children.sort(Comparator.comparing(e -> e.name));
        Node lastDir = null, lastFile = null;
        String previous = null;
        for (Entry e : children) {
            // Exclude host import manifests, ExeFS, saves and unrelated root files.
            if (depth == 0 && (!e.directory || !resourceDirectory(e.name))) continue;
            if (e.name.startsWith(".")) continue;
            if (e.name.isEmpty() || e.name.indexOf('/') >= 0 || e.name.indexOf('\\') >= 0 ||
                e.name.indexOf(0) >= 0 || e.name.equals(previous) || !seen.add(e.id))
                throw new IOException("Invalid or ambiguous game document");
            previous = e.name;
            Node n = new Node(e,dir.offset,e.directory ? directoryBytes : fileBytes);
            if (seen.size() > MAX_ENTRIES || n.name.length > 255) throw new IOException("Game metadata limit");
            int nameBytes = (n.name.length + 3) & ~3;
            if (e.directory) {
                directoryBytes += 24 + nameBytes;
                if (lastDir == null) dir.childDir = n.offset; else lastDir.sibling = n.offset;
                lastDir = n;
                dirs.add(n);
                enumerate(n,seen,depth + 1);
            } else {
                if (e.size < 0 || e.size > MAX_VOLUME) throw new IOException("File size unavailable");
                fileBytes += 32 + nameBytes;
                if (lastFile == null) dir.childFile = n.offset; else lastFile.sibling = n.offset;
                lastFile = n;
                files.add(n);
            }
            if (directoryBytes + fileBytes > MAX_META) throw new IOException("Game metadata too large");
        }
    }
    private static int bucketCount(int n) {
        if (n < 3) return 3;
        if (n < 19) return n | 1;
        while (n%2==0 || n%3==0 || n%5==0 || n%7==0 || n%11==0 || n%13==0 || n%17==0) ++n;
        return n;
    }
    private static int hash(int parent, byte[] name, int buckets) {
        int h = parent ^ 123456789;
        for (byte b : name) h = Integer.rotateRight(h,5) ^ (b & 255);
        return Integer.remainderUnsigned(h,buckets);
    }
    private static ByteBuffer little(byte[] bytes) { return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN); }
    private void buildTables() throws IOException {
        long dataEnd = DATA;
        for (Node f : files) {
            dataEnd = (dataEnd + 15) & ~15L;
            f.imageOffset = dataEnd;
            if (f.entry.size > MAX_VOLUME - dataEnd) throw new IOException("Game volume size limit");
            if (f.entry.size > 0) payloads.put(dataEnd,f);
            dataEnd += f.entry.size;
        }
        tableStart = (dataEnd + 3) & ~3L;
        int dhSize = 4 * bucketCount(dirs.size()), fhSize = 4 * bucketCount(files.size());
        int fh = dhSize + directoryBytes, ft = fh + fhSize;
        tables = new byte[ft + fileBytes];
        totalSize = tableStart + tables.length;
        ByteBuffer h = little(header);
        for (long v : new long[]{80,tableStart,dhSize,tableStart+dhSize,directoryBytes,
                tableStart+fh,fhSize,tableStart+ft,fileBytes,DATA}) h.putLong(v);
        Arrays.fill(tables,0,dhSize,(byte)-1);
        Arrays.fill(tables,fh,ft,(byte)-1);
        ByteBuffer t = little(tables);
        for (Node d : dirs) {
            int slot = 4 * hash(d.parent,d.name,dhSize/4);
            t.position(dhSize + d.offset);
            t.putInt(d.parent).putInt(d.sibling).putInt(d.childDir).putInt(d.childFile);
            t.putInt(t.getInt(slot)).putInt(d.name.length).put(d.name);
            t.putInt(slot,d.offset);
        }
        for (Node f : files) {
            int slot = fh + 4 * hash(f.parent,f.name,fhSize/4);
            t.position(ft + f.offset);
            t.putInt(f.parent).putInt(f.sibling).putLong(f.imageOffset - DATA).putLong(f.entry.size);
            t.putInt(t.getInt(slot)).putInt(f.name.length).put(f.name);
            t.putInt(slot,f.offset);
        }
    }
    public long size() { return totalSize; }

    public void read(long offset, byte[] out, int index, int length) throws IOException {
        if (offset < 0 || offset > totalSize || length < 0 || length > totalSize-offset ||
            index < 0 || index > out.length || length > out.length-index) throw new IOException("RomFS read out of range");
        while (length > 0) {
            int count;
            if (offset < header.length) {
                count = (int)Math.min(length,header.length-offset);
                System.arraycopy(header,(int)offset,out,index,count);
            } else if (offset >= tableStart) {
                count = length;
                System.arraycopy(tables,(int)(offset-tableStart),out,index,count);
            } else {
                java.util.Map.Entry<Long,Node> floor = payloads.floorEntry(offset);
                Node n = floor == null ? null : floor.getValue();
                if (n != null && offset-n.imageOffset < n.entry.size) {
                    long inside = offset-n.imageOffset;
                    count = (int)Math.min(length,n.entry.size-inside);
                    source.read(n.entry.id,n.entry.size,inside,out,index,count);
                } else {
                    Long next = payloads.higherKey(offset);
                    count = (int)Math.min(length,(next != null ? next : tableStart)-offset);
                    Arrays.fill(out,index,index+count,(byte)0);
                }
            }
            offset += count; index += count; length -= count;
        }
    }
}
