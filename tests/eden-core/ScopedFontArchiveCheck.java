package org.pjdv.android;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.zip.*;

public class ScopedFontArchiveCheck {
    static final String[] assets={"rom/fontmap.farc","rom/2d/spr_fnt_36.farc","rom/2d/spr_fnt_bold36.farc","rom/pv_db.txt"};
    static byte[] data(String s) {return s.getBytes(StandardCharsets.US_ASCII);}
    static String digest(String s)throws Exception{
        StringBuilder out=new StringBuilder();for(byte b:MessageDigest.getInstance("SHA-256").digest(data(s)))out.append(String.format("%02x",b));return out.toString();
    }
    static byte[] pack(String prefix,String version,boolean corrupt, String extra)throws Exception {
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        try(ZipOutputStream zip=new ZipOutputStream(out)){
            StringBuilder index=new StringBuilder("pjdv-scoped-font-v1\nja\n");
            for(String path:assets){
                index.append(path).append('\t').append(digest("game:"+path)).append('\t').append(digest(version+path)).append('\n');
                zip.putNextEntry(new ZipEntry(prefix+"romfs/"+path));zip.write(data((corrupt?"bad":version)+path));zip.closeEntry();
            }
            zip.putNextEntry(new ZipEntry(prefix+"pjdv-font.tsv"));zip.write(data(index.toString()));zip.closeEntry();
            if(extra!=null){zip.putNextEntry(new ZipEntry(extra));zip.write(1);zip.closeEntry();}
        }
        return out.toByteArray();
    }
    public static void main(String[] argv)throws Exception{
        Path root=Files.createTempDirectory("font-archive-check");
        try{
            Path target=EdenStockFonts.incoming(root);
            String language=EdenFontArchive.install(root.toFile(),new ByteArrayInputStream(pack("wrapped/","new:",false,null)));
            if(!"ja".equals(language))throw new AssertionError();
            Path snapshot=Files.createDirectory(root.resolve("checked"));
            ScopedGameFont.verifyCopy(target,language,p->new ByteArrayInputStream(data("game:"+p)),snapshot);
            for(String p:assets) if(!java.util.Arrays.equals(Files.readAllBytes(snapshot.resolve(p)),data("new:"+p)))throw new AssertionError();
            try{ScopedGameFont.verify(target,language,p->new ByteArrayInputStream(data("different")));throw new AssertionError();}
            catch(IOException expected){}
            for(byte[] bad:new byte[][]{pack("","next:",true,null),pack("","next:",false,"romfs/../x"),
                    pack("","next:",false,"exefs/program.ips"),pack("","next:",false,"another/romfs/rom/pv_db.txt")}){
                try{EdenFontArchive.install(root.toFile(),new ByteArrayInputStream(bad));throw new AssertionError();}
                catch(IOException expected){}
                if(!java.util.Arrays.equals(Files.readAllBytes(target.resolve("romfs/"+assets[0])),data("new:"+assets[0])))throw new AssertionError();
            }
            EdenFontArchive.install(root.toFile(),new ByteArrayInputStream(pack("","later:",false,null)));
            if(!java.util.Arrays.equals(Files.readAllBytes(snapshot.resolve(assets[0])),data("new:"+assets[0])))throw new AssertionError();
            System.out.println("Scoped font ZIP install, guarded upgrade, effective source hashes and immutable snapshot passed.");
        }finally{EdenFontArchive.remove(root);}
    }
}
