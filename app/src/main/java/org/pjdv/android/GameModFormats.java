package org.pjdv.android;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/**
 * Bounded codecs for classic Switch/FT binary registries and text property tables.
 * Faithful Java port of Apple ModFormats.swift.
 */
final class GameModFormats {
    static final int FILE_LIMIT = GameModFarc.FILE_LIMIT;
    private static final int MAX_ROWS = 65_536;
    private static final int MAX_MEMBERS = 1_000_000;

    private GameModFormats() {}

    static IOException conflict(String detail) {
        return new GameModAnalysis.Problem(GameModAnalysis.Kind.CONFLICT, "Conflict: " + detail);
    }

    static IOException invalid(String detail) {
        return conflict("invalid or unsupported resource / " + detail);
    }

    static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(data);
            char[] hex = new char[d.length * 2];
            char[] digits = "0123456789abcdef".toCharArray();
            for (int i = 0; i < d.length; i++) {
                hex[i * 2] = digits[(d[i] >>> 4) & 15];
                hex[i * 2 + 1] = digits[d[i] & 15];
            }
            return new String(hex);
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    static String sha256Hex(String text) {
        return sha256Hex(text.getBytes(StandardCharsets.UTF_8));
    }

    private static void span(byte[] b, int at, int len) throws IOException {
        if (at < 0 || len < 0 || at > b.length || len > b.length - at) throw invalid("out of bounds span");
    }

    static int u32(byte[] b, int at) throws IOException {
        span(b, at, 4);
        long v = (b[at] & 0xffL) | ((b[at + 1] & 0xffL) << 8)
                | ((b[at + 2] & 0xffL) << 16) | ((b[at + 3] & 0xffL) << 24);
        if (v > Integer.MAX_VALUE) throw invalid("u32 overflow");
        return (int) v;
    }

    static int u32Raw(byte[] b, int at) throws IOException {
        span(b, at, 4);
        return (b[at] & 0xff) | ((b[at + 1] & 0xff) << 8)
                | ((b[at + 2] & 0xff) << 16) | ((b[at + 3] & 0xff) << 24);
    }

    static int u16(byte[] b, int at) throws IOException {
        span(b, at, 2);
        return (b[at] & 0xff) | ((b[at + 1] & 0xff) << 8);
    }

    static void put32(byte[] b, int at, int v) {
        b[at] = (byte) v;
        b[at + 1] = (byte) (v >>> 8);
        b[at + 2] = (byte) (v >>> 16);
        b[at + 3] = (byte) (v >>> 24);
    }

    static void put16(byte[] b, int at, int v) {
        b[at] = (byte) v;
        b[at + 1] = (byte) (v >>> 8);
    }

    private static String cstr(byte[] b, int at) throws IOException {
        if (at == 0) return "";
        if (at < 0 || at >= b.length) throw invalid("string offset");
        int endLimit = Math.min(b.length, at + (1 << 20));
        int end = -1;
        for (int i = at; i < endLimit; i++) {
            if (b[i] == 0) { end = i; break; }
        }
        if (end < 0) throw invalid("unterminated string");
        return new String(b, at, end - at, StandardCharsets.UTF_8);
    }

    static final class Writer {
        private final ByteArrayOutputStream tail = new ByteArrayOutputStream();
        private final byte[] head;
        private final Map<String, Integer> pool = new HashMap<>();

        Writer(int fixedSize) throws IOException {
            if (fixedSize < 0 || fixedSize > FILE_LIMIT) throw invalid("writer size limit");
            head = new byte[fixedSize];
        }

        int text(String s) throws IOException {
            if (s.isEmpty()) return 0;
            Integer existing = pool.get(s);
            if (existing != null) return existing;
            byte[] utf8 = s.getBytes(StandardCharsets.UTF_8);
            if (utf8.length > (1 << 20) || head.length + tail.size() + utf8.length + 1 > FILE_LIMIT)
                throw invalid("string pool limit");
            int pos = head.length + tail.size();
            tail.write(utf8);
            tail.write(0);
            pool.put(s, pos);
            return pos;
        }

        void put(int at, int... values) {
            for (int i = 0; i < values.length; i++) put32(head, at + i * 4, values[i]);
        }

        void putU16(int at, int v) {
            put16(head, at, v);
        }

        byte[] build() {
            byte[] extra = tail.toByteArray();
            byte[] out = new byte[head.length + extra.length];
            System.arraycopy(head, 0, out, 0, head.length);
            System.arraycopy(extra, 0, out, head.length, extra.length);
            return out;
        }
    }

    // ---- Named / ObjectSet / Texture ----

    static final class Named {
        int id;
        String name;
        Named(int id, String name) { this.id = id; this.name = name; }
        @Override public boolean equals(Object o) {
            if (!(o instanceof Named)) return false;
            Named n = (Named) o;
            return id == n.id && name.equals(n.name);
        }
        @Override public int hashCode() { return Objects.hash(id, name); }
    }

    static final class ObjectSet {
        int id;
        String name, file, texture, archive;
        final List<Named> objects;
        ObjectSet(int id, String name, String file, String texture, String archive, List<Named> objects) {
            this.id = id;
            this.name = name;
            this.file = file;
            this.texture = texture;
            this.archive = archive;
            this.objects = new ArrayList<>(objects);
        }
        ObjectSet copy() {
            List<Named> objs = new ArrayList<>(objects.size());
            for (Named n : objects) objs.add(new Named(n.id, n.name));
            return new ObjectSet(id, name, file, texture, archive, objs);
        }
        boolean structurallyEqual(ObjectSet o) {
            return id == o.id && name.equals(o.name) && file.equals(o.file)
                    && texture.equals(o.texture) && archive.equals(o.archive)
                    && objects.equals(o.objects);
        }
    }

    static List<ObjectSet> readObjects(byte[] b) throws IOException {
        int n = u32(b, 0), o = u32(b, 8), m = u32(b, 12), mo = u32(b, 16);
        if (n < 0 || n >= MAX_ROWS || m < 0 || m > MAX_MEMBERS) throw invalid("obj_db limits");
        span(b, o, n * 36);
        span(b, mo, m * 8);
        List<ObjectSet> rows = new ArrayList<>(n);
        Map<Integer, ObjectSet> byId = new HashMap<>(n * 2);
        for (int i = 0; i < n; i++) {
            int q = o + i * 36;
            int id = u32(b, q + 4);
            if (byId.containsKey(id)) throw invalid("duplicate obj_db set id");
            ObjectSet row = new ObjectSet(id, cstr(b, u32(b, q)), cstr(b, u32(b, q + 8)),
                    cstr(b, u32(b, q + 12)), cstr(b, u32(b, q + 16)), Collections.emptyList());
            rows.add(row);
            byId.put(id, row);
        }
        for (int i = 0; i < m; i++) {
            int q = mo + i * 8;
            int sid = u16(b, q + 2);
            ObjectSet set = byId.get(sid);
            if (set == null) throw invalid("orphan obj_db entry");
            set.objects.add(new Named(u16(b, q), cstr(b, u32(b, q + 4))));
        }
        return rows;
    }

    static byte[] writeObjects(List<ObjectSet> rows) throws IOException {
        if (rows.size() >= MAX_ROWS) throw invalid("too many obj_db sets");
        int mo = (32 + rows.size() * 36 + 15) & ~15;
        int m = 0, maxId = 0;
        for (ObjectSet s : rows) {
            if (s.id < 0 || s.id >= MAX_ROWS) throw invalid("obj_db id range");
            maxId = Math.max(maxId, s.id);
            m += s.objects.size();
        }
        Writer w = new Writer(mo + m * 8);
        w.put(0, rows.size(), maxId, 32, m, mo);
        int j = 0;
        for (int i = 0; i < rows.size(); i++) {
            ObjectSet s = rows.get(i);
            w.put(32 + i * 36, w.text(s.name), s.id, w.text(s.file), w.text(s.texture), w.text(s.archive), 0, 0, 0, 0);
            for (Named v : s.objects) {
                w.putU16(mo + j * 8, v.id);
                w.putU16(mo + j * 8 + 2, s.id);
                w.put(mo + j * 8 + 4, w.text(v.name));
                j++;
            }
        }
        return w.build();
    }

    static List<Named> readTextures(byte[] b) throws IOException {
        int n = u32(b, 0), o = u32(b, 4);
        if (n < 0 || n > MAX_MEMBERS) throw invalid("tex_db limits");
        span(b, o, n * 8);
        List<Named> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            out.add(new Named(u32(b, o + i * 8), cstr(b, u32(b, o + i * 8 + 4))));
        }
        return out;
    }

    static byte[] writeTextures(List<Named> rows) throws IOException {
        Writer w = new Writer(16 + rows.size() * 8);
        w.put(0, rows.size(), 16);
        for (int i = 0; i < rows.size(); i++) {
            Named v = rows.get(i);
            w.put(16 + i * 8, v.id, w.text(v.name));
        }
        return w.build();
    }

    // ---- Sprite DB (spr_db.bin) ----

    static final class Sprite {
        int id;
        String name;
        int index;
        boolean texture;
        Sprite(int id, String name, int index, boolean texture) {
            this.id = id;
            this.name = name;
            this.index = index;
            this.texture = texture;
        }
        Sprite copy() { return new Sprite(id, name, index, texture); }
        @Override public boolean equals(Object o) {
            if (!(o instanceof Sprite)) return false;
            Sprite s = (Sprite) o;
            return id == s.id && index == s.index && texture == s.texture && name.equals(s.name);
        }
        @Override public int hashCode() { return Objects.hash(id, name, index, texture); }
    }

    static final class SpriteSet {
        int id;
        String name, file;
        final List<Sprite> members;
        SpriteSet(int id, String name, String file, List<Sprite> members) {
            this.id = id;
            this.name = name;
            this.file = file;
            this.members = new ArrayList<>(members);
        }
        SpriteSet copy() {
            List<Sprite> copy = new ArrayList<>(members.size());
            for (Sprite s : members) copy.add(s.copy());
            return new SpriteSet(id, name, file, copy);
        }
        @Override public boolean equals(Object o) {
            if (!(o instanceof SpriteSet)) return false;
            SpriteSet s = (SpriteSet) o;
            return id == s.id && name.equals(s.name) && file.equals(s.file) && members.equals(s.members);
        }
        @Override public int hashCode() { return Objects.hash(id, name, file, members); }
    }

    private static final int SPRITE_SET_MASK = 0xfff;

    static List<SpriteSet> readSprites(byte[] b) throws IOException {
        int n = u32(b, 0), so = u32(b, 4), m = u32(b, 8), mo = u32(b, 12);
        if (n < 0 || n > SPRITE_SET_MASK + 1 || m < 0 || m > MAX_MEMBERS) throw invalid("spr_db limits");
        span(b, so, n * 16);
        span(b, mo, m * 12);
        List<SpriteSet> rows = new ArrayList<>(n);
        Set<String> names = new HashSet<>(n * 2);
        Set<Integer> ids = new HashSet<>(n * 2);
        for (int i = 0; i < n; i++) {
            int q = so + i * 16;
            if (u32(b, q + 12) != i) throw invalid("spr_db set index");
            int id = u32Raw(b, q);
            String name = cstr(b, u32(b, q + 4));
            if (!ids.add(id) || !names.add(name)) throw invalid("duplicate spr_db set");
            rows.add(new SpriteSet(id, name, cstr(b, u32(b, q + 8)), Collections.emptyList()));
        }
        for (int i = 0; i < m; i++) {
            int q = mo + i * 12;
            int info = u32(b, q + 8);
            int s = (info >>> 16) & SPRITE_SET_MASK;
            if (s >= n) throw invalid("spr_db member set index");
            rows.get(s).members.add(new Sprite(u32Raw(b, q), cstr(b, u32(b, q + 4)), info & 0xffff, (info & 0x10000000) != 0));
        }
        return rows;
    }

    static byte[] writeSprites(List<SpriteSet> rows) throws IOException {
        if (rows.size() > SPRITE_SET_MASK + 1) throw invalid("too many spr_db sets");
        int mo = 16 + rows.size() * 16;
        int m = 0;
        for (SpriteSet s : rows) m += s.members.size();
        Writer w = new Writer(mo + m * 12);
        w.put(0, rows.size(), 16, m, mo);
        int j = 0;
        for (int i = 0; i < rows.size(); i++) {
            SpriteSet s = rows.get(i);
            w.put(16 + i * 16, s.id, w.text(s.name), w.text(s.file), i);
            for (Sprite v : s.members) {
                if (v.index < 0 || v.index > 0xffff) throw invalid("sprite member index");
                w.put(mo + j * 12, v.id, w.text(v.name), (i << 16) | v.index | (v.texture ? 0x10000000 : 0));
                j++;
            }
        }
        return w.build();
    }

    // ---- SpritePayload (spr_sel_pvtmb.bin, portrait .bin) ----

    static final class SpritePayload {
        final List<byte[]> textures = new ArrayList<>();
        final List<String> textureNames = new ArrayList<>();
        final List<byte[]> sprites = new ArrayList<>();
        final List<String> names = new ArrayList<>();
        final List<byte[]> modes = new ArrayList<>();

        SpritePayload(byte[] b) throws IOException {
            if (u32(b, 0) != 0) throw invalid("unsupported SPR flags");
            int tx = u32(b, 4), nt = u32(b, 8), ns = u32(b, 12);
            int so = u32(b, 16), tn = u32(b, 20), sn = u32(b, 24), mo = u32(b, 28);
            if (nt < 1 || nt > 255 || ns < 0 || ns >= MAX_ROWS) throw invalid("SPR payload limits");
            span(b, so, ns * 40);
            span(b, tn, nt * 4);
            span(b, sn, ns * 4);
            span(b, mo, ns * 8);
            if (u32(b, tx) != 0x03505854 || u32(b, tx + 4) != nt) throw invalid("invalid TXP header");
            int[] starts = new int[nt];
            for (int i = 0; i < nt; i++) starts[i] = tx + u32(b, tx + 12 + i * 4);
            int end = b.length;
            for (int cand : new int[]{so, tn, sn, mo}) if (cand > tx && cand < end) end = cand;
            for (int i = 0; i < nt; i++) {
                if (i == 0 && starts[i] < tx + 12 + nt * 4) throw invalid("TXP offset overlap");
                if (i > 0 && starts[i] <= starts[i - 1]) throw invalid("TXP offsets unsorted");
            }
            if (starts[nt - 1] >= end) throw invalid("TXP offset past end");
            for (int i = 0; i < nt; i++) {
                int s = starts[i], e = (i + 1 < nt) ? starts[i + 1] : end;
                span(b, s, e - s);
                textures.add(Arrays.copyOfRange(b, s, e));
                textureNames.add(cstr(b, u32(b, tn + i * 4)));
            }
            Set<String> seenNames = new HashSet<>(ns * 2);
            for (int i = 0; i < ns; i++) {
                byte[] row = Arrays.copyOfRange(b, so + i * 40, so + (i + 1) * 40);
                if (u32(row, 0) >= nt) throw invalid("sprite texture index");
                String nm = cstr(b, u32(b, sn + i * 4));
                if (!seenNames.add(nm)) throw invalid("duplicate sprite name in payload");
                sprites.add(row);
                names.add(nm);
                modes.add(Arrays.copyOfRange(b, mo + i * 8, mo + (i + 1) * 8));
            }
        }

        int add(SpritePayload source, int index, String name, String texturePrefix) throws IOException {
            return add(source, index, name, texturePrefix, null);
        }

        int add(SpritePayload source, int index, String name, String texturePrefix, byte[] displayLike) throws IOException {
            if (index < 0 || index >= source.sprites.size() || names.contains(name))
                throw invalid("invalid sprite append");
            byte[] row = source.sprites.get(index).clone();
            int texIdx = u32(row, 0);
            if (texIdx < 0 || texIdx >= source.textures.size() || textures.size() >= 255)
                throw invalid("sprite texture atlas full");
            byte[] srcTex = source.textures.get(texIdx);
            int dstTexIdx = textures.size();
            put32(row, 0, dstTexIdx);
            textures.add(srcTex);
            textureNames.add(texturePrefix + texIdx);
            if (displayLike != null) {
                span(displayLike, 0, 40);
                float width = Float.intBitsToFloat(u32Raw(displayLike, 32));
                float height = Float.intBitsToFloat(u32Raw(displayLike, 36));
                float srcWidth = Float.intBitsToFloat(u32Raw(row, 32));
                float srcHeight = Float.intBitsToFloat(u32Raw(row, 36));
                if (!Float.isFinite(width) || !Float.isFinite(height)
                        || !Float.isFinite(srcWidth) || !Float.isFinite(srcHeight)
                        || width <= 0 || height <= 0 || srcWidth <= 0 || srcHeight <= 0) {
                    throw invalid("invalid thumbnail dimensions");
                }
                if (Math.rint(width) != width || Math.rint(height) != height || width > 512 || height > 512) {
                    throw invalid("thumbnail dimensions out of limit");
                }
                int templateTexture = u32(displayLike, 0);
                if (templateTexture < 0 || templateTexture >= dstTexIdx) {
                    throw invalid("invalid thumbnail template texture");
                }
                // Materialize a small bottom-up RGBA8 texture masked to the native slanted card
                // so both UV and pixel-rectangle sampling paths show the song jacket cleanly.
                textures.set(dstTexIdx, framedThumbnail(srcTex, row, textures.get(templateTexture), displayLike,
                        (int) width, (int) height));
                put32(row, 8, Float.floatToRawIntBits(0f));
                put32(row, 12, Float.floatToRawIntBits(0f));
                put32(row, 16, Float.floatToRawIntBits(1f));
                put32(row, 20, Float.floatToRawIntBits(1f));
                put32(row, 24, Float.floatToRawIntBits(0f));
                put32(row, 28, Float.floatToRawIntBits(0f));
                put32(row, 32, Float.floatToRawIntBits(width));
                put32(row, 36, Float.floatToRawIntBits(height));
            }
            int pos = sprites.size();
            sprites.add(row);
            names.add(name);
            modes.add(source.modes.get(index));
            return pos;
        }

        private static int[] decodeTxpPixel(byte[] tex, int at, int tw, int th, int format, int blockBytes, int px, int py) throws IOException {
            int cx = Math.max(0, Math.min(tw - 1, px));
            int cy = Math.max(0, Math.min(th - 1, py));
            if (format <= 2) {
                int p = at + (cy * tw + cx) * blockBytes;
                return new int[]{tex[p] & 0xFF, tex[p + 1] & 0xFF, tex[p + 2] & 0xFF, format == 2 ? (tex[p + 3] & 0xFF) : 255};
            }
            int bw = (tw + 3) / 4;
            int p = at + ((cy / 4) * bw + (cx / 4)) * blockBytes;
            int ci = (cy % 4) * 4 + (cx % 4);
            int c = p + (blockBytes == 16 ? 8 : 0);
            int c0 = u16(tex, c), c1 = u16(tex, c + 2);
            int[] a = bcRgb(c0), b = bcRgb(c1);
            int[][] colors = new int[4][];
            colors[0] = a;
            colors[1] = b;
            if (c0 > c1 || blockBytes == 16) {
                colors[2] = new int[]{(2 * a[0] + b[0]) / 3, (2 * a[1] + b[1]) / 3, (2 * a[2] + b[2]) / 3, 255};
                colors[3] = new int[]{(a[0] + 2 * b[0]) / 3, (a[1] + 2 * b[1]) / 3, (a[2] + 2 * b[2]) / 3, 255};
            } else {
                colors[2] = new int[]{(a[0] + b[0]) / 2, (a[1] + b[1]) / 2, (a[2] + b[2]) / 2, 255};
                colors[3] = new int[]{0, 0, 0, format == 7 ? 0 : 255};
            }
            int idxBits = u32Raw(tex, c + 4);
            int[] src = colors[(idxBits >>> (ci * 2)) & 3];
            int[] rgba = new int[]{src[0], src[1], src[2], src[3]};
            if (format == 8) {
                rgba[3] = (((tex[p + ci / 2] & 0xFF) >>> ((ci % 2) * 4)) & 15) * 17;
            } else if (format == 9) {
                int a0 = tex[p] & 0xFF, a1 = tex[p + 1] & 0xFF;
                int[] alpha = new int[8];
                alpha[0] = a0;
                alpha[1] = a1;
                if (a0 > a1) {
                    for (int i = 1; i <= 6; i++) alpha[i + 1] = ((7 - i) * a0 + i * a1) / 7;
                } else {
                    for (int i = 1; i <= 4; i++) alpha[i + 1] = ((5 - i) * a0 + i * a1) / 5;
                    alpha[6] = 0;
                    alpha[7] = 255;
                }
                long bits = 0;
                for (int i = 0; i < 6; i++) bits |= ((long) (tex[p + 2 + i] & 0xFF)) << (i * 8);
                rgba[3] = alpha[(int) ((bits >>> (ci * 3)) & 7L)];
            }
            return rgba;
        }

        private static int[] bcRgb(int v) {
            int r = (v >>> 11) & 31, g = (v >>> 5) & 63, b = v & 31;
            return new int[]{(r << 3) | (r >>> 2), (g << 2) | (g >>> 4), (b << 3) | (b >>> 2), 255};
        }

        static byte[] thumbnail(byte[] texture, byte[] sprite, int width, int height) throws IOException {
            if (width < 1 || width > 512 || height < 1 || height > 512 || u32(texture, 0) != 0x04505854) {
                throw invalid("unsupported thumbnail TXP4");
            }
            int count = u32(texture, 4);
            if (count < 1 || count > 16) throw invalid("thumbnail mip count");
            span(texture, 12, count * 4);
            int start = u32(texture, 12);
            if (start < 12 + count * 4 || u32(texture, start) != 0x02505854) throw invalid("invalid thumbnail TXP2");
            int tw = u32(texture, start + 4), th = u32(texture, start + 8);
            int format = u32(texture, start + 12), bytes = u32(texture, start + 20), at = start + 24;
            if (tw < 1 || tw > 8192 || th < 1 || th > 8192) throw invalid("thumbnail texture limits");
            int blockBytes;
            switch (format) {
                case 1: blockBytes = 3; break;
                case 2: blockBytes = 4; break;
                case 6:
                case 7: blockBytes = 8; break;
                case 8:
                case 9: blockBytes = 16; break;
                default: throw invalid("unsupported thumbnail TXP format: " + format);
            }
            int expected = format <= 2 ? tw * th * blockBytes : ((tw + 3) / 4) * ((th + 3) / 4) * blockBytes;
            if (bytes != expected) throw invalid("thumbnail TXP byte count mismatch");
            span(texture, at, bytes);
            double x = Float.intBitsToFloat(u32Raw(sprite, 24));
            double y = Float.intBitsToFloat(u32Raw(sprite, 28));
            double w = Float.intBitsToFloat(u32Raw(sprite, 32));
            double h = Float.intBitsToFloat(u32Raw(sprite, 36));
            if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(w) || !Double.isFinite(h)
                    || x < 0 || y < 0 || w <= 0 || h <= 0 || x + w > tw || y + h > th) {
                throw invalid("invalid thumbnail sprite rect");
            }
            double aspect = (double) width / (double) height;
            if (w / h < aspect) {
                double nh = w / aspect;
                y += (h - nh) / 2.0;
                h = nh;
            } else {
                double nw = h * aspect;
                x += (w - nw) / 2.0;
                w = nw;
            }
            // Classic SPR coordinates use top-down Y while TXP texture storage is bottom-up.
            y = th - y - h;
            int rgbaLen = width * height * 4;
            byte[] out = new byte[40 + rgbaLen];
            put32(out, 0, 0x04505854);
            put32(out, 4, 1);
            put32(out, 8, 0x01010101);
            put32(out, 12, 16);
            put32(out, 16, 0x02505854);
            put32(out, 20, width);
            put32(out, 24, height);
            put32(out, 28, 2);
            put32(out, 32, 0);
            put32(out, 36, rgbaLen);
            for (int dy = 0; dy < height; dy++) {
                double sy = y + (dy + 0.5) * h / height - 0.5;
                int iy = (int) Math.floor(sy);
                double fy = sy - iy;
                for (int dx = 0; dx < width; dx++) {
                    double sx = x + (dx + 0.5) * w / width - 0.5;
                    int ix = (int) Math.floor(sx);
                    double fx = sx - ix;
                    int[] p00 = decodeTxpPixel(texture, at, tw, th, format, blockBytes, ix, iy);
                    int[] p10 = decodeTxpPixel(texture, at, tw, th, format, blockBytes, ix + 1, iy);
                    int[] p01 = decodeTxpPixel(texture, at, tw, th, format, blockBytes, ix, iy + 1);
                    int[] p11 = decodeTxpPixel(texture, at, tw, th, format, blockBytes, ix + 1, iy + 1);
                    int dst = 40 + (dy * width + dx) * 4;
                    for (int ch = 0; ch < 4; ch++) {
                        double top = p00[ch] * (1.0 - fx) + p10[ch] * fx;
                        double bot = p01[ch] * (1.0 - fx) + p11[ch] * fx;
                        int val = (int) Math.round(top * (1.0 - fy) + bot * fy);
                        out[dst + ch] = (byte) Math.max(0, Math.min(255, val));
                    }
                }
            }
            return out;
        }

        static byte[] framedThumbnail(byte[] texture, byte[] sprite, byte[] layoutTexture, byte[] layoutSprite,
                                      int width, int height) throws IOException {
            byte[] mask = thumbnail(layoutTexture, layoutSprite, width, height);
            int[] lefts = new int[height];
            int[] rights = new int[height];
            int minX = width, maxX = -1, minY = height, maxY = -1;
            for (int y = 0; y < height; y++) {
                int left = width, right = -1;
                for (int x = 0; x < width; x++) {
                    if ((mask[40 + (y * width + x) * 4 + 3] & 0xFF) > 0) {
                        if (x < left) left = x;
                        if (x > right) right = x;
                    }
                }
                lefts[y] = left;
                rights[y] = right;
                if (right >= left) {
                    if (left < minX) minX = left;
                    if (right > maxX) maxX = right;
                    if (y < minY) minY = y;
                    if (y > maxY) maxY = y;
                }
            }
            if (maxX < minX || maxY < minY) throw invalid("empty thumbnail layout mask");
            int cw = maxX - minX + 1, ch = maxY - minY + 1;
            byte[] content = thumbnail(texture, sprite, cw, ch);
            byte[] out = new byte[mask.length];
            System.arraycopy(mask, 0, out, 0, 40);
            for (int y = minY; y <= maxY; y++) {
                int left = lefts[y], right = rights[y];
                if (right < left) continue;
                int spanW = right - left + 1;
                for (int x = left; x <= right; x++) {
                    double sx = (x - left + 0.5) * cw / spanW - 0.5;
                    int ix = (int) Math.floor(sx);
                    double frac = sx - ix;
                    int x0 = Math.max(0, Math.min(cw - 1, ix));
                    int x1 = Math.max(0, Math.min(cw - 1, ix + 1));
                    int a = 40 + ((y - minY) * cw + x0) * 4;
                    int b = 40 + ((y - minY) * cw + x1) * 4;
                    int d = 40 + (y * width + x) * 4;
                    for (int k = 0; k < 4; k++) {
                        out[d + k] = (byte) Math.round((content[a + k] & 0xFF) * (1.0 - frac) + (content[b + k] & 0xFF) * frac);
                    }
                    out[d + 3] = (byte) (((out[d + 3] & 0xFF) * (mask[d + 3] & 0xFF)) / 255);
                }
            }
            return out;
        }

        byte[] encode() throws IOException {
            int nt = textures.size(), ns = sprites.size();
            if (nt != textureNames.size() || ns != names.size() || ns != modes.size()
                    || nt >= 256 || ns >= MAX_ROWS) throw invalid("SPR encode limits");
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            b.write(new byte[32]);
            int so = appendAligned(b, concat(sprites, 40), 16);
            int mo = appendAligned(b, concat(modes, 8), 16);
            int tn = appendLabels(b, textureNames);
            int sn = appendLabels(b, names);
            byte[] txHead = new byte[12 + nt * 4];
            put32(txHead, 0, 0x03505854);
            put32(txHead, 4, nt);
            put32(txHead, 8, nt | 0x01010100);
            int tx = appendAligned(b, txHead, 16);
            int[] texRel = new int[nt];
            for (int i = 0; i < nt; i++) {
                int p = appendAligned(b, textures.get(i), 4);
                texRel[i] = p - tx;
            }
            byte[] out = b.toByteArray();
            for (int i = 0; i < nt; i++) put32(out, tx + 12 + i * 4, texRel[i]);
            put32(out, 0, 0);
            put32(out, 4, tx);
            put32(out, 8, nt);
            put32(out, 12, ns);
            put32(out, 16, so);
            put32(out, 20, tn);
            put32(out, 24, sn);
            put32(out, 28, mo);
            return out;
        }

        private static byte[] concat(List<byte[]> list, int elemSize) throws IOException {
            long total = (long) list.size() * elemSize;
            if (total > FILE_LIMIT) throw invalid("SPR buffer limit");
            byte[] out = new byte[(int) total];
            for (int i = 0; i < list.size(); i++) System.arraycopy(list.get(i), 0, out, i * elemSize, elemSize);
            return out;
        }

        private static int appendAligned(ByteArrayOutputStream b, byte[] raw, int align) throws IOException {
            int pad = (-b.size()) & (align - 1);
            if ((long) b.size() + pad + raw.length > FILE_LIMIT) throw invalid("SPR output limit");
            for (int i = 0; i < pad; i++) b.write(0);
            int at = b.size();
            b.write(raw);
            return at;
        }

        private static int appendLabels(ByteArrayOutputStream b, List<String> labels) throws IOException {
            byte[] offsets = new byte[labels.size() * 4];
            for (int i = 0; i < labels.size(); i++) {
                byte[] utf8 = (labels.get(i) + "\0").getBytes(StandardCharsets.UTF_8);
                int at = appendAligned(b, utf8, 1);
                put32(offsets, i * 4, at);
            }
            return appendAligned(b, offsets, 4);
        }
    }

    /**
     * Repairs portrait sprite records whose normalized UV rect is degenerate (0,0)-(0,0)
     * even though their pixel rect and backing TXP mip0 dimensions are valid (seen in some
     * PC-converted module packs such as Racing Miku 2024). Returns null when nothing changes.
     */
    static byte[] repairZeroPortraitUvs(byte[] b) {
        if (b == null || b.length < 32 || u32OrNeg(b, 0) != 0) return null;
        int tx = u32OrNeg(b, 4), nt = u32OrNeg(b, 8), ns = u32OrNeg(b, 12), so = u32OrNeg(b, 16);
        if (tx < 32 || nt < 1 || nt > 255 || ns < 1 || ns >= MAX_ROWS) return null;
        if (so < 32 || (long) so + (long) ns * 40 > b.length) return null;
        if ((long) tx + 12L + (long) nt * 4 > b.length) return null;
        if (u32OrNeg(b, tx) != 0x03505854 || u32OrNeg(b, tx + 4) != nt) return null;

        byte[] out = null;
        for (int i = 0; i < ns; i++) {
            int row = so + i * 40;
            int texIdx = u32OrNeg(b, row);
            if (texIdx < 0 || texIdx >= nt) continue;
            float u0 = f32(b, row + 8), v0 = f32(b, row + 12);
            float u1 = f32(b, row + 16), v1 = f32(b, row + 20);
            float x = f32(b, row + 24), y = f32(b, row + 28);
            float w = f32(b, row + 32), h = f32(b, row + 36);
            if (u0 != 0f || v0 != 0f || u1 != 0f || v1 != 0f) continue;
            if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(w) || !Float.isFinite(h)) continue;
            if (x < 0f || y < 0f || w <= 0f || h <= 0f) continue;

            int texRel = u32OrNeg(b, tx + 12 + texIdx * 4);
            if (texRel < 0 || (long) tx + texRel + 16 > b.length) continue;
            int texStart = tx + texRel;
            if (u32OrNeg(b, texStart) != 0x04505854 || u32OrNeg(b, texStart + 4) < 1) continue;
            int mipRel = u32OrNeg(b, texStart + 12);
            if (mipRel < 0 || (long) texStart + mipRel + 24 > b.length) continue;
            int mip0 = texStart + mipRel;
            if (u32OrNeg(b, mip0) != 0x02505854) continue;
            int tw = u32OrNeg(b, mip0 + 4), th = u32OrNeg(b, mip0 + 8);
            if (tw <= 0 || th <= 0 || x + w > tw || y + h > th) continue;

            if (out == null) out = b.clone();
            putF32(out, row + 8, x / (float) tw);
            putF32(out, row + 12, y / (float) th);
            putF32(out, row + 16, (x + w) / (float) tw);
            putF32(out, row + 20, (y + h) / (float) th);
        }
        return out;
    }

    private static int u32OrNeg(byte[] b, int o) {
        if (o < 0 || (long) o + 4 > b.length) return -1;
        return (b[o] & 255) | ((b[o + 1] & 255) << 8) | ((b[o + 2] & 255) << 16) | ((b[o + 3] & 255) << 24);
    }

    private static float f32(byte[] b, int o) {
        return Float.intBitsToFloat(u32OrNeg(b, o));
    }

    private static void putF32(byte[] b, int o, float v) {
        put32(b, o, Float.floatToRawIntBits(v));
    }

    /**
     * Merges glyph tables (IDs 15 and 17) from a PC fontmap.bin into the base Switch fontmap.bin,
     * requiring that every base glyph and every required Unicode BMP char from mod_pv_db.txt exists.
     * Port of Switch-iOS ModFormats.pairedFontMap.
     */
    static byte[] pairedFontMap(byte[] base, byte[] source, Set<Integer> requiredChars) throws IOException {
        Map<Integer, Integer> originals = fontMapRows(base);
        Map<Integer, Integer> supplied = fontMapRows(source);
        ByteArrayOutputStream out = new ByteArrayOutputStream(base.length + 65536);
        out.write(base);
        byte[] outBytes = out.toByteArray();
        List<byte[]> appended = new ArrayList<>();
        int curSize = outBytes.length;
        for (int id : new int[]{15, 17}) {
            Integer oldOff = originals.get(id);
            Integer newOff = supplied.get(id);
            if (oldOff == null || newOff == null) throw invalid("missing fontmap table " + id);
            for (int k = 4; k < 16; k++) {
                if (base[oldOff + k] != source[newOff + k]) throw invalid("incompatible fontmap metrics for table " + id);
            }
            Set<Integer> oldChars = fontMapChars(base, oldOff);
            Set<Integer> newChars = fontMapChars(source, newOff);
            if (!newChars.containsAll(oldChars)) {
                throw invalid("PC fontmap missing base glyphs for table " + id);
            }
            if (requiredChars != null && !newChars.containsAll(requiredChars)) {
                // Keep the PC fontmap as long as all stock Switch glyphs are preserved; a few rare
                // symbols (e.g. '㌔') missing from the pack's own atlas shouldn't drop 21k+ CJK glyphs.
                int missing = 0;
                for (int ch : requiredChars) if (!newChars.contains(ch)) missing++;
                GameModStore.log("WARN", "fontmap table " + id + " missing " + missing + " mod symbol(s); keeping atlas");
            }
            int columns = u32(source, newOff + 16);
            int count = u32(source, newOff + 20);
            int offset = u32(source, newOff + 24);
            if (columns < 1 || columns > 1024) throw invalid("invalid fontmap column count");
            int pad = (-curSize) & 15;
            if ((long) curSize + pad + (long) count * 8 > FILE_LIMIT) throw invalid("fontmap output limit");
            if (pad > 0) { appended.add(new byte[pad]); curSize += pad; }
            int at = curSize;
            span(source, offset, count * 8);
            byte[] slice = Arrays.copyOfRange(source, offset, offset + count * 8);
            appended.add(slice);
            curSize += slice.length;
            put32(outBytes, oldOff + 16, columns);
            put32(outBytes, oldOff + 20, count);
            put32(outBytes, oldOff + 24, at);
        }
        ByteArrayOutputStream finalOut = new ByteArrayOutputStream(curSize);
        finalOut.write(outBytes);
        for (byte[] chunk : appended) finalOut.write(chunk);
        return finalOut.toByteArray();
    }

    private static Map<Integer, Integer> fontMapRows(byte[] b) throws IOException {
        int count = u32(b, 8), table = u32(b, 12);
        if (count < 1 || count > 256) throw invalid("fontmap table count");
        span(b, table, count * 4);
        Map<Integer, Integer> out = new LinkedHashMap<>();
        for (int i = 0; i < count; i++) {
            int p = u32(b, table + i * 4);
            if (p < 16) throw invalid("fontmap row offset");
            span(b, p, 28);
            int id = u32(b, p), n = u32(b, p + 20), o = u32(b, p + 24);
            if (out.containsKey(id) || n < 0 || n > 65536) throw invalid("invalid fontmap row");
            span(b, o, n * 8);
            out.put(id, p);
        }
        return out;
    }

    private static Set<Integer> fontMapChars(byte[] b, int row) throws IOException {
        int n = u32(b, row + 20), o = u32(b, row + 24);
        Set<Integer> out = new HashSet<>(n * 2);
        for (int i = 0; i < n; i++) {
            int ch = u16(b, o + i * 8);
            if (!out.add(ch)) throw invalid("duplicate fontmap glyph " + ch);
        }
        return out;
    }

    // ---- AET DB (aet_db.bin) ----

    static final class Animation {
        final int id;
        final String name, file;
        int sprite;
        final List<Sprite> members;
        Animation(int id, String name, String file, int sprite, List<Sprite> members) {
            this.id = id;
            this.name = name;
            this.file = file;
            this.sprite = sprite;
            this.members = new ArrayList<>(members);
        }
        Animation copy() {
            List<Sprite> m = new ArrayList<>(members.size());
            for (Sprite s : members) m.add(s.copy());
            return new Animation(id, name, file, sprite, m);
        }
        @Override public boolean equals(Object o) {
            if (!(o instanceof Animation)) return false;
            Animation a = (Animation) o;
            return id == a.id && sprite == a.sprite && name.equals(a.name) && file.equals(a.file) && members.equals(a.members);
        }
        @Override public int hashCode() { return Objects.hash(id, name, file, sprite, members); }
    }

    static List<Animation> readAnimations(byte[] b) throws IOException {
        int n = u32(b, 0), so = u32(b, 4), m = u32(b, 8), mo = u32(b, 12);
        if (n < 0 || n > MAX_ROWS || m < 0 || m > MAX_MEMBERS) throw invalid("aet_db limits");
        span(b, so, n * 20);
        span(b, mo, m * 12);
        List<Animation> rows = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            int q = so + i * 20;
            if (u32(b, q + 12) != i) throw invalid("aet_db index");
            rows.add(new Animation(u32Raw(b, q), cstr(b, u32(b, q + 4)), cstr(b, u32(b, q + 8)),
                    u32Raw(b, q + 16), Collections.emptyList()));
        }
        for (int i = 0; i < m; i++) {
            int q = mo + i * 12;
            int info = u32(b, q + 8);
            int idx = info >>> 16;
            if (idx >= n) throw invalid("aet_db member index");
            rows.get(idx).members.add(new Sprite(u32Raw(b, q), cstr(b, u32(b, q + 4)), info & 0xffff, false));
        }
        return rows;
    }

    static byte[] writeAnimations(List<Animation> rows) throws IOException {
        int m = 0;
        for (Animation r : rows) m += r.members.size();
        int mo = 16 + 20 * rows.size();
        if (rows.size() > MAX_ROWS || m > MAX_MEMBERS) throw invalid("aet_db encode limit");
        Writer w = new Writer(mo + 12 * m);
        w.put(0, rows.size(), 16, m, mo);
        int p = mo;
        for (int i = 0; i < rows.size(); i++) {
            Animation r = rows.get(i);
            w.put(16 + 20 * i, r.id, w.text(r.name), w.text(r.file), i, r.sprite);
            for (Sprite v : r.members) {
                w.put(p, v.id, w.text(v.name), (i << 16) | v.index);
                p += 12;
            }
        }
        return w.build();
    }

    // ---- Motion DB (mot_db.bin) ----

    static final class Motions {
        static final class Row {
            final int id;
            final String name;
            final List<Named> entries;
            Row(int id, String name, List<Named> entries) {
                this.id = id;
                this.name = name;
                this.entries = new ArrayList<>(entries);
            }
            @Override public boolean equals(Object o) {
                if (!(o instanceof Row)) return false;
                Row r = (Row) o;
                return id == r.id && name.equals(r.name) && entries.equals(r.entries);
            }
            @Override public int hashCode() { return Objects.hash(id, name, entries); }
        }
        final List<Row> rows = new ArrayList<>();
        final List<String> bones = new ArrayList<>();

        Motions(byte[] b) throws IOException {
            if (u32(b, 0) != 1) throw invalid("unsupported mot_db version");
            int so = u32(b, 4), io = u32(b, 8), n = u32(b, 12), bo = u32(b, 16), nb = u32(b, 20);
            if (n < 0 || n > MAX_ROWS || nb < 0 || nb > MAX_ROWS) throw invalid("mot_db limits");
            span(b, so, n * 16);
            span(b, io, n * 4);
            span(b, bo, nb * 4);
            int remaining = MAX_MEMBERS;
            for (int i = 0; i < n; i++) {
                int p = so + i * 16;
                int names = u32(b, p + 4), count = u32(b, p + 8), ids = u32(b, p + 12);
                if (count < 0 || count > remaining) throw invalid("mot_db entry count");
                remaining -= count;
                span(b, names, count * 4);
                span(b, ids, count * 4);
                List<Named> entries = new ArrayList<>(count);
                for (int j = 0; j < count; j++) {
                    entries.add(new Named(u32Raw(b, ids + 4 * j), cstr(b, u32(b, names + 4 * j))));
                }
                rows.add(new Row(u32Raw(b, io + 4 * i), cstr(b, u32(b, p)), entries));
            }
            for (int i = 0; i < nb; i++) bones.add(cstr(b, u32(b, bo + 4 * i)));
        }

        byte[] encode() throws IOException {
            int io = 64 + 16 * (rows.size() + 1);
            int bo = (io + 4 * rows.size() + 15) & ~15;
            int p = (bo + 4 * bones.size() + 15) & ~15;
            int count = 0;
            for (Row r : rows) count += r.entries.size();
            if (rows.size() > MAX_ROWS || count > MAX_MEMBERS) throw invalid("mot_db encode limit");
            Writer w = new Writer(p + 8 * count);
            w.put(0, 1, 64, io, rows.size(), bo, bones.size());
            for (int i = 0; i < rows.size(); i++) {
                Row r = rows.get(i);
                int m = r.entries.size();
                w.put(io + 4 * i, r.id);
                w.put(64 + 16 * i, w.text(r.name), p, m, p + m * 4);
                for (int j = 0; j < m; j++) {
                    Named e = r.entries.get(j);
                    w.put(p + 4 * j, w.text(e.name));
                    w.put(p + 4 * (m + j), e.id);
                }
                p += m * 8;
            }
            for (int i = 0; i < bones.size(); i++) w.put(bo + i * 4, w.text(bones.get(i)));
            return w.build();
        }
    }

    // ---- String Array (str_array.bin) ----

    static List<String> readStrings(byte[] b) throws IOException {
        int end = u32(b, 0);
        if (end < 4 || (end & 3) != 0 || end > b.length || end / 4 > MAX_ROWS)
            throw invalid("invalid str_array.bin header");
        int n = end / 4;
        List<String> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) out.add(cstr(b, u32(b, i * 4)));
        return out;
    }

    static byte[] changeStrings(byte[] base, Map<Integer, String> changes) throws IOException {
        int n = u32(base, 0) / 4;
        ByteArrayOutputStream out = new ByteArrayOutputStream(base.length + changes.size() * 32);
        out.write(base);
        Map<Integer, Integer> newOffsets = new TreeMap<>();
        for (int key : new TreeSet<>(changes.keySet())) {
            // Slot 0 offset also encodes table size; never move slot 0.
            if (key <= 0 || key >= n) throw invalid("str_array slot out of range: " + key);
            byte[] utf8 = changes.get(key).getBytes(StandardCharsets.UTF_8);
            if (out.size() + utf8.length + 1 > FILE_LIMIT) throw invalid("str_array size limit");
            newOffsets.put(key, out.size());
            out.write(utf8);
            out.write(0);
        }
        byte[] result = out.toByteArray();
        for (Map.Entry<Integer, Integer> e : newOffsets.entrySet()) {
            put32(result, e.getKey() * 4, e.getValue());
        }
        return result;
    }

    // ---- Property tables (key=value UTF-8) ----

    static Map<String, String> readProps(byte[] b) throws IOException {
        String text = new String(b, StandardCharsets.UTF_8);
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        Map<String, String> map = new LinkedHashMap<>();
        int start = 0, len = text.length();
        while (start < len) {
            int end = text.indexOf('\n', start);
            if (end < 0) end = len;
            String line = text.substring(start, end);
            if (line.endsWith("\r")) line = line.substring(0, line.length() - 1);
            start = end + 1;
            if (line.trim().startsWith("#")) continue;
            int eq = line.indexOf('=');
            if (eq < 0) continue;
            map.put(line.substring(0, eq), line.substring(eq + 1));
            if (map.size() > 500_000) throw invalid("property table too large");
        }
        return map;
    }

    static byte[] writeProps(Map<String, String> values, boolean header) throws IOException {
        TreeMap<String, String> sorted = new TreeMap<>(values);
        StringBuilder sb = new StringBuilder(sorted.size() * 32 + 32);
        if (header) sb.append("#A3DA__________\n");
        for (Map.Entry<String, String> e : sorted.entrySet()) {
            sb.append(e.getKey()).append('=').append(e.getValue()).append('\n');
        }
        byte[] out = sb.toString().getBytes(StandardCharsets.UTF_8);
        if (out.length > FILE_LIMIT) throw invalid("property output too large");
        return out;
    }

    static List<Map<String, String>> group(Map<String, String> d, String prefix) {
        TreeMap<Integer, Map<String, String>> out = new TreeMap<>();
        String stem = prefix + ".";
        for (Map.Entry<String, String> e : d.entrySet()) {
            String k = e.getKey();
            if (!k.startsWith(stem)) continue;
            int dot = k.indexOf('.', stem.length());
            if (dot < 0) continue;
            String idxStr = k.substring(stem.length(), dot);
            int idx;
            try { idx = Integer.parseInt(idxStr); } catch (NumberFormatException ignored) { continue; }
            if (idx < 0 || !String.valueOf(idx).equals(idxStr)) continue;
            out.computeIfAbsent(idx, x -> new LinkedHashMap<>()).put(k.substring(dot + 1), e.getValue());
        }
        return new ArrayList<>(out.values());
    }

    static Map<String, String> setGroup(Map<String, String> input, String prefix,
                                        List<Map<String, String>> rows, String countKey) {
        Map<String, String> out = new LinkedHashMap<>();
        String stem = prefix + ".";
        for (Map.Entry<String, String> e : input.entrySet()) {
            if (!e.getKey().startsWith(stem)) out.put(e.getKey(), e.getValue());
        }
        for (int i = 0; i < rows.size(); i++) {
            for (Map.Entry<String, String> e : rows.get(i).entrySet()) {
                out.put(stem + i + "." + e.getKey(), e.getValue());
            }
        }
        out.put(countKey != null ? countKey : stem + "length", String.valueOf(rows.size()));
        return out;
    }

    // ---- Object binary texture offset scanner ----

    static int[] texturePositions(byte[] raw) throws IOException {
        int n = u32(raw, 4), po = u32(raw, 12), to = u32(raw, 28), nt = u32(raw, 32);
        if (n < 0 || n > MAX_ROWS || nt < 0 || nt > 100_000) throw invalid("obj binary limits");
        List<Integer> list = new ArrayList<>(nt + n * 8);
        for (int i = 0; i < nt; i++) { int p = to + i * 4; u32(raw, p); list.add(p); }
        for (int i = 0; i < n; i++) {
            int q = u32(raw, po + i * 4);
            int nc = u32(raw, q + 32);
            int ma = q + u32(raw, q + 36);
            if (nc < 0 || nc > 4096 || list.size() > 2_000_000 - nc * 8) throw invalid("obj material limits");
            for (int j = 0; j < nc; j++) {
                for (int k = 0; k < 8; k++) {
                    int p = ma + j * 0x4b0 + 24 + k * 120;
                    u32Raw(raw, p);
                    list.add(p);
                }
            }
        }
        int[] res = new int[list.size()];
        for (int i = 0; i < list.size(); i++) res[i] = list.get(i);
        return res;
    }

    // ---- Stage Table (stage_data.bin) ----

    static final class StageTable {
        private static final int[] STRIDES = {112, 96, 4, 8};
        private static final int[] OBJ_HALF_OFFSETS = {12, 16, 20, 24, 28, 32};
        private static final int[] TEX_OFFSETS = {36, 40, 44, 56, 60};
        private static final int[] PTR_OFFSETS = {0, 4, 64, 76, 80};

        private final byte[] base;
        private final int stock;
        private final ByteArrayOutputStream payload = new ByteArrayOutputStream();
        private final ByteArrayOutputStream[] arrays = new ByteArrayOutputStream[4];
        private final Set<Integer> ids = new HashSet<>();

        private static byte[][] tables(byte[] b) throws IOException {
            int count = u32(b, 0);
            if (count < 0 || count > MAX_ROWS) throw invalid("stage_data count");
            byte[][] out = new byte[4][];
            for (int i = 0; i < 4; i++) {
                int off = u32(b, 4 + i * 4);
                int len = count * STRIDES[i];
                span(b, off, len);
                out[i] = Arrays.copyOfRange(b, off, off + len);
            }
            return out;
        }

        StageTable(byte[] b) throws IOException {
            if (b.length < 22) throw invalid("stage_data too small");
            base = b;
            stock = u32(b, 0);
            payload.write(b);
            byte[][] t = tables(b);
            for (int i = 0; i < 4; i++) {
                arrays[i] = new ByteArrayOutputStream();
                arrays[i].write(t[i]);
            }
            for (int i = 0; i < stock; i++) {
                if (!ids.add(u32(t[3], i * 8))) throw invalid("duplicate stage_data id");
            }
        }

        static byte[] remap(byte[] raw, Map<Integer, Integer> objectMap, Map<Integer, Integer> textureMap) throws IOException {
            if (objectMap.isEmpty() && textureMap.isEmpty()) return raw;
            byte[] b = raw.clone();
            int n = u32(b, 0), so = u32(b, 4);
            if (n < 0 || n > MAX_ROWS) throw invalid("stage_data remap count");
            span(b, so, n * 112);
            for (int i = 0; i < n; i++) {
                int q = so + i * 112;
                Integer oid = objectMap.get(u32Raw(b, q + 8));
                if (oid != null) put32(b, q + 8, oid);
                for (int off : OBJ_HALF_OFFSETS) {
                    Integer ho = objectMap.get(u16(b, q + off + 2));
                    if (ho != null) put16(b, q + off + 2, ho);
                }
                for (int off : TEX_OFFSETS) {
                    Integer ti = textureMap.get(u32Raw(b, q + off));
                    if (ti != null) put32(b, q + off, ti);
                }
            }
            return b;
        }

        void append(byte[] raw, byte[] remapped, IOException conflict) throws IOException {
            int n = u32(raw, 0);
            byte[][] original = tables(raw);
            if (raw.length != remapped.length || n < stock || n > MAX_ROWS - ids.size() + stock
                    || raw.length < base.length || raw[20] != 1 || raw[21] != 2) throw conflict;
            for (int i = 22; i < base.length; i++) if (raw[i] != base[i]) throw conflict;
            byte[][] cur = new byte[4][];
            for (int i = 0; i < 4; i++) cur[i] = arrays[i].toByteArray();
            for (int i = 0; i < 4; i++) {
                int len = stock * STRIDES[i];
                for (int k = 0; k < len; k++) if (cur[i][k] != original[i][k]) throw conflict;
            }
            int bias = (payload.size() + 15) & ~15;
            if ((long) bias + raw.length > FILE_LIMIT) throw invalid("stage_data limit");
            byte[][] rows = tables(remapped);
            for (int i = stock; i < n; i++) {
                if (!ids.add(u32(rows[3], 8 * i))) throw conflict;
                for (int off : PTR_OFFSETS) {
                    int q = i * 112 + off;
                    int p = u32(rows[0], q);
                    if (p != 0) { span(raw, p, 1); put32(rows[0], q, p + bias); }
                }
                int q = 8 * i + 4, p = u32(rows[3], q), cnt = u32(rows[2], 4 * i);
                if (p != 0) { span(raw, p, cnt * 4); put32(rows[3], q, p + bias); }
                else if (cnt != 0) throw invalid("stage_data zero pointer with count");
            }
            while (payload.size() < bias) payload.write(0);
            payload.write(raw);
            for (int i = 0; i < 4; i++) {
                int start = stock * STRIDES[i];
                arrays[i].write(rows[i], start, rows[i].length - start);
            }
        }

        /**
         * Append rows from a standalone incremental PC mod_stage_data.bin (which only contains
         * the mod's new stages, not the stock prefix) onto this base Switch stage_data.bin.
         * Assigns fresh non-colliding stage IDs in table 3 and relocates all payload pointers.
         */
        void appendAdditive(byte[] modRaw, Map<Integer, Integer> objectMap, Map<Integer, Integer> textureMap) throws IOException {
            if (modRaw.length < 22 || modRaw[20] != 1 || modRaw[21] != 2) throw invalid("mod_stage_data header");
            int n = u32(modRaw, 0);
            if (n == 0) return;
            if (n < 0 || n > MAX_ROWS - ids.size()) throw invalid("mod_stage_data count");
            byte[] remapped = remap(modRaw, objectMap, textureMap);
            int bias = (payload.size() + 15) & ~15;
            if ((long) bias + modRaw.length > FILE_LIMIT) throw invalid("stage_data limit");
            byte[][] rows = tables(remapped);
            int nextId = 0;
            for (int id : ids) if (id >= nextId) nextId = id + 1;
            for (int i = 0; i < n; i++) {
                int origId = u32(rows[3], 8 * i);
                int assigned = ids.contains(origId) ? nextId : origId;
                while (ids.contains(assigned)) assigned++;
                ids.add(assigned);
                if (assigned >= nextId) nextId = assigned + 1;
                put32(rows[3], 8 * i, assigned);
                for (int off : PTR_OFFSETS) {
                    int q = i * 112 + off;
                    int p = u32(rows[0], q);
                    if (p != 0) {
                        span(modRaw, p, 1);
                        put32(rows[0], q, p + bias);
                    }
                }
                int q = 8 * i + 4, p = u32(rows[3], q), cnt = u32(rows[2], 4 * i);
                if (p != 0) {
                    span(modRaw, p, cnt * 4);
                    put32(rows[3], q, p + bias);
                } else if (cnt != 0) {
                    throw invalid("mod_stage_data zero pointer with count");
                }
            }
            while (payload.size() < bias) payload.write(0);
            payload.write(modRaw);
            for (int i = 0; i < 4; i++) {
                arrays[i].write(rows[i], 0, rows[i].length);
            }
        }

        /**
         * Merge two or more additive stage_data.bin tables without an external base XCI:
         * compute the exact common stock row prefix across all 4 arrays and common payload
         * prefix, then append each pack's extra payload and rows with relocated offsets.
         */
        static byte[] mergeCommon(List<byte[]> raws, List<byte[]> remappeds, IOException conflict) throws IOException {
            if (raws.size() < 2) return raws.get(0);
            int stock = Integer.MAX_VALUE;
            List<byte[][]> origTables = new ArrayList<>(raws.size());
            List<byte[][]> remTables = new ArrayList<>(raws.size());
            for (int i = 0; i < raws.size(); i++) {
                byte[] r = raws.get(i), rm = remappeds.get(i);
                if (r.length < 22 || r.length != rm.length || r[20] != 1 || r[21] != 2) throw conflict;
                int c = u32(r, 0);
                stock = Math.min(stock, c);
                origTables.add(tables(r));
                remTables.add(tables(rm));
            }
            for (int i = 0; i < 4; i++) {
                int st = STRIDES[i];
                byte[] t0 = origTables.get(0)[i];
                for (int k = 1; k < raws.size(); k++) {
                    byte[] tk = origTables.get(k)[i];
                    int r = 0;
                    while (r < stock) {
                        boolean eq = true;
                        int baseOff = r * st;
                        for (int b = 0; b < st; b++) {
                            if (t0[baseOff + b] != tk[baseOff + b]) { eq = false; break; }
                        }
                        if (!eq) break;
                        r++;
                    }
                    stock = r;
                }
            }
            if (stock <= 0) throw conflict;

            // Compute common payload size across all inputs (at most up to first table offset).
            int commonEnd = Integer.MAX_VALUE;
            for (byte[] r : raws) commonEnd = Math.min(commonEnd, u32(r, 4));
            byte[] p0 = raws.get(0);
            for (int k = 1; k < raws.size(); k++) {
                byte[] pk = raws.get(k);
                int idx = 22;
                while (idx < commonEnd && p0[idx] == pk[idx]) idx++;
                commonEnd = idx;
            }
            // Start with stock payload header + common prefix, keeping table 0..stock-1 intact.
            ByteArrayOutputStream payload = new ByteArrayOutputStream();
            payload.write(p0, 0, commonEnd);
            ByteArrayOutputStream[] arrays = new ByteArrayOutputStream[4];
            Set<Integer> ids = new HashSet<>();
            for (int i = 0; i < 4; i++) {
                arrays[i] = new ByteArrayOutputStream();
                arrays[i].write(origTables.get(0)[i], 0, stock * STRIDES[i]);
            }
            for (int i = 0; i < stock; i++) {
                if (!ids.add(u32(origTables.get(0)[3], i * 8))) throw invalid("duplicate stock stage id");
            }
            for (int k = 0; k < raws.size(); k++) {
                byte[] raw = raws.get(k);
                int n = u32(raw, 0);
                if (n <= stock) continue;
                int bias = (payload.size() + 15) & ~15;
                if ((long) bias + raw.length > FILE_LIMIT) throw invalid("stage_data limit");
                byte[][] rows = remTables.get(k);
                for (int i = stock; i < n; i++) {
                    if (!ids.add(u32(rows[3], 8 * i))) throw conflict;
                    for (int off : PTR_OFFSETS) {
                        int q = i * 112 + off;
                        int p = u32(rows[0], q);
                        if (p != 0) { span(raw, p, 1); put32(rows[0], q, p + bias); }
                    }
                    int q = 8 * i + 4, p = u32(rows[3], q), cnt = u32(rows[2], 4 * i);
                    if (p != 0) { span(raw, p, cnt * 4); put32(rows[3], q, p + bias); }
                    else if (cnt != 0) throw invalid("stage_data zero pointer with count");
                }
                while (payload.size() < bias) payload.write(0);
                payload.write(raw);
                for (int i = 0; i < 4; i++) {
                    int start = stock * STRIDES[i];
                    arrays[i].write(rows[i], start, rows[i].length - start);
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream(payload.size() + 4096);
            out.write(payload.toByteArray());
            int[] offsets = new int[4];
            for (int i = 0; i < 4; i++) {
                byte[] part = arrays[i].toByteArray();
                int pad = (-out.size()) & 15;
                if ((long) out.size() + pad + part.length > FILE_LIMIT) throw invalid("stage_data encode limit");
                for (int b = 0; b < pad; b++) out.write(0);
                offsets[i] = out.size();
                out.write(part);
            }
            byte[] res = out.toByteArray();
            put32(res, 0, ids.size());
            res[20] = 1;
            res[21] = 2;
            for (int i = 0; i < 4; i++) put32(res, 4 + i * 4, offsets[i]);
            return res;
        }

        byte[] encode() throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream(payload.size() + 4096);
            byte[] p = payload.toByteArray();
            out.write(p);
            int[] offsets = new int[4];
            for (int i = 0; i < 4; i++) {
                byte[] part = arrays[i].toByteArray();
                int pad = (-out.size()) & 15;
                if ((long) out.size() + pad + part.length > FILE_LIMIT) throw invalid("stage_data encode limit");
                for (int k = 0; k < pad; k++) out.write(0);
                offsets[i] = out.size();
                out.write(part);
            }
            byte[] res = out.toByteArray();
            put32(res, 0, ids.size());
            res[20] = 1;
            res[21] = 2;
            for (int i = 0; i < 4; i++) put32(res, 4 + i * 4, offsets[i]);
            return res;
        }
    }
}
