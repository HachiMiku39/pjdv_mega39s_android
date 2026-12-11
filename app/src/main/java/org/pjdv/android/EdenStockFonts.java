package org.pjdv.android;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** Configures Eden's real per-title LayeredFS directory while emulation is stopped.
 * Only the locally generated, managed font addon moves between the two locations. */
public final class EdenStockFonts {
    public static final String ADDON = "0000 PJDV Scoped Font";
    public static final String TITLE = "0100F3100DA46000";
    private static final String OWNER = ".pjdv-font-owner";
    private static final byte[] ID = "org.pjdv.android/scoped-font/v1\n".getBytes(StandardCharsets.US_ASCII);
    private EdenStockFonts() {}

    public static Path incoming(Path edenRoot) { return edenRoot.resolve("PjdvFonts").resolve("ScopedFont"); }

    /** resolve the exact original resources including enabled Mods and DLC, excluding this add-on.
     * Returning false means the regular game/Mod font will be used. */
    public static synchronized boolean prepareBeforeBoot(Path edenRoot, boolean requested,
                                                         String language,ScopedGameFont.Sources sources) throws IOException {
        if (!Files.isDirectory(edenRoot,LinkOption.NOFOLLOW_LINKS)) return false;
        edenRoot=edenRoot.toRealPath();
        Path title=edenRoot.resolve("load").resolve(TITLE), active=title.resolve(ADDON), stored=incoming(edenRoot);
        if (!Files.exists(active,LinkOption.NOFOLLOW_LINKS) && !requested) return false;
        if (!Files.exists(active,LinkOption.NOFOLLOW_LINKS) && !Files.exists(stored,LinkOption.NOFOLLOW_LINKS)) return false;
        for (Path dir:new Path[]{edenRoot.resolve("load"), title, stored.getParent()}) {
            try { Files.createDirectory(dir); } catch (FileAlreadyExistsException ignored) { }
            if (!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS)) throw new IOException("Expected managed directory");
        }
        if (Files.exists(active,LinkOption.NOFOLLOW_LINKS)) {
            if (!ours(active)) throw new IOException("Font addon name already in use");
            if (Files.exists(stored,LinkOption.NOFOLLOW_LINKS)) throw new IOException("Two copies of the managed font addon");
            Files.move(active,stored,StandardCopyOption.ATOMIC_MOVE);
        }
        if (!requested || sources==null || !Files.isDirectory(stored,LinkOption.NOFOLLOW_LINKS)) return false;
        // A whole addon directory is exposed to the core. Never activate exefs, cheats or another guest namespace.
        Set<String> allowed=new HashSet<>(Arrays.asList("romfs","pjdv-font.tsv",OWNER));
        try (DirectoryStream<Path> entries=Files.newDirectoryStream(stored)) {
            for (Path p:entries) if (!allowed.contains(p.getFileName().toString())) return false;
        }
        try { ScopedGameFont.verify(stored,language,sources); }
        catch (IOException stale) { return false; }
        // Eden orders addon directories lexicographically, first matching file wins.
        try (DirectoryStream<Path> entries=Files.newDirectoryStream(title)) {
            for (Path p:entries) if (p.getFileName().toString().compareTo(ADDON)<0) return false;
        }
        Path marker=stored.resolve(OWNER);
        if (!Files.exists(marker,LinkOption.NOFOLLOW_LINKS))
            Files.write(marker,ID,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE);
        if (!ours(stored)) return false;
        Files.move(stored,active,StandardCopyOption.ATOMIC_MOVE);
        return true;
    }
    static boolean ours(Path path) throws IOException {
        Path file=path.resolve(OWNER);
        return Files.isDirectory(path,LinkOption.NOFOLLOW_LINKS) &&
               Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS) && Files.size(file)==ID.length &&
               Arrays.equals(Files.readAllBytes(file),ID);
    }
}
