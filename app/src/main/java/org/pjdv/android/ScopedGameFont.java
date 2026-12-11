package org.pjdv.android;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.regex.Pattern;

/** A local, generated LayeredFS font includes atlas entries and matching private
 * Unicode aliases in precisely the title/lyrics/module tables used by the game. */
public final class ScopedGameFont {
    private ScopedGameFont() {}
    public interface Sources { InputStream openWinning(String relativePath) throws IOException; }
    private static final Pattern FILE=Pattern.compile(
        "(?:rom|rom_[A-Za-z0-9_]+/(?:[A-Za-z0-9_]+/)?rom)/(?:"+
        "fontmap\\.farc|2d/spr_fnt_(?:bold)?36(?:cn2?|kr)?\\.farc|"+
        "(?:[A-Za-z0-9_]+_)?pv_db(?:_switch)?\\.txt|gm_(?:module|pv_list)_tbl\\.farc|"+
        "lang2/(?:jp|en|tw|cn|kr)/str_array\\.bin)");
    private static final Pattern SHA=Pattern.compile("[0-9a-f]{64}");
    private static final long FILE_LIMIT=64L<<20, TOTAL_LIMIT=256L<<20;

    public static Path verify(Path addon,String language,Sources sources) throws IOException {
        return verifyCopy(addon,language,sources,null);
    }
    static Path verifyCopy(Path addon,String language,Sources sources,Path snapshot) throws IOException {
        if (sources==null) throw new IOException("Missing effective font source");
        return verifyFiles(addon,language,sources,snapshot);
    }
    static boolean resourceName(String name) {return FILE.matcher(name).matches();}
    static void verifyPackage(Path addon,String language) throws IOException {verifyFiles(addon,language,null,null);}
    private static Path verifyFiles(Path addon,String language,Sources sources,Path snapshot) throws IOException {
        if (!Files.isDirectory(addon,LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Font configuration unavailable");
        Path root=addon.resolve("romfs"), index=addon.resolve("pjdv-font.tsv");
        if (!Files.isDirectory(root,LinkOption.NOFOLLOW_LINKS) ||
            !Files.isRegularFile(index,LinkOption.NOFOLLOW_LINKS) || Files.size(index)>(512<<10))
            throw new IOException("Incomplete font addon");
        List<String> rows=Files.readAllLines(index,StandardCharsets.UTF_8);
        if (rows.size()<3 || rows.size()>2050 || !rows.get(0).equals("pjdv-scoped-font-v1") ||
            !rows.get(1).equals(language)) throw new IOException("Font locale or format mismatch");
        Map<String,String[]> files=new HashMap<>();
        boolean map=false,regular=false,bold=false,text=false;
        for (int i=2;i<rows.size();++i) {
            String[] fields=rows.get(i).split("\t",-1);
            if (fields.length!=3 || fields[0].length()>240 || !FILE.matcher(fields[0]).matches() ||
                !SHA.matcher(fields[1]).matches() || !SHA.matcher(fields[2]).matches() ||
                files.put(fields[0],fields)!=null) throw new IOException("Unexpected font addon entry");
            map|=fields[0].endsWith("/fontmap.farc");
            regular|=fields[0].endsWith("/spr_fnt_36.farc");
            bold|=fields[0].endsWith("/spr_fnt_bold36.farc");
            text|=fields[0].endsWith(".txt") || fields[0].endsWith("/gm_module_tbl.farc") ||
                  fields[0].endsWith("/str_array.bin") || fields[0].endsWith("/gm_pv_list_tbl.farc");
        }
        if (!(map && regular && bold && text)) throw new IOException("Font atlas and text must be installed together");
        Files.walkFileTree(root,new SimpleFileVisitor<Path>() {
            long bytes;
            int dirs;
            @Override public FileVisitResult preVisitDirectory(Path dir,BasicFileAttributes a) throws IOException {
                if (++dirs>8192 || root.relativize(dir).getNameCount()>8) throw new IOException("Unexpected font directory");
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file,BasicFileAttributes a) throws IOException {
                String name=root.relativize(file).toString();
                String[] entry=files.remove(name);
                if (entry==null || !a.isRegularFile() || a.size()>FILE_LIMIT || a.size()>TOTAL_LIMIT-bytes)
                    throw new IOException("Unexpected or oversized font file");
                bytes+=a.size();
                Path output=snapshot==null?null:snapshot.resolve(name);
                if(output!=null) Files.createDirectories(output.getParent());
                try (InputStream content=Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS);
                     InputStream source=sources==null?null:sources.openWinning(name);
                     OutputStream copy=output==null?null:Files.newOutputStream(output,StandardOpenOption.CREATE_NEW)) {
                    if (!entry[2].equals(hash(content,copy)) ||
                        (sources!=null && (source==null || !entry[1].equals(hash(source,null)))))
                        throw new IOException("Font belongs to another content stack");
                }
                return FileVisitResult.CONTINUE;
            }
        });
        if (!files.isEmpty()) throw new IOException("Missing font file");
        return snapshot==null?root:snapshot;
    }
    private static String hash(InputStream stream,OutputStream copy) throws IOException {
        MessageDigest digest;
        try { digest=MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
        byte[] buf=new byte[65536];
        long total=0;
        for (int n;(n=stream.read(buf))!=-1;) {
            if ((total+=n)>FILE_LIMIT) throw new IOException("Font source too large");
            digest.update(buf,0,n);
            if(copy!=null) copy.write(buf,0,n);
        }
        char[] hex="0123456789abcdef".toCharArray(), out=new char[64];
        int pos=0;
        for (byte b:digest.digest()) {out[pos++]=hex[(b&255)>>>4];out[pos++]=hex[b&15];}
        return new String(out);
    }
}
