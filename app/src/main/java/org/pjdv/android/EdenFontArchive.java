package org.pjdv.android;

import java.io.*;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.zip.*;

/** Stages and verifies only the scoped font assets. Effective-source hashes are checked again by the live core. */
public final class EdenFontArchive {
    private static final long LIMIT=256L<<20, MEMBER=64L<<20;
    private static final Set<String> LANGS=new HashSet<>(Arrays.asList("ja","en","zh-Hans","zh-Hant","ko"));
    private EdenFontArchive() {}
    interface Checked<T> { T run() throws IOException; }

    static synchronized <T> T locked(Path root,Checked<T> action) throws IOException {
        Path area=EdenStockFonts.incoming(root).getParent();
        Files.createDirectories(area);
        if(!area.toRealPath().equals(area.toAbsolutePath().normalize())) throw new IOException("Invalid font area");
        try(FileChannel channel=FileChannel.open(area.resolve(".install-lock"),StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS);FileLock lock=channel.lock()){
            Path active=area.resolve("ScopedFont"), old=area.resolve(".previous-install");
            if(Files.exists(old,LinkOption.NOFOLLOW_LINKS)){
                requirePackage(old);
                if(!Files.exists(active,LinkOption.NOFOLLOW_LINKS))
                    Files.move(old,active,StandardCopyOption.ATOMIC_MOVE);
                else {requirePackage(active);remove(old);}
            }
            return action.run();
        }
    }
    public static String install(File profileRoot,InputStream archive) throws IOException {
        Path root=profileRoot.toPath().toRealPath(), target=EdenStockFonts.incoming(root);
        return locked(root,()->{
            Path stage=Files.createTempDirectory(target.getParent(),".font-import-");
            Path old=target.resolveSibling(".previous-install");
            try {
                extract(archive,stage);
                String language=requirePackage(stage);
                if(Files.exists(target,LinkOption.NOFOLLOW_LINKS)){
                    requirePackage(target);Files.move(target,old,StandardCopyOption.ATOMIC_MOVE);
                }
                try {Files.move(stage,target,StandardCopyOption.ATOMIC_MOVE);}
                catch(IOException error){
                    if(Files.exists(old))Files.move(old,target,StandardCopyOption.ATOMIC_MOVE);
                    throw error;
                }
                if(Files.exists(old)) remove(old);
                return language;
            } finally {if(Files.exists(stage)) remove(stage);}
        });
    }
    private static String requirePackage(Path dir) throws IOException {
        if(!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS)) throw new IOException("Expected a font directory");
        try(DirectoryStream<Path> files=Files.newDirectoryStream(dir)){
            for(Path f:files)if(!Arrays.asList("romfs","pjdv-font.tsv",".pjdv-font-owner").contains(f.getFileName().toString()))
                throw new IOException("Unexpected font package entry");
        }
        Path manifest=dir.resolve("pjdv-font.tsv");
        if(!Files.isRegularFile(manifest,LinkOption.NOFOLLOW_LINKS) || Files.size(manifest)>(512<<10))
            throw new IOException("Missing scoped font manifest");
        List<String> rows=Files.readAllLines(manifest,StandardCharsets.UTF_8);
        if(rows.size()<2 || !LANGS.contains(rows.get(1))) throw new IOException("Unsupported font language");
        ScopedGameFont.verifyPackage(dir,rows.get(1));
        return rows.get(1);
    }
    private static void extract(InputStream input,Path stage) throws IOException {
        int count=0;long total=0;byte[] buf=new byte[65536];String prefix=null;
        Set<String> names=new HashSet<>();
        try(ZipInputStream zip=new ZipInputStream(input)){
            for(ZipEntry entry;(entry=zip.getNextEntry())!=null;){
                String raw=entry.getName();
                if(++count>4096 || raw.length()>320 || raw.startsWith("/") || raw.contains("\\") || raw.contains(":"))
                    throw new IOException("Invalid font archive entry");
                List<String> parts=Arrays.asList(raw.split("/",-1));
                for(int i=0;i<parts.size();i++){
                    String part=parts.get(i);
                    if(part.startsWith(".") || part.equals("__MACOSX") || (part.isEmpty() && !(entry.isDirectory() && i==parts.size()-1)))
                        throw new IOException("Invalid font archive path");
                }
                if(entry.isDirectory()){
                    if(zip.read()!=-1)throw new IOException("Invalid font directory");continue;
                }
                String path=raw, group="";
                if(!raw.equals("pjdv-font.tsv") && !raw.startsWith("romfs/")){
                    int split=raw.indexOf('/');
                    if(split<1)throw new IOException("Unexpected font file");
                    group=raw.substring(0,split);path=raw.substring(split+1);
                }
                if(prefix==null)prefix=group;
                if(!prefix.equals(group) || !names.add(path.toLowerCase(Locale.ROOT))) throw new IOException("Duplicate or mixed font package");
                boolean index=path.equals("pjdv-font.tsv");
                if(!index && !(path.startsWith("romfs/") && ScopedGameFont.resourceName(path.substring(6))))
                    throw new IOException("Unsupported font asset");
                Path file=stage.resolve(path);
                Files.createDirectories(file.getParent());long size=0;
                try(OutputStream out=Files.newOutputStream(file,StandardOpenOption.CREATE_NEW)){
                    for(int n;(n=zip.read(buf))!=-1;){
                        total+=n;size+=n;
                        if(total>LIMIT+(512L<<10) || size>(index?512L<<10:MEMBER))throw new IOException("Font archive exceeds size limit");
                        out.write(buf,0,n);
                    }
                }
            }
        }
    }
    static void remove(Path dir) throws IOException {
        Files.walkFileTree(dir,new SimpleFileVisitor<Path>(){
            @Override public FileVisitResult visitFile(Path f,BasicFileAttributes a)throws IOException {
                Files.delete(f);return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path d,IOException error)throws IOException{
                if(error!=null)throw error;Files.delete(d);return FileVisitResult.CONTINUE;
            }
        });
    }
}
