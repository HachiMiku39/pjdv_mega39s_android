package org.pjdv.android;

import android.content.res.AssetManager;
import android.util.Log;
import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Locale;
import java.nio.channels.*;

/** Called on a game session with its actual patched Program RomFS. */
public final class EdenEffectiveFonts {
    private static Path profile, candidate, work, snapshot;
    private static FileChannel lease;
    private static String language;
    private static AssetManager assets;
    private static volatile boolean applied;
    private static native void enableResolver(boolean on);
    private static native long selectSource(String relative);
    private static native int readSource(long offset, byte[] buffer, int start, int length);
    private EdenEffectiveFonts() {}

    public static synchronized void configure(File profileRoot,String locale,boolean requested) throws IOException {
        configure(profileRoot,locale,requested,null);
    }
    public static synchronized void configure(File profileRoot,String locale,boolean requested,AssetManager packaged) throws IOException {
        clear();
        assets=packaged;
        Path root=profileRoot.toPath().toRealPath();
        // A previously enabled managed addon must leave load/<id> before the core reads winning bytes.
        Path legacy=root.resolve("load").resolve(EdenStockFonts.TITLE).resolve(EdenStockFonts.ADDON);
        if (Files.isDirectory(EdenStockFonts.incoming(root).getParent(),LinkOption.NOFOLLOW_LINKS) ||
            Files.exists(legacy,LinkOption.NOFOLLOW_LINKS)) {
            EdenFontArchive.locked(root,()->{
                if (EdenStockFonts.ours(legacy)) EdenStockFonts.prepareBeforeBoot(root,false,locale,null);
                return null;
            });
        }
        candidate=EdenStockFonts.incoming(root);
        if (!requested || (assets==null && !Files.isDirectory(candidate,LinkOption.NOFOLLOW_LINKS))) return;
        language=normalLanguage(locale);
        if (language==null) return;
        work=candidate.getParent().resolve(".verified");
        Files.createDirectories(work);
        if (!work.toRealPath().equals(work)) throw new IOException("Invalid private font cache");
        profile=root;
        EdenFontArchive.locked(root,()->{cleanupAbandoned();return null;});
        enableResolver(true);
    }
    private static void cleanupAbandoned() throws IOException {
        try(DirectoryStream<Path> abandoned=Files.newDirectoryStream(work,"session-*")){
            for(Path dir:abandoned){
                if(!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS)) continue;
                try(FileChannel fc=FileChannel.open(dir.resolve(".lease"),StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS);FileLock lock=fc.tryLock()){
                    if(lock!=null) delete(dir);
                }catch(IOException | OverlappingFileLockException ignored){}
            }
        }
    }

    public static synchronized void clear() {
        enableResolver(false);
        applied=false;
        if(snapshot!=null) delete(snapshot);
        if(lease!=null)try{lease.close();}catch(IOException ignored){}
        lease=null;profile=null; snapshot=null; candidate=null; work=null; language=null; assets=null;
    }
    public static boolean isApplied(){return applied;}
    // Invoked by the native core only after it has successfully constructed the final RomFS.
    private static void mounted(){applied=true;}
    private static String normalLanguage(String locale) {
        switch(locale.replace('_','-').toLowerCase(Locale.ROOT)){
            case "ja": case "ja-jp": return "ja";
            case "ko": case "ko-kr": return "ko";
            case "en": case "en-us": case "en-gb": return "en";
            case "zh-cn": case "zh-sg": case "zh-hans": return "zh-Hans";
            case "zh-tw": case "zh-hk": case "zh-hant": return "zh-Hant";
            default: return null;
        }
    }
    private static synchronized String verifyWinning() {
        if(candidate==null || work==null) return null;
        try{return EdenFontArchive.locked(profile,EdenEffectiveFonts::verifySnapshot);}
        catch(IOException | RuntimeException failure){return null;}
    }
    private static String verifySnapshot() {
        Path stage=null;
        final long[] budget={256L<<20};
        ScopedGameFont.Sources sources=path->{
            long size=selectSource(path);
            if(size<0) throw new FileNotFoundException(path);
            if(size==0 || size>(64L<<20) || size>budget[0]) throw new IOException("Missing or invalid mounted font source");
            budget[0]-=size;
            return new InputStream() {
                long at=0;
                @Override public int read() throws IOException {
                    byte[] one=new byte[1];return read(one,0,1)<0?-1:one[0]&255;
                }
                @Override public int read(byte[] b,int off,int len)throws IOException {
                    if(len==0) return 0;
                    if(at==size) return -1;
                    int want=(int)Math.min(Math.min(size-at,len),65536);
                    if(readSource(at,b,off,want)!=want) throw new IOException("Incomplete mounted font source");
                    at+=want;return want;
                }
            };
        };
        try {
            if(snapshot!=null){
                ScopedGameFont.verify(snapshot,language,sources);
                return snapshot.resolve("romfs").toString();
            }
            stage=Files.createTempDirectory(work,"session-");
            lease=FileChannel.open(stage.resolve(".lease"),StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE);
            lease.lock();
            Path overlay=Files.createDirectory(stage.resolve("romfs"));
            Path index=candidate.resolve("pjdv-font.tsv");
            boolean verified=false;
            if(Files.isRegularFile(index,LinkOption.NOFOLLOW_LINKS) && Files.size(index)<=(512<<10)) {
                try {
                    ScopedGameFont.verifyCopy(candidate,language,sources,overlay);
                    Files.copy(index,stage.resolve("pjdv-font.tsv"));
                    verified=true;
                } catch(IOException mismatch) {
                    delete(overlay);
                    Files.createDirectory(overlay);
                    budget[0]=256L<<20;
                }
            }
            if(!verified) {
                if(assets==null) throw new IOException("No matching font package");
                try(InputStream recipe=assets.open("font-recipes/"+language+".pfnz")) {
                    GoogleFontRecipe.apply(recipe,language,sources,stage);
                }
                Log.i("PJDV-Font","Prepared bundled Google Sans recipe for "+language);
            }
            snapshot=stage;
            return overlay.toString();
        } catch(IOException | RuntimeException error) {
            Log.w("PJDV-Font","Keeping game font: "+error.getClass().getSimpleName()+": "+error.getMessage());
            if(stage!=null){
                delete(stage);
                if(lease!=null)try{lease.close();}catch(IOException ignored){}
                lease=null;
            }
            return null;
        }
    }
    private static void delete(Path dir) {
        try{EdenFontArchive.remove(dir);}catch(IOException ignored){}
    }
}
