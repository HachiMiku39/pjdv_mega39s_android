package org.pjdv.android;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.zip.*;

/** Data-only Switch LayeredFS packages. Stage on the same volume as the final mount. */
public final class GameModStore {
    public static final String TITLE = "0100F3100DA46000";
    private static final String PREFIX = "PJDV Mod - ";
    private static final long RESERVE = 128L << 20;
    private static final long LIMIT = 64L << 30;

    private final Path root, disabled, mounts;

    public GameModStore(Path coreRoot) {
        root = coreRoot;
        disabled = root.resolve("PjdvMods/disabled");
        mounts = root.resolve("load").resolve(TITLE);
    }

    @FunctionalInterface interface LogSink { void log(String level, String message); }
    private static final ThreadLocal<LogSink> LOG_SINK = new ThreadLocal<>();

    static void withLogSink(LogSink sink, ThrowingRun task) throws IOException {
        LogSink prev = LOG_SINK.get();
        LOG_SINK.set(sink);
        try { task.run(); }
        finally {
            if (prev == null) LOG_SINK.remove();
            else LOG_SINK.set(prev);
        }
    }

    @FunctionalInterface interface ThrowingRun { void run() throws IOException; }

    static void log(String level, String message) {
        LogSink sink = LOG_SINK.get();
        if (sink != null) sink.log(level, message);
    }

    public static final class Item {
        public final String name;
        public final boolean enabled;
        public final int fileCount;
        public final long totalBytes;
        public final String category;

        Item(String name, boolean enabled, int fileCount, long totalBytes, String category) {
            this.name = name;
            this.enabled = enabled;
            this.fileCount = fileCount;
            this.totalBytes = totalBytes;
            this.category = category;
        }
    }

    public static final class VerifyReport {
        public final int total;
        public final int enabled;
        public final List<String> issues;

        VerifyReport(int total, int enabled, List<String> issues) {
            this.total = total;
            this.enabled = enabled;
            this.issues = Collections.unmodifiableList(issues);
        }

        public boolean ok() { return issues.isEmpty(); }
    }

    private static String label(String value) throws IOException {
        String name = value.trim().replaceFirst("(?i)\\.(?:zip|rar)$", "").trim();
        if (name.isEmpty() || name.startsWith(".") || name.length() > 96
                || name.matches(".*[\\\\/:\\p{Cntrl}].*")) throw new IOException("Invalid package name");
        return name;
    }

    static void recover(Path home) throws IOException {
        synchronized (GameModStore.class) { new GameModLayers(home).recover(); }
    }

    public List<Item> list() throws IOException {
        synchronized (GameModStore.class) {
            recover(root);
            return listCurrent();
        }
    }

    private List<Item> listCurrent() throws IOException {
        List<Item> items = new ArrayList<>();
        for (Path parent : new Path[]{disabled, mounts}) {
            if (!Files.isDirectory(parent)) continue;
            try (DirectoryStream<Path> paths = Files.newDirectoryStream(parent, PREFIX + "*")) {
                for (Path path : paths) {
                    Path romfs = path.resolve("romfs");
                    if (Files.isDirectory(romfs)) {
                        items.add(inspectItem(path.getFileName().toString().substring(PREFIX.length()),
                                parent.equals(mounts), romfs));
                    }
                }
            }
        }
        items.sort(Comparator.comparing(i -> i.name, String.CASE_INSENSITIVE_ORDER));
        return items;
    }

    private static Item inspectItem(String name, boolean enabled, Path romfs) {
        final int[] count = {0};
        final long[] bytes = {0};
        final boolean[] hasSong = {false}, hasModule = {false}, hasFont = {false}, hasUi = {false};
        try {
            Files.walkFileTree(romfs, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (attrs.isRegularFile()) {
                        count[0]++;
                        bytes[0] += attrs.size();
                        String rel = romfs.relativize(file).toString().toLowerCase(Locale.ROOT);
                        if (rel.contains("pv_db") || rel.contains("script/") || rel.contains("sound/song")) hasSong[0] = true;
                        else if (rel.contains("objset/") || rel.contains("mod_") || rel.contains("gm_module")) hasModule[0] = true;
                        else if (rel.contains("font")) hasFont[0] = true;
                        else if (rel.contains("2d/") || rel.contains("spr_")) hasUi[0] = true;
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
        }
        String category = hasSong[0] ? "song" : hasModule[0] ? "module" : hasFont[0] ? "font" : hasUi[0] ? "ui" : "pack";
        return new Item(name, enabled, count[0], bytes[0], category);
    }

    @FunctionalInterface interface Opener { InputStream open() throws IOException; }
    @FunctionalInterface interface Visitor {
        void file(String relative, boolean directory, long size, long crc, Opener opener) throws IOException;
    }
    @FunctionalInterface interface Contents { void visit(Visitor visitor) throws IOException; }

    public String install(String name, InputStream input) throws IOException {
        return installArchive(name, input, null);
    }

    String installArchive(String name, File file) throws IOException {
        return installArchive(name, new FileInputStream(file), file);
    }

    String installArchive(String name, InputStream input, File seekable) throws IOException {
        try (BufferedInputStream buffered = new BufferedInputStream(input, 64 * 1024)) {
            if (GameModArchive.isRar(buffered)) {
                return install(name, visitor -> GameModArchive.visit(buffered, visitor), true);
            }
            if (seekable != null) {
                ZipFile zip = null;
                try { zip = new ZipFile(seekable); }
                catch (FileNotFoundException unavailable) { /* Provider has no reopenable file. */ }
                if (zip != null) try (ZipFile owned = zip) { return installZip(name, owned); }
            }
            try (ZipInputStream zip = new ZipInputStream(buffered)) {
                return install(name, visitor -> {
                    ZipEntry entry;
                    while ((entry = zip.getNextEntry()) != null) {
                        // Reading to the end verifies the ZIP CRC and accounts for discarded stream entries.
                        visitor.file(entry.getName(), entry.isDirectory(), entry.getSize(), entry.getCrc(), () -> new FilterInputStream(zip) {
                            @Override public void close() { /* owned by the outer ZIP stream */ }
                        });
                    }
                }, true);
            }
        }
    }

    String installZip(String name, ZipFile zip) throws IOException {
        GameModAnalysis.inspect(zip).requireLayer();
        return install(name, visitor -> {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                visitor.file(entry.getName(), entry.isDirectory(), entry.getSize(), entry.getCrc(), () -> zip.getInputStream(entry));
            }
        }, false);
    }

    public String installDirectory(String name, Path source) throws IOException {
        if (!Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Select a regular Mod directory");
        Path base = source.toRealPath();
        Path dest = Files.exists(root) ? root.toRealPath() : root.toAbsolutePath().normalize();
        if (base.startsWith(dest) || dest.startsWith(base)) throw new IOException("Cannot import a directory containing the Mod store");
        GameModAnalysis.inspect(base).requireLayer();
        String prefix = GameModAnalysis.containerPrefix(base.getFileName().toString());
        return install(name, visitor -> Files.walkFileTree(base, new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes a) throws IOException {
                if (!path.equals(base)) visitor.file(prefix + base.relativize(path).toString(), true, 0, -1, null);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path path, BasicFileAttributes a) throws IOException {
                if (!a.isRegularFile()) throw new IOException("Special file in Mod directory");
                visitor.file(prefix + base.relativize(path).toString(), false, a.size(), -1, () -> Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS));
                return FileVisitResult.CONTINUE;
            }
        }), false);
    }

    /**
     * Converts a raw PC movie-only song folder natively inside the app using GameProgram/game.romfs
     * and Android's hardware MediaCodec (VP9->H.264), then stages it as a Switch LayeredFS Mod.
     */
    String installPcSongDirectory(String rawName, Path sourceDir, Path gameRomFs,
                                  GameModPcSongConverter.VideoConverter video) throws IOException {
        synchronized (GameModStore.class) {
            String name = label(rawName);
            log("STEP", "Validating PC song package: " + name);
            for (Item item : list()) if (item.name.equalsIgnoreCase(name)) {
                log("ERR", "Already installed: " + item.name);
                throw new GameModAnalysis.Problem(GameModAnalysis.Kind.CONFLICT, "Already installed: " + item.name);
            }
            if (!Files.isRegularFile(gameRomFs, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Missing base game.romfs (import the game first)");
            }
            Files.createDirectories(disabled);
            try (DirectoryStream<Path> stale = Files.newDirectoryStream(disabled.getParent(), ".import-*")) {
                for (Path path : stale) removeTree(path);
            }
            Path stage = Files.createTempDirectory(disabled.getParent(), ".import-pc-");
            try (RomFsReader reader = new RomFsReader(gameRomFs)) {
                Path outRomfs = stage.resolve("romfs");
                Files.createDirectories(outRomfs);
                int count = GameModPcSongConverter.convert(sourceDir, reader.asLookup(), outRomfs, video);
                Files.move(stage, disabled.resolve(PREFIX + name), StandardCopyOption.ATOMIC_MOVE);
                new GameModLayers(root).forget(PREFIX + name);
                log("OK", "Staged converted PC song pack: " + name + " (" + count + " song(s))");
                return name;
            } finally {
                removeTree(stage);
            }
        }
    }

    /** Extracts a raw PC song archive/tree into a temporary directory, converts it natively, and deletes the temp copy. */
    String installPcSongContents(String rawName, Contents contents, Path gameRomFs,
                                 GameModPcSongConverter.VideoConverter video) throws IOException {
        synchronized (GameModStore.class) {
            String name = label(rawName);
            Files.createDirectories(disabled);
            Path tmpSrc = Files.createTempDirectory(disabled.getParent(), ".pc-src-");
            try {
                log("STEP", "Extracting PC song package for native conversion: " + name);
                byte[] buf = new byte[64 * 1024];
                int[] extracted = {0};
                contents.visit((key, dir, size, crc, opener) -> {
                    if (dir) return;
                    String norm = key.replace('\\', '/');
                    if (norm.contains("__MACOSX/") || norm.startsWith("._") || norm.contains("/._") || norm.endsWith(".DS_Store")) return;
                    if (norm.startsWith("/") || norm.contains("..")) throw new IOException("Invalid PC Mod path: " + norm);
                    if (!norm.startsWith("rom/") && !norm.contains("/rom/")) return;
                    if (norm.contains("/photo_print/") || norm.startsWith("rom/photo_print/")) return;
                    if (norm.endsWith(".bak") || norm.endsWith("未汉化.txt") || norm.endsWith("/lyrics.txt")) return;
                    Path target = tmpSrc.resolve(norm);
                    Files.createDirectories(target.getParent());
                    try (InputStream in = opener.open();
                         OutputStream out = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW)) {
                        for (int n; (n = in.read(buf)) != -1; ) out.write(buf, 0, n);
                    }
                    extracted[0]++;
                    if (extracted[0] <= 5 || extracted[0] % 25 == 0) {
                        log("INFO", "Extract: " + norm);
                    }
                });
                log("OK", "Extracted " + extracted[0] + " PC asset(s)");
                return installPcSongDirectory(name, tmpSrc, gameRomFs, video);
            } finally {
                removeTree(tmpSrc);
            }
        }
    }

    String install(String rawName, Contents contents, boolean drain) throws IOException {
        synchronized (GameModStore.class) {
            String name = label(rawName);
            log("STEP", "Validating package: " + name);
            for (Item item : list()) if (item.name.equalsIgnoreCase(name)) {
                log("ERR", "Already installed: " + item.name);
                throw new GameModAnalysis.Problem(GameModAnalysis.Kind.CONFLICT, "Already installed: " + item.name);
            }
            Files.createDirectories(disabled);
            try (DirectoryStream<Path> stale = Files.newDirectoryStream(disabled.getParent(), ".import-*")) {
                for (Path path : stale) removeTree(path);
            }
            Path stage = Files.createTempDirectory(disabled.getParent(), ".import-");
            int[] fileCount = {0};
            try {
                GameModAnalysis.Scan scan = new GameModAnalysis.Scan();
                long[] total = {0}, written = {0}, nextSpaceCheck = {0};
                byte[] buffer = new byte[64 * 1024];
                contents.visit((key, dir, size, crc, opener) -> {
                    String relative = scan.add(key, dir, size);
                    if (dir && !drain) return;
                    boolean config = !dir && GameModAnalysis.config(key);
                    if (relative == null && !drain && !config) return;
                    Path target = relative == null ? null : stage.resolve("romfs").resolve(relative);
                    if (target != null) {
                        Files.createDirectories(target.getParent());
                        fileCount[0]++;
                        if (fileCount[0] <= 8 || fileCount[0] % 25 == 0) {
                            log("INFO", "Extract: " + relative);
                        }
                    }
                    ByteArrayOutputStream metadata = config ? new ByteArrayOutputStream() : null;
                    long read = 0; CRC32 checksum = new CRC32();
                    try (InputStream input = opener.open();
                         OutputStream output = target == null ? null : Files.newOutputStream(target, StandardOpenOption.CREATE_NEW)) {
                        for (int n; (n = input.read(buffer)) != -1; ) {
                            if (dir) throw new IOException("Invalid archive directory");
                            total[0] += n; read += n;
                            if (size >= 0 && read > size) throw new IOException("Invalid Mod entry size");
                            if (total[0] > LIMIT) throw new IOException("Mod exceeds import limit");
                            if (output != null) {
                                if (written[0] >= nextSpaceCheck[0]) {
                                    long spare = stage.toFile().getUsableSpace() - RESERVE;
                                    if (spare < n) throw new IOException("Insufficient space for Mod resources");
                                    nextSpaceCheck[0] = written[0] + Math.min(8L << 20, spare);
                                }
                                written[0] += n;
                            }
                            if (config) {
                                if (read > GameModAnalysis.MAX_CONFIG) throw new IOException("Mod config exceeds limit");
                                metadata.write(buffer, 0, n);
                            }
                            if (crc >= 0) checksum.update(buffer, 0, n);
                            if (output != null) output.write(buffer, 0, n);
                        }
                    }
                    if ((size >= 0 && size != read) || (crc >= 0 && crc != checksum.getValue())) throw new IOException("Incomplete or corrupt Mod resource");
                    if (config) scan.config(key, metadata.toByteArray());
                });
                scan.finish().requireLayer();
                log("OK", String.format(Locale.ROOT, "Extracted %d file(s) (%.2f MB)", fileCount[0], written[0] / (1024.0 * 1024.0)));
                Files.move(stage, disabled.resolve(PREFIX + name), StandardCopyOption.ATOMIC_MOVE);
                new GameModLayers(root).forget(PREFIX + name);
                log("OK", "Staged package: " + name);
                return name;
            } finally { removeTree(stage); }
        }
    }

    public void enable(String name, boolean on) throws IOException {
        synchronized (GameModStore.class) {
            new GameModLayers(root).change(Collections.singletonList(PREFIX + label(name)), on);
        }
    }

    public void delete(String name) throws IOException {
        synchronized (GameModStore.class) {
            recover(root);
            String folder=PREFIX+label(name);
            if(Files.exists(mounts.resolve(folder),LinkOption.NOFOLLOW_LINKS))enable(name,false);
            if(!Files.exists(disabled.resolve(folder),LinkOption.NOFOLLOW_LINKS))throw new IOException("Package missing");
            removeTree(disabled.resolve(folder));
            new GameModLayers(root).forget(folder);
        }
    }

    public int disableAll() throws IOException {
        synchronized (GameModStore.class) {
            recover(root);
            if(!Files.isDirectory(mounts))return 0;
            List<String> names=new ArrayList<>();
            try(DirectoryStream<Path> active=Files.newDirectoryStream(mounts,PREFIX+"*")){
                for(Path path:active)if(Files.isDirectory(path.resolve("romfs"),LinkOption.NOFOLLOW_LINKS))
                    names.add(path.getFileName().toString());
            }
            if(!names.isEmpty())new GameModLayers(root).change(names,false);
            return names.size();
        }
    }

    public VerifyReport verifyAll() throws IOException {
        synchronized (GameModStore.class) {
            List<Item> items=list();
            List<String> issues=new ArrayList<>();
            int enabledCount=0;
            for(Item item:items){
                if(item.fileCount==0)issues.add(item.name+": empty romfs");
                if(item.enabled)enabledCount++;
            }
            try {
                log("STEP", "Checking " + enabledCount + " mounted Mod layer(s)...");
                new GameModLayers(root).verify();
                log("OK", "Integrity check passed (" + items.size() + " installed, " + enabledCount + " enabled)");
            } catch (GameModAnalysis.Problem e) {
                log("ERR", e.getMessage());
                issues.add(e.getMessage());
            }
            return new VerifyReport(items.size(),enabledCount,issues);
        }
    }

    static void removeTree(Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            try (DirectoryStream<Path> children = Files.newDirectoryStream(path)) {
                for (Path child : children) removeTree(child);
            }
        }
        Files.delete(path);
    }
}
