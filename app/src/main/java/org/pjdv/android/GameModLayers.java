package org.pjdv.android;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;
import static java.nio.file.StandardCopyOption.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/**
 * Atomic transaction layer for multi-pack Mod composition.
 * Backs up original modified/hidden files under PjdvMods/sprite-sources (outside load/),
 * tracks generated relocated files via .created-files manifest, and guarantees exact
 * byte-for-byte restoration on disable, delete, conflict, or crash recovery.
 * The caller holds the ordinary session lease and GameModStore.class.
 */
final class GameModLayers {
    private static final String PREFIX = "PJDV Mod - ";
    private static final String CREATED_MANIFEST = ".created-files";
    private static final String RECEIPT_FILE = ".compose-receipt";
    // Mega39's DLC 36 (0x24) hosts rom_switch_dlc/dlc18/rom/2d/spr_db.bin, which overrides
    // base title 0100F3100DA46000's sprite database at runtime unless mirrored into DLC 36's LayeredFS.
    static final String DLC18_TITLE = "0100F3100DA47024";
    static final String DLC18_REL = "rom_switch_dlc/dlc18";

    private final Path loadRoot, active, idle, mods, originals, pending, finished;

    GameModLayers(Path home) {
        loadRoot = home.resolve("load");
        active = loadRoot.resolve(GameModStore.TITLE);
        mods = home.resolve("PjdvMods");
        idle = mods.resolve("disabled");
        originals = mods.resolve("sprite-sources");
        pending = mods.resolve(".switch-pending");
        finished = mods.resolve(".switch-finished");
    }

    private static List<Path> children(Path parent) throws IOException {
        List<Path> list = new ArrayList<>();
        if (Files.exists(parent, NOFOLLOW_LINKS)) {
            if (!Files.isDirectory(parent, NOFOLLOW_LINKS)) throw new IOException("Invalid Mod folder");
            try (DirectoryStream<Path> items = Files.newDirectoryStream(parent)) {
                for (Path child : items) list.add(child);
            }
        }
        Collections.sort(list);
        return list;
    }

    private static boolean present(Path p) {
        return Files.exists(p, NOFOLLOW_LINKS);
    }

    private static String normalizeRel(Path base, Path p) {
        return base.relativize(p).toString().replace('\\', '/');
    }

    private static void move(Path from, Path to) throws IOException {
        if (present(to)) throw new IOException("Destination exists: " + to.getFileName());
        Files.createDirectories(to.getParent());
        Files.move(from, to, ATOMIC_MOVE);
    }

    private static void moveReplace(Path from, Path to) throws IOException {
        Files.createDirectories(to.getParent());
        Files.move(from, to, ATOMIC_MOVE, REPLACE_EXISTING);
    }

    private static void safeDelete(Path p) throws IOException {
        if (present(p)) Files.delete(p);
    }

    private static Set<String> readCreatedManifest(Path packBackupDir) throws IOException {
        Set<String> set = new LinkedHashSet<>();
        Path m = packBackupDir.resolve(CREATED_MANIFEST);
        if (!present(m)) return set;
        if (!Files.isRegularFile(m, NOFOLLOW_LINKS)) throw new IOException("Invalid created manifest");
        for (String line : Files.readAllLines(m, StandardCharsets.UTF_8)) {
            if (!line.isEmpty()) set.add(line);
        }
        return set;
    }

    private static void writeCreatedManifest(Path packBackupDir, Set<String> created) throws IOException {
        Path m = packBackupDir.resolve(CREATED_MANIFEST);
        if (created.isEmpty()) {
            safeDelete(m);
            return;
        }
        Files.createDirectories(packBackupDir);
        Path tmp = packBackupDir.resolve(CREATED_MANIFEST + ".tmp");
        Files.write(tmp, created, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        moveReplace(tmp, m);
    }

    private static void restoreTree(Path base, Path saved, Path root) throws IOException {
        for (Path child : children(saved)) {
            Path file = root.resolve(child.getFileName());
            if (Files.isDirectory(child, NOFOLLOW_LINKS)) {
                restoreTree(base, child, file);
            } else {
                String rel = normalizeRel(base, child);
                if (!GameModComposer.isManagedResource(rel) || !Files.isRegularFile(child, NOFOLLOW_LINKS)) {
                    throw new IOException("Invalid registry journal: " + rel);
                }
                moveReplace(child, file);
            }
        }
    }

    private static void removeCreatedFiles(Path romfs, Path journalCreatedDir) throws IOException {
        if (!present(journalCreatedDir)) return;
        for (String line : Files.readAllLines(journalCreatedDir, StandardCharsets.UTF_8)) {
            if (line.isEmpty() || line.startsWith("/") || line.contains("..")) continue;
            safeDelete(romfs.resolve(line));
        }
    }

    private void finish() throws IOException {
        move(pending, finished);
        try { GameModStore.removeTree(finished); } catch (IOException ignored) {}
    }

    void recover() throws IOException {
        if (present(finished)) GameModStore.removeTree(finished);
        if (!present(pending)) {
            syncDlcMirrors();
            return;
        }
        // 1. Move any switched pack directories back to their original parent.
        for (boolean wasActive : new boolean[]{true, false}) {
            Path before = wasActive ? active : idle, after = wasActive ? idle : active;
            for (Path marker : children(pending.resolve(wasActive ? "on" : "off"))) {
                Path name = marker.getFileName();
                if (!name.toString().startsWith(PREFIX)) throw new IOException("Invalid Mod journal");
                if (!present(before.resolve(name)) && present(after.resolve(name))) {
                    move(after.resolve(name), before.resolve(name));
                }
            }
        }
        // 2. Delete any newly generated files written during this aborted transaction.
        Path createdLog = pending.resolve("created");
        for (Path f : children(createdLog)) {
            String name = f.getFileName().toString();
            if (!name.startsWith(PREFIX)) throw new IOException("Invalid created journal");
            Path base = present(active.resolve(name)) ? active : idle;
            if (present(base.resolve(name).resolve("romfs"))) {
                removeCreatedFiles(base.resolve(name).resolve("romfs"), f);
            }
        }
        // 3. Restore all overwritten/removed original files from pending/old.
        for (Path backup : children(pending.resolve("old"))) {
            Path name = backup.getFileName();
            if (!name.toString().startsWith(PREFIX)) throw new IOException("Invalid Mod journal");
            Path base = present(active.resolve(name)) ? active : idle;
            restoreTree(backup, backup, base.resolve(name).resolve("romfs"));
        }
        // 4. Clean up any newly backed-up originals written before abort (if still present in pending/new-orig).
        Path newOrigLog = pending.resolve("new-orig");
        for (Path f : children(newOrigLog)) {
            String name = f.getFileName().toString();
            if (!name.startsWith(PREFIX)) throw new IOException("Invalid backup journal");
            for (String rel : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                if (rel.isEmpty() || rel.startsWith("/") || rel.contains("..")) continue;
                Path saved = originals.resolve(name).resolve(rel);
                Path base = present(active.resolve(name)) ? active : idle;
                Path live = base.resolve(name).resolve("romfs").resolve(rel);
                // Only remove backup if the live file is intact; otherwise restore it first.
                if (present(saved)) {
                    if (!present(live)) moveReplace(saved, live);
                    else safeDelete(saved);
                }
            }
        }
        finish();
        syncDlcMirrors();
    }

    void forget(String folder) throws IOException {
        GameModStore.removeTree(originals.resolve(folder));
        safeDelete(mods.resolve(RECEIPT_FILE));
    }

    private Path original(String folder, Path packDir, String rel) {
        Path src = originals.resolve(folder).resolve(rel);
        return present(src) ? src : packDir.resolve("romfs").resolve(rel);
    }

    private SortedMap<String, Path> mounted() throws IOException {
        SortedMap<String, Path> layers = new TreeMap<>();
        for (Path pack : children(active)) {
            if (Files.isDirectory(pack.resolve("romfs"), NOFOLLOW_LINKS)) {
                layers.put(pack.getFileName().toString(), pack);
            }
        }
        return layers;
    }

    private Map<String, Path> collectPackOriginalFiles(String folder, Path packDir) throws IOException {
        Path romfs = packDir.resolve("romfs");
        if (!Files.isDirectory(packDir, NOFOLLOW_LINKS) || !Files.isDirectory(romfs, NOFOLLOW_LINKS)) {
            throw new IOException("Invalid layer");
        }
        Path backupRoot = originals.resolve(folder);
        Set<String> generated = present(backupRoot) ? readCreatedManifest(backupRoot) : Collections.emptySet();
        Map<String, Path> map = new TreeMap<>();
        // First walk live romfs, skipping generated files.
        try (Stream<Path> stream = Files.walk(romfs)) {
            Iterator<Path> it = stream.iterator();
            while (it.hasNext()) {
                Path p = it.next();
                if (p.equals(romfs)) continue;
                boolean dir = Files.isDirectory(p, NOFOLLOW_LINKS);
                if (dir) continue;
                if (!Files.isRegularFile(p, NOFOLLOW_LINKS)) throw new IOException("Invalid layer entry");
                String rel = normalizeRel(romfs, p);
                if (generated.contains(rel)) continue;
                map.put(rel, original(folder, packDir, rel));
            }
        }
        // Also include any hidden original files backed up outside load/.
        if (present(backupRoot)) {
            try (Stream<Path> stream = Files.walk(backupRoot)) {
                Iterator<Path> it = stream.iterator();
                while (it.hasNext()) {
                    Path p = it.next();
                    if (p.equals(backupRoot) || Files.isDirectory(p, NOFOLLOW_LINKS)) continue;
                    String rel = normalizeRel(backupRoot, p);
                    if (CREATED_MANIFEST.equals(rel) || rel.endsWith(".tmp")) continue;
                    map.putIfAbsent(rel, p);
                }
            }
        }
        return map;
    }

    private String computeReceiptKey(SortedMap<String, Path> activePacks) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Path> e : activePacks.entrySet()) {
            Path romfs = e.getValue().resolve("romfs");
            long count = 0, total = 0, maxMtime = 0;
            try (Stream<Path> s = Files.walk(romfs)) {
                Iterator<Path> it = s.iterator();
                while (it.hasNext()) {
                    Path p = it.next();
                    if (!Files.isRegularFile(p, NOFOLLOW_LINKS)) continue;
                    count++;
                    total += Files.size(p);
                    maxMtime = Math.max(maxMtime, Files.getLastModifiedTime(p, NOFOLLOW_LINKS).toMillis());
                }
            }
            sb.append(e.getKey()).append('\t').append(count).append('\t').append(total).append('\t').append(maxMtime).append('\n');
        }
        return GameModFormats.sha256Hex(sb.toString());
    }

    void verify() throws IOException {
        SortedMap<String, Path> activePacks = mounted();
        if (activePacks.isEmpty()) return;

        // Build file maps & run full deterministic composer check.
        Map<String, Map<String, Path>> fileMaps = new LinkedHashMap<>();
        Set<String> managed = new HashSet<>();
        for (Map.Entry<String, Path> e : activePacks.entrySet()) {
            String folder = e.getKey();
            if (folder.startsWith(PREFIX)) managed.add(folder);
            fileMaps.put(folder, collectPackOriginalFiles(folder, e.getValue()));
        }
        GameModComposer.Plan plan = GameModComposer.compose(activePacks, fileMaps, managed);

        // Verify every generated/merged file matches the plan byte-for-byte.
        for (Map.Entry<String, Map<String, byte[]>> pe : plan.writes.entrySet()) {
            Path romfs = activePacks.get(pe.getKey()).resolve("romfs");
            for (Map.Entry<String, byte[]> fe : pe.getValue().entrySet()) {
                Path live = romfs.resolve(fe.getKey());
                byte[] expected = fe.getValue();
                if (!Files.isRegularFile(live, NOFOLLOW_LINKS)
                        || Files.size(live) != expected.length
                        || !Arrays.equals(Files.readAllBytes(live), expected)) {
                    throw new GameModAnalysis.Problem(GameModAnalysis.Kind.CONFLICT,
                            "Conflict: registry mismatch / " + fe.getKey());
                }
            }
        }
        // Verify hidden originals are truly absent from load/.
        for (Map.Entry<String, Set<String>> he : plan.hides.entrySet()) {
            Path romfs = activePacks.get(he.getKey()).resolve("romfs");
            for (String rel : he.getValue()) {
                if (present(romfs.resolve(rel))) {
                    throw new GameModAnalysis.Problem(GameModAnalysis.Kind.CONFLICT,
                            "Conflict: unhidden overlapping file / " + rel);
                }
            }
        }
        verifyDlcMirrors(activePacks);
    }

    private void backupOriginalIfNeeded(String folder, Path liveFile, String rel,
                                        Map<String, List<String>> newOrigLog) throws IOException {
        Path saved = originals.resolve(folder).resolve(rel);
        if (present(saved)) return;
        Files.createDirectories(saved.getParent());
        Path tmp = pending.resolve("original.tmp");
        Files.copy(liveFile, tmp, REPLACE_EXISTING);
        move(tmp, saved);
        newOrigLog.computeIfAbsent(folder, k -> new ArrayList<>()).add(rel);
    }

    private void publishWrites(String folder, Path romfs, Path newDir, Path oldDir) throws IOException {
        if (!present(newDir)) return;
        for (Path entry : children(newDir)) {
            Path dest = romfs.resolve(entry.getFileName());
            Path saved = oldDir.resolve(entry.getFileName());
            if (Files.isDirectory(entry, NOFOLLOW_LINKS)) {
                publishWrites(folder, dest, entry, saved);
            } else {
                if (present(dest)) move(dest, saved);
                move(entry, dest);
            }
        }
    }

    void change(List<String> names, boolean on) throws IOException {
        recover();
        SortedMap<String, Path> nextActive = mounted();
        Map<String, Path> allCurrent = new TreeMap<>(nextActive);
        Path from = on ? idle : active, to = on ? active : idle;
        for (String name : names) {
            Path pack = from.resolve(name);
            if (!Files.isDirectory(pack.resolve("romfs"), NOFOLLOW_LINKS) || present(to.resolve(name))) {
                throw new IOException("Package missing or duplicated");
            }
            allCurrent.put(name, pack);
            if (on) nextActive.put(name, pack);
            else nextActive.remove(name);
        }

        // Compute desired composition plan for the remaining/new active set.
        GameModStore.log("STEP", (on ? "Enabling: " : "Disabling: ") + String.join(", ", names));
        GameModStore.log("INFO", "Active set (" + nextActive.size() + "): "
                + (nextActive.isEmpty() ? "<stock>" : String.join(", ", nextActive.keySet())));
        Map<String, Map<String, Path>> fileMaps = new LinkedHashMap<>();
        Set<String> managed = new HashSet<>();
        for (Map.Entry<String, Path> e : nextActive.entrySet()) {
            String folder = e.getKey();
            if (folder.startsWith(PREFIX)) managed.add(folder);
            fileMaps.put(folder, collectPackOriginalFiles(folder, e.getValue()));
        }
        GameModComposer.Plan plan = GameModComposer.compose(nextActive, fileMaps, managed);
        if (!plan.isEmpty()) {
            int w = 0, h = 0;
            for (Map<String, byte[]> m : plan.writes.values()) w += m.size();
            for (Set<String> s : plan.hides.values()) h += s.size();
            GameModStore.log("OK", "Composition plan ready: " + w + " write(s), " + h + " relocated original(s)");
        } else {
            GameModStore.log("OK", "No overlapping files require rewriting");
        }

        Files.createDirectories(pending);
        Map<String, List<String>> newOrigLog = new LinkedHashMap<>();
        Map<String, Set<String>> newlyCreated = new LinkedHashMap<>();
        Map<String, Set<String>> nextManifests = new LinkedHashMap<>();
        try {
            for (String name : names) {
                Files.createDirectories(pending.resolve(on ? "off" : "on").resolve(name));
            }

            // Stage desired outputs for every active managed pack.
            for (Map.Entry<String, Path> e : nextActive.entrySet()) {
                String folder = e.getKey();
                if (!managed.contains(folder)) continue;
                Path romfs = e.getValue().resolve("romfs");
                Path backupRoot = originals.resolve(folder);
                Set<String> prevCreated = present(backupRoot) ? readCreatedManifest(backupRoot) : Collections.emptySet();
                Set<String> desiredCreated = plan.created.getOrDefault(folder, Collections.emptySet());
                Map<String, byte[]> desiredWrites = plan.writes.getOrDefault(folder, Collections.emptyMap());
                Set<String> desiredHides = plan.hides.getOrDefault(folder, Collections.emptySet());

                // 1. Back up and stage every file to be written or hidden.
                for (Map.Entry<String, byte[]> fe : desiredWrites.entrySet()) {
                    String rel = fe.getKey();
                    Path live = romfs.resolve(rel);
                    if (!desiredCreated.contains(rel) && present(live)) {
                        backupOriginalIfNeeded(folder, live, rel, newOrigLog);
                    }
                    Path staged = pending.resolve("new").resolve(folder).resolve(rel);
                    Files.createDirectories(staged.getParent());
                    Files.write(staged, fe.getValue(), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                    if (desiredCreated.contains(rel) && !present(live)) {
                        newlyCreated.computeIfAbsent(folder, k -> new LinkedHashSet<>()).add(rel);
                    }
                }
                for (String rel : desiredHides) {
                    Path live = romfs.resolve(rel);
                    if (present(live)) {
                        backupOriginalIfNeeded(folder, live, rel, newOrigLog);
                    }
                }

                // 2. Restore any previously backed-up original file that is no longer modified or hidden.
                if (present(backupRoot)) {
                    try (Stream<Path> s = Files.walk(backupRoot)) {
                        Iterator<Path> it = s.iterator();
                        while (it.hasNext()) {
                            Path b = it.next();
                            if (b.equals(backupRoot) || Files.isDirectory(b, NOFOLLOW_LINKS)) continue;
                            String rel = normalizeRel(backupRoot, b);
                            if (CREATED_MANIFEST.equals(rel) || rel.endsWith(".tmp")) continue;
                            if (!desiredWrites.containsKey(rel) && !desiredHides.contains(rel)) {
                                Path staged = pending.resolve("new").resolve(folder).resolve(rel);
                                Files.createDirectories(staged.getParent());
                                Files.copy(b, staged, REPLACE_EXISTING);
                            }
                        }
                    }
                }

                // 3. Track stale created files to delete after commit.
                for (String oldCreated : prevCreated) {
                    if (!desiredCreated.contains(oldCreated)) {
                        Path live = romfs.resolve(oldCreated);
                        if (present(live)) {
                            Path oldSlot = pending.resolve("old").resolve(folder).resolve(oldCreated);
                            Files.createDirectories(oldSlot.getParent());
                            move(live, oldSlot);
                        }
                    }
                }
                nextManifests.put(folder, desiredCreated);
            }

            // Stage full restoration for disabled packs.
            if (!on) {
                for (String name : names) {
                    Path romfs = allCurrent.get(name).resolve("romfs");
                    Path backupRoot = originals.resolve(name);
                    if (!present(backupRoot)) continue;
                    try (Stream<Path> s = Files.walk(backupRoot)) {
                        Iterator<Path> it = s.iterator();
                        while (it.hasNext()) {
                            Path b = it.next();
                            if (b.equals(backupRoot) || Files.isDirectory(b, NOFOLLOW_LINKS)) continue;
                            String rel = normalizeRel(backupRoot, b);
                            if (CREATED_MANIFEST.equals(rel) || rel.endsWith(".tmp")) continue;
                            if (!GameModComposer.isManagedResource(rel) || !Files.isRegularFile(b, NOFOLLOW_LINKS)) {
                                throw new IOException("Invalid registry backup: " + rel);
                            }
                            Path staged = pending.resolve("new").resolve(name).resolve(rel);
                            Files.createDirectories(staged.getParent());
                            Files.copy(b, staged, REPLACE_EXISTING);
                        }
                    }
                    // Move generated files into pending/old for rollback safety.
                    for (String genRel : readCreatedManifest(backupRoot)) {
                        Path live = romfs.resolve(genRel);
                        if (present(live)) {
                            Path oldSlot = pending.resolve("old").resolve(name).resolve(genRel);
                            Files.createDirectories(oldSlot.getParent());
                            move(live, oldSlot);
                        }
                    }
                }
            }

            // Write rollback logs for newly backed-up originals and newly created files.
            for (Map.Entry<String, List<String>> e : newOrigLog.entrySet()) {
                Path log = pending.resolve("new-orig").resolve(e.getKey());
                Files.createDirectories(log.getParent());
                Files.write(log, e.getValue(), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            }
            for (Map.Entry<String, Set<String>> e : newlyCreated.entrySet()) {
                Path log = pending.resolve("created").resolve(e.getKey());
                Files.createDirectories(log.getParent());
                Files.write(log, e.getValue(), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            }

            // Move hidden originals out of load/ into pending/old (recoverable if commit fails).
            for (Map.Entry<String, Set<String>> he : plan.hides.entrySet()) {
                String folder = he.getKey();
                Path romfs = allCurrent.get(folder).resolve("romfs");
                for (String rel : he.getValue()) {
                    Path live = romfs.resolve(rel);
                    if (present(live)) {
                        Path oldSlot = pending.resolve("old").resolve(folder).resolve(rel);
                        Files.createDirectories(oldSlot.getParent());
                        move(live, oldSlot);
                    }
                }
            }

            // Publish all staged writes atomically.
            for (Path dir : children(pending.resolve("new"))) {
                String folder = dir.getFileName().toString();
                publishWrites(folder, allCurrent.get(folder).resolve("romfs"), dir, pending.resolve("old").resolve(folder));
            }

            // Move switched pack directories.
            for (String name : names) move(from.resolve(name), to.resolve(name));

            // Commit manifests & clean up stale backups for disabled packs or un-modified files.
            for (Map.Entry<String, Set<String>> e : nextManifests.entrySet()) {
                String folder = e.getKey();
                Path backupRoot = originals.resolve(folder);
                Map<String, byte[]> writes = plan.writes.getOrDefault(folder, Collections.emptyMap());
                Set<String> hides = plan.hides.getOrDefault(folder, Collections.emptySet());
                if (present(backupRoot)) {
                    List<Path> toDelete = new ArrayList<>();
                    try (Stream<Path> s = Files.walk(backupRoot)) {
                        Iterator<Path> it = s.iterator();
                        while (it.hasNext()) {
                            Path b = it.next();
                            if (b.equals(backupRoot) || Files.isDirectory(b, NOFOLLOW_LINKS)) continue;
                            String rel = normalizeRel(backupRoot, b);
                            if (CREATED_MANIFEST.equals(rel)) continue;
                            if (!writes.containsKey(rel) && !hides.contains(rel)) toDelete.add(b);
                        }
                    }
                    for (Path p : toDelete) safeDelete(p);
                }
                if (!e.getValue().isEmpty() || present(backupRoot)) {
                    writeCreatedManifest(backupRoot, e.getValue());
                }
                if (present(backupRoot) && isEmptyTree(backupRoot)) GameModStore.removeTree(backupRoot);
            }
            if (!on) {
                for (String name : names) GameModStore.removeTree(originals.resolve(name));
            }

            // Update compose receipt cache (P2).
            Path receipt = mods.resolve(RECEIPT_FILE);
            SortedMap<String, Path> finalActive = mounted();
            if (finalActive.isEmpty()) safeDelete(receipt);
            else Files.write(receipt, computeReceiptKey(finalActive).getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);

            finish();
            int synced = syncDlcMirrors();
            if (synced > 0) {
                GameModStore.log("OK", "Synced DLC36 sprite mirror for " + synced + " pack(s)");
            }
            GameModStore.log("OK", "Transaction committed cleanly");
        } catch (IOException | RuntimeException e) {
            GameModStore.log("ERR", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            GameModStore.log("WARN", "Rolling back transaction to previous working state...");
            try { recover(); GameModStore.log("OK", "Rollback complete"); }
            catch (IOException e2) { e.addSuppressed(e2); GameModStore.log("ERR", "Rollback error: " + e2.getMessage()); }
            throw e;
        }
    }

    private int syncDlcMirrors() throws IOException {
        SortedMap<String, Path> activePacks = mounted();
        Map<String, Path> wanted = new TreeMap<>();
        for (Map.Entry<String, Path> e : activePacks.entrySet()) {
            Path dlcDir = e.getValue().resolve("romfs").resolve(DLC18_REL);
            if (Files.isDirectory(dlcDir, NOFOLLOW_LINKS)) {
                wanted.put(e.getKey(), dlcDir);
            }
        }
        Path dlcTitleDir = loadRoot.resolve(DLC18_TITLE);
        if (wanted.isEmpty() && !present(dlcTitleDir)) return 0;

        int removed = 0;
        if (present(dlcTitleDir)) {
            for (Path child : children(dlcTitleDir)) {
                String name = child.getFileName().toString();
                if (name.startsWith(PREFIX) && !wanted.containsKey(name)) {
                    GameModStore.removeTree(child);
                    removed++;
                }
            }
        }
        if (wanted.isEmpty()) {
            if (removed > 0) GameModStore.log("INFO", "Cleared DLC36 sprite mirror");
            return 0;
        }
        Files.createDirectories(dlcTitleDir);
        int synced = 0;
        for (Map.Entry<String, Path> e : wanted.entrySet()) {
            Path src = e.getValue();
            Path dst = dlcTitleDir.resolve(e.getKey()).resolve("romfs").resolve(DLC18_REL);
            mirrorDirectory(src, dst);
            synced++;
        }
        return synced;
    }

    private void mirrorDirectory(Path src, Path dst) throws IOException {
        Files.createDirectories(dst);
        Set<String> srcFiles = new LinkedHashSet<>();
        try (Stream<Path> s = Files.walk(src)) {
            Iterator<Path> it = s.iterator();
            while (it.hasNext()) {
                Path p = it.next();
                if (p.equals(src) || Files.isDirectory(p, NOFOLLOW_LINKS)) continue;
                if (!Files.isRegularFile(p, NOFOLLOW_LINKS)) throw new IOException("Invalid DLC18 entry");
                String rel = normalizeRel(src, p);
                srcFiles.add(rel);
                Path target = dst.resolve(rel);
                if (!filesEqual(p, target)) {
                    Files.createDirectories(target.getParent());
                    Path tmp = target.getParent().resolve("." + target.getFileName().toString() + ".dlc-tmp");
                    Files.copy(p, tmp, REPLACE_EXISTING);
                    moveReplace(tmp, target);
                }
            }
        }
        // Remove any stale files or empty subdirectories inside dst.
        List<Path> staleFiles = new ArrayList<>();
        List<Path> dirs = new ArrayList<>();
        try (Stream<Path> s = Files.walk(dst)) {
            Iterator<Path> it = s.iterator();
            while (it.hasNext()) {
                Path p = it.next();
                if (p.equals(dst)) continue;
                if (Files.isDirectory(p, NOFOLLOW_LINKS)) dirs.add(p);
                else if (!srcFiles.contains(normalizeRel(dst, p))) staleFiles.add(p);
            }
        }
        for (Path f : staleFiles) safeDelete(f);
        dirs.sort(Comparator.reverseOrder());
        for (Path d : dirs) {
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(d)) {
                if (!ds.iterator().hasNext()) safeDelete(d);
            }
        }
    }

    private void verifyDlcMirrors(SortedMap<String, Path> activePacks) throws IOException {
        Map<String, Path> wanted = new TreeMap<>();
        for (Map.Entry<String, Path> e : activePacks.entrySet()) {
            Path dlcDir = e.getValue().resolve("romfs").resolve(DLC18_REL);
            if (Files.isDirectory(dlcDir, NOFOLLOW_LINKS)) wanted.put(e.getKey(), dlcDir);
        }
        Path dlcTitleDir = loadRoot.resolve(DLC18_TITLE);
        if (present(dlcTitleDir)) {
            for (Path child : children(dlcTitleDir)) {
                String name = child.getFileName().toString();
                if (name.startsWith(PREFIX) && !wanted.containsKey(name)) {
                    throw new GameModAnalysis.Problem(GameModAnalysis.Kind.CONFLICT,
                            "Conflict: stale DLC36 mirror / " + name);
                }
            }
        }
        for (Map.Entry<String, Path> e : wanted.entrySet()) {
            Path src = e.getValue();
            Path dst = dlcTitleDir.resolve(e.getKey()).resolve("romfs").resolve(DLC18_REL);
            if (!Files.isDirectory(dst, NOFOLLOW_LINKS)) {
                throw new GameModAnalysis.Problem(GameModAnalysis.Kind.CONFLICT,
                        "Conflict: missing DLC36 mirror / " + e.getKey());
            }
            Set<String> srcFiles = new LinkedHashSet<>();
            try (Stream<Path> s = Files.walk(src)) {
                Iterator<Path> it = s.iterator();
                while (it.hasNext()) {
                    Path p = it.next();
                    if (p.equals(src) || Files.isDirectory(p, NOFOLLOW_LINKS)) continue;
                    String rel = normalizeRel(src, p);
                    srcFiles.add(rel);
                    if (!filesEqual(p, dst.resolve(rel))) {
                        throw new GameModAnalysis.Problem(GameModAnalysis.Kind.CONFLICT,
                                "Conflict: DLC36 mirror mismatch / " + DLC18_REL + "/" + rel);
                    }
                }
            }
            try (Stream<Path> s = Files.walk(dst)) {
                Iterator<Path> it = s.iterator();
                while (it.hasNext()) {
                    Path p = it.next();
                    if (p.equals(dst) || Files.isDirectory(p, NOFOLLOW_LINKS)) continue;
                    String rel = normalizeRel(dst, p);
                    if (!srcFiles.contains(rel)) {
                        throw new GameModAnalysis.Problem(GameModAnalysis.Kind.CONFLICT,
                                "Conflict: stale DLC36 mirror file / " + DLC18_REL + "/" + rel);
                    }
                }
            }
        }
    }

    private static boolean filesEqual(Path a, Path b) throws IOException {
        if (!Files.isRegularFile(a, NOFOLLOW_LINKS) || !Files.isRegularFile(b, NOFOLLOW_LINKS)) return false;
        long sa = Files.size(a);
        if (sa != Files.size(b)) return false;
        try (InputStream ia = new BufferedInputStream(Files.newInputStream(a, NOFOLLOW_LINKS), 65536);
             InputStream ib = new BufferedInputStream(Files.newInputStream(b, NOFOLLOW_LINKS), 65536)) {
            byte[] ba = new byte[65536], bb = new byte[65536];
            int ra;
            while ((ra = ia.read(ba)) != -1) {
                int off = 0;
                while (off < ra) {
                    int rb = ib.read(bb, off, ra - off);
                    if (rb == -1) return false;
                    off += rb;
                }
                for (int i = 0; i < ra; i++) {
                    if (ba[i] != bb[i]) return false;
                }
            }
            return ib.read() == -1;
        }
    }

    private static boolean isEmptyTree(Path dir) throws IOException {
        try (Stream<Path> s = Files.walk(dir)) {
            return s.noneMatch(p -> Files.isRegularFile(p, NOFOLLOW_LINKS));
        }
    }
}
