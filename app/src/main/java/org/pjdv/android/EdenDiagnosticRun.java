package org.pjdv.android;

import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.UUID;

/** Per-process Eden filesystem. No ordinary save or writable profile is aliased.
 * Close only after the isolated native runtime has stopped and relinquished its root. */
public final class EdenDiagnosticRun implements Closeable {
    public final File root;
    private final Closeable lease;
    private boolean closed;
    private EdenDiagnosticRun(Path root,Closeable lease) { this.root=root.toFile(); this.lease=lease; }
    public File getRoot() { return root; }

    /** The normal game must hold the same lock through native shutdown so its saves
     * cannot change halfway through a test snapshot. A killed process drops the lock. */
    public static Closeable acquireOrdinary(File edenRoot) throws IOException {
        Path dir=edenRoot.toPath().toAbsolutePath().normalize();
        Files.createDirectories(dir);
        if (!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS)) throw new IOException("Untrusted root");
        FileChannel channel=FileChannel.open(dir.resolve(".m39-session.lock"),StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS);
        try {
            FileLock lock=channel.tryLock();
            if (lock==null) throw new IOException("Another game session is active");
            GameModStore.recover(dir);
            return channel;
        } catch (OverlappingFileLockException e) { channel.close(); throw new IOException("Game session busy",e); }
        catch (IOException | RuntimeException e) { channel.close(); throw e; }
    }
    static EdenDiagnosticRun prepare(File edenRoot,FileChannel xci,Path verifiedMain) throws IOException {
        return prepare(edenRoot,xci,verifiedMain,true);
    }
    static EdenDiagnosticRun prepare(File edenRoot,FileChannel xci,Path verifiedMain,
                                     boolean usePlayerProfile) throws IOException {
        Closeable lease=acquireOrdinary(edenRoot); Path root=null;
        try {
            Path normal=edenRoot.toPath().toRealPath();
            M39JudgePatch.verify(xci,verifiedMain);
            Path tests=normal.resolveSibling("EdenM39AutoPlay");
            Files.createDirectories(tests);
            if (!Files.isDirectory(tests,LinkOption.NOFOLLOW_LINKS)) throw new IOException("Untrusted scratch");
            try (DirectoryStream<Path> previous=Files.newDirectoryStream(tests)) {
                for (Path path:previous) {
                    try { UUID.fromString(path.getFileName().toString()); }
                    catch (IllegalArgumentException ignored) { continue; }
                    removeTree(path);
                }
            }
            root=Files.createDirectory(tests.resolve(UUID.randomUUID().toString()));
            copyPrivate(normal,root,"keys/prod.keys",true);
            copyPrivate(normal,root,"keys/title.keys",false);
            // The benchmark starts from the packaged clean profile, never from player progress.
            if (usePlayerProfile) {
                copyPrivate(normal,root,"nand/user/save",false);
                copyPrivate(normal,root,"nand/user/saveMeta",false);
                copyPrivate(normal,root,"nand/system/save",false);
            }
            // Firmware and installed title updates are immutable content. Keep the
            // name tables private; link just regular .nca payloads under Contents.
            linkContent(normal,root,"nand/system/Contents");
            linkContent(normal,root,"nand/user/Contents");
            if (usePlayerProfile) includeDataOnlyMods(normal,root);
            M39JudgePatch.write(root);
            Files.write(root.resolve(".pjdv-autoplay-v1"),new byte[]{1},StandardOpenOption.CREATE_NEW);
            return new EdenDiagnosticRun(root,lease);
        } catch (IOException | RuntimeException e) {
            try { if(root!=null) removeTree(root); } catch (IOException cleanup) {e.addSuppressed(cleanup);}
            finally { lease.close(); }
            throw e;
        }
    }
    private static void includeDataOnlyMods(Path normal,Path root) throws IOException {
        Path title=normal.resolve("load").resolve(EdenStockFonts.TITLE);
        if(Files.exists(title,LinkOption.NOFOLLOW_LINKS)) {
            if(!title.toRealPath().equals(title)) throw new IOException("Unsafe game Mod root");
            Path dest=root.resolve("load").resolve(EdenStockFonts.TITLE);
            try(DirectoryStream<Path> dirs=Files.newDirectoryStream(title)) {
                for(Path mod:dirs) {
                    String name=mod.getFileName().toString();
                    if(!Files.isDirectory(mod,LinkOption.NOFOLLOW_LINKS) || name.equals(EdenStockFonts.ADDON) ||
                       name.equals("M39 Diagnostic AutoPlay")) continue;
                    // Import the same data-only addons that the regular profile enables by presence.
                    // A mixed addon is excluded completely rather than silently dropping its executable portion.
                    if(!dataOnly(mod)) continue;
                    Path to=dest.resolve(name).resolve("romfs");
                    Files.createDirectories(to.getParent());
                    linkReadOnlyData(mod.resolve("romfs"),to);
                }
            }
        }
        Path fonts=EdenStockFonts.incoming(normal);
        if(Files.isDirectory(fonts,LinkOption.NOFOLLOW_LINKS) && fonts.toRealPath().equals(fonts)) {
            Path copy=EdenStockFonts.incoming(root); Files.createDirectories(copy.getParent());
            linkReadOnlyData(fonts,copy); // resolver re-checks against the effective diagnostic Mod stack
        }
    }
    private static boolean dataOnly(Path mod)throws IOException {
        boolean hasRomfs=false;
        try(DirectoryStream<Path> children=Files.newDirectoryStream(mod)) {
            for(Path p:children) {
                String name=p.getFileName().toString();
                if(name.equals("romfs") && Files.isDirectory(p,LinkOption.NOFOLLOW_LINKS)) hasRomfs=true;
                else if(!Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)) return false;
            }
        }
        return hasRomfs;
    }
    private static void linkReadOnlyData(Path src,Path dest)throws IOException {
        Files.walkFileTree(src,new SimpleFileVisitor<Path>() {
            int entries;
            @Override public FileVisitResult preVisitDirectory(Path dir,BasicFileAttributes a)throws IOException {
                if(++entries>65536 || src.relativize(dir).getNameCount()>32) throw new IOException("Large Mod directory");
                Files.createDirectory(dest.resolve(src.relativize(dir))); return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path f,BasicFileAttributes a)throws IOException {
                if(!a.isRegularFile() || ++entries>65536) throw new IOException("Unsupported linked Mod data");
                linkOrCopy(f,dest.resolve(src.relativize(f)),a.size()); return FileVisitResult.CONTINUE;
            }
        });
    }
    private static void linkOrCopy(Path source,Path destination,long bytes)throws IOException {
        try { Files.createLink(destination,source); return; }
        catch(FileAlreadyExistsException conflict) { throw conflict; }
        catch(IOException | UnsupportedOperationException restricted) {
            // Some Android kernels deny hard links across SELinux-labelled directories.
        }
        copyAtomic(source,destination,bytes);
    }
    static void copyAtomic(Path source,Path destination,long bytes)throws IOException {
        final long reserve=128L<<20;
        long available=destination.getParent().toFile().getUsableSpace();
        if(bytes<0 || available<reserve || bytes>available-reserve) throw new IOException("Not enough storage for isolated Mod data");
        Path part=Files.createTempFile(destination.getParent(),".copy-",".part");
        try {
            byte[] buffer=new byte[256*1024];
            long written=0;
            try(InputStream in=Files.newInputStream(source,LinkOption.NOFOLLOW_LINKS);
                OutputStream out=Files.newOutputStream(part,StandardOpenOption.WRITE,StandardOpenOption.TRUNCATE_EXISTING)) {
                for(int n;(n=in.read(buffer))!=-1;) {
                    if(n>bytes-written) throw new IOException("Mod or content file changed while copying");
                    if((written & ((16L<<20)-1))<buffer.length && destination.getParent().toFile().getUsableSpace()<reserve)
                        throw new IOException("Storage exhausted during isolated Mod copy");
                    out.write(buffer,0,n); written+=n;
                }
            }
            if(written!=bytes) throw new IOException("Incomplete test data copy");
            Files.move(part,destination,StandardCopyOption.ATOMIC_MOVE);
        } finally { Files.deleteIfExists(part); }
    }
    private static void copyPrivate(Path normal,Path root,String name,boolean required) throws IOException {
        Path src=normal.resolve(name), dst=root.resolve(name);
        if(!Files.exists(src,LinkOption.NOFOLLOW_LINKS) && !required) return;
        if(!src.toRealPath().equals(src)) throw new IOException("Unexpected linked save or key");
        Files.createDirectories(dst.getParent());
        copyTree(src,dst,false);
    }
    private static void linkContent(Path normal,Path root,String name) throws IOException {
        Path src=normal.resolve(name), dst=root.resolve(name);
        if(!Files.exists(src,LinkOption.NOFOLLOW_LINKS)) return;
        if(!src.toRealPath().equals(src)) throw new IOException("Unexpected linked content root");
        Files.createDirectories(dst.getParent());
        copyTree(src,dst,true);
    }
    private static void copyTree(Path src,Path dst,boolean content) throws IOException {
        Files.walkFileTree(src,new SimpleFileVisitor<Path>() {
            final byte[] buffer=new byte[65536]; long copied; int entries;
            void count(Path p) throws IOException {
                if(++entries>32768 || src.relativize(p).getNameCount()>32) throw new IOException("Tree exceeds test budget");
            }
            @Override public FileVisitResult preVisitDirectory(Path dir,BasicFileAttributes a) throws IOException {
                count(dir); Files.createDirectory(dst.resolve(src.relativize(dir))); return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path f,BasicFileAttributes attrs) throws IOException {
                count(f); if(!attrs.isRegularFile()) throw new IOException("Unexpected linked save/content entry");
                Path to=dst.resolve(src.relativize(f)); String n=f.getFileName().toString();
                boolean nca=n.matches("(?i)[a-f0-9]{32}\\.(cnmt\\.)?nca") ||
                    (n.matches("[0-9A-Fa-f]{2}") && f.getParent().getFileName().toString().matches("(?i)[a-f0-9]{32}\\.(cnmt\\.)?nca"));
                if(content && nca) linkOrCopy(f,to,attrs.size());
                else {
                    final long limit=512L<<20;
                    if(attrs.size()>limit-copied) throw new IOException("Snapshot exceeds available test budget");
                    try(InputStream in=Files.newInputStream(f,LinkOption.NOFOLLOW_LINKS);
                        OutputStream out=Files.newOutputStream(to,StandardOpenOption.CREATE_NEW)) {
                        for(int k;(k=in.read(buffer))!=-1;) {
                            copied+=k; if(copied>limit) throw new IOException("Save grew during snapshot");
                            out.write(buffer,0,k);
                        }
                    }
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }
    private static void removeTree(Path path) throws IOException {
        Files.walkFileTree(path,new SimpleFileVisitor<Path>() {
            @Override public FileVisitResult visitFile(Path f,BasicFileAttributes a) throws IOException {
                Files.delete(f); return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path dir,IOException failure) throws IOException {
                if(failure!=null) throw failure;
                Files.delete(dir); return FileVisitResult.CONTINUE;
            }
        });
    }
    @Override public synchronized void close() throws IOException {
        if(closed) return; closed=true;
        try { removeTree(root.toPath()); } finally { lease.close(); }
    }
}
