package org.pjdv.android;

import android.content.res.AssetManager;
import android.util.Log;
import java.io.FileNotFoundException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.GZIPInputStream;

/**
 * JP M39 v1.0.9 native sys.dat progression unlock & post-tutorial clean save seeder.
 * Ported from the verified Apple runtime policy (pjdv_profile.h / pjdv_profile.inc):
 * - Validates full layout before any write; unknown formats are left untouched.
 * - Preserves all scores, clear records, settings, and VP.
 * - Keeps a one-time pre-unlock backup (sys.dat.unlock-backup-v1) and writes atomically.
 * - Seeds a clean, zero-score, post-tutorial unlocked save on fresh launch so the game
 *   never forces the first-time tutorial.
 */
final class M39SaveUnlock {
    private static final String TAG = "PJDVUnlock";
    static final int PROFILE_BYTES = 0x15264c;
    static final int PL_BYTES = 195768;
    private static final int SONG_BYTES = 0x11f4;
    private static final int SONG_COUNT = 300;
    private static final int MODULE_OFFSET = 4 + 0x1509f0;
    private static final int MODULE_COUNT = 1024;
    private static final int ITEM_OFFSET = 4 + 0x1511f0;
    private static final int ITEM_COUNT = 1536;

    private static final String ASSET_SYS = "m39_default_sys.dat";
    private static final String ASSET_PL = "m39_default_pl.dat";

    private M39SaveUnlock() {}

    static final class Changes {
        final boolean valid;
        final int songs;
        final int difficulties;
        final int modules;
        final int items;

        Changes(boolean valid, int songs, int difficulties, int modules, int items) {
            this.valid = valid;
            this.songs = songs;
            this.difficulties = difficulties;
            this.modules = modules;
            this.items = items;
        }

        boolean anyChanged() {
            return difficulties > 0 || modules > 0 || items > 0;
        }
    }

    static Changes unlockInPlace(byte[] buf) {
        if (buf == null || buf.length != PROFILE_BYTES) {
            return new Changes(false, 0, 0, 0, 0);
        }
        ByteBuffer le = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);
        int version = le.getInt(0);
        if (version != 0) {
            return new Changes(false, 0, 0, 0, 0);
        }
        int[] ids = new int[SONG_COUNT];
        Set<Integer> seen = new HashSet<>();
        int validSongs = 0;
        for (int i = 0; i < SONG_COUNT; i++) {
            int sid = le.getInt(4 + i * SONG_BYTES);
            ids[i] = sid;
            if (sid == -1) continue;
            if (sid <= 0 || sid > 24575 || !seen.add(sid)) {
                return new Changes(false, 0, 0, 0, 0);
            }
            validSongs++;
            for (int d = 0; d < 15; d++) {
                int flag = buf[8 + i * SONG_BYTES + d * 0x120 + 0x11d] & 0xff;
                if (flag > 1) return new Changes(false, 0, 0, 0, 0);
            }
        }
        if (validSongs == 0) {
            return new Changes(false, 0, 0, 0, 0);
        }

        int diffUnlocked = 0;
        for (int i = 0; i < SONG_COUNT; i++) {
            if (ids[i] == -1) continue;
            for (int d = 0; d < 15; d++) {
                int off = 8 + i * SONG_BYTES + d * 0x120 + 0x11d;
                if (buf[off] == 0) {
                    buf[off] = 1;
                    diffUnlocked++;
                }
            }
        }

        int modUnlocked = 0;
        for (int i = 0; i < MODULE_COUNT; i++) {
            int off = MODULE_OFFSET + i * 2;
            int v = buf[off] & 0xff;
            if ((v & 3) != 3) {
                buf[off] = (byte) (v | 3);
                modUnlocked++;
            }
        }

        int itemUnlocked = 0;
        for (int i = 0; i < ITEM_COUNT; i++) {
            int off = ITEM_OFFSET + i;
            int v = buf[off] & 0xff;
            if ((v & 3) != 3) {
                buf[off] = (byte) (v | 3);
                itemUnlocked++;
            }
        }

        return new Changes(true, validSongs, diffUnlocked, modUnlocked, itemUnlocked);
    }

    static void prepareSave(File profileRoot, String saveRelativePath, AssetManager assets, boolean enabled) {
        if (!enabled || profileRoot == null || saveRelativePath == null || saveRelativePath.isEmpty()) return;
        try {
            String rel = saveRelativePath.startsWith("/") ? saveRelativePath.substring(1) : saveRelativePath;
            if (!rel.startsWith("user/save/") || rel.contains("..")) {
                Log.w(TAG, "Ignoring unexpected save path: " + saveRelativePath);
                return;
            }
            Path saveDir = profileRoot.toPath().resolve("nand").resolve(rel);
            Path sysPath = saveDir.resolve("sys.dat");
            Path plPath = saveDir.resolve("pl.dat");

            if (!Files.exists(sysPath)) {
                if (assets == null) return;
                Files.createDirectories(saveDir);
                byte[] defaultSys = readTemplate(assets, ASSET_SYS, PROFILE_BYTES);
                if (!unlockInPlace(defaultSys).valid) throw new IOException("Invalid default profile");
                if (!Files.exists(plPath)) {
                    writeAtomic(plPath, readTemplate(assets, ASSET_PL, PL_BYTES));
                }
                writeAtomic(sysPath, defaultSys);
                Log.i(TAG, "Prepared clean post-tutorial profile");
                return;
            }

            if (!Files.isRegularFile(sysPath)) return;
            long size = Files.size(sysPath);
            if (size != PROFILE_BYTES) {
                Log.i(TAG, "Unknown sys.dat size (" + size + "), left unchanged");
                return;
            }
            byte[] original = Files.readAllBytes(sysPath);
            byte[] updated = original.clone();
            Changes changes = unlockInPlace(updated);
            if (!changes.valid) {
                Log.i(TAG, "Unknown sys.dat layout, left unchanged");
                return;
            }
            if (!changes.anyChanged()) {
                return;
            }
            Path backupPath = saveDir.resolve("sys.dat.unlock-backup-v1");
            if (!Files.exists(backupPath)) {
                writeAtomic(backupPath, original);
            }
            writeAtomic(sysPath, updated);
            Log.i(TAG, "Unlocked existing sys.dat: songs=" + changes.songs
                    + " diffs=" + changes.difficulties
                    + " modules=" + changes.modules
                    + " items=" + changes.items + " (scores preserved)");
        } catch (IOException e) {
            Log.w(TAG, "Save unlock step skipped due to I/O error", e);
        }
    }

    private static byte[] readTemplate(AssetManager assets, String name, int expectedBytes) throws IOException {
        // Android packaging expands *.gz assets and strips that suffix. Also support
        // toolchains that package the original gzip stream unchanged.
        try (InputStream input = assets.open(name)) {
            return readExact(input, expectedBytes);
        } catch (FileNotFoundException missing) {
            try (InputStream raw = assets.open(name + ".gz");
                 GZIPInputStream input = new GZIPInputStream(raw)) {
                return readExact(input, expectedBytes);
            }
        }
    }

    private static byte[] readExact(InputStream input, int expectedBytes) throws IOException {
        byte[] data = new byte[expectedBytes];
        int pos = 0;
        while (pos < data.length) {
            int size = input.read(data, pos, data.length - pos);
            if (size <= 0) throw new IOException("Truncated default profile");
            pos += size;
        }
        if (input.read() != -1) throw new IOException("Oversized default profile");
        return data;
    }

    private static void writeAtomic(Path target, byte[] data) throws IOException {
        Path parent = target.getParent();
        Path tmp = Files.createTempFile(parent, ".pjdv-save-", ".tmp");
        try {
            Files.write(tmp, data);
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
