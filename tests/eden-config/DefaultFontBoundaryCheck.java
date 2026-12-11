package org.pjdv.android;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Comparator;
import java.util.stream.Stream;
import java.util.zip.ZipFile;

/** Tests the packaged recipe against an unknown Mod text and a mismatched fontmap. */
public final class DefaultFontBoundaryCheck {
    public static void main(String[] a) throws Exception {
        Path base=Paths.get(a[1]),work=Paths.get(a[2]);
        String textPath="rom_switch/rom/pv_db.txt";
        String src="pv_237.song_name_cn=歌名\r\npv_237.lyric_cn.0=初音\\n未来\r\npv_237.song_name_reading=歌名\r\n";
        for(boolean badMap:new boolean[]{false,true}){
            Path stage=Files.createTempDirectory(work,"font-boundary-");
            try(ZipFile apk=new ZipFile(a[0]); InputStream in=apk.getInputStream(apk.getEntry("assets/font-recipes/zh-Hans.pfnz"))){
                ScopedGameFont.Sources inputs=name->{
                    if(badMap && name.endsWith("/fontmap.farc"))return new ByteArrayInputStream(new byte[64]);
                    if(name.equals(textPath))return new ByteArrayInputStream(src.getBytes(StandardCharsets.UTF_8));
                    Path f=base.resolve(name);
                    if(!Files.isRegularFile(f))throw new FileNotFoundException(name);
                    return Files.newInputStream(f);
                };
                try {GoogleFontRecipe.apply(in,"zh-Hans",inputs,stage);}
                catch(IOException e){if(badMap && !Files.exists(stage.resolve("pjdv-font.tsv")))continue;throw e;}
                if(badMap)throw new AssertionError("Unexpected fontmap accepted");
                String output=new String(Files.readAllBytes(stage.resolve("romfs").resolve(textPath)),StandardCharsets.UTF_8);
                if(!output.matches("(?s)pv_237\\.song_name_cn=[\\ue800-\\uf7ff]{2}\\r\\npv_237\\.lyric_cn\\.0=[\\ue800-\\uf7ff]{2}\\\\n[\\ue800-\\uf7ff]{2}\\r\\npv_237\\.song_name_reading=歌名\\r\\n"))
                    throw new AssertionError("Expected only display fields to use Google Sans aliases");
                ScopedGameFont.verify(stage,"zh-Hans",inputs);
            } finally {
                try(Stream<Path> files=Files.walk(stage)){
                    files.sorted(Comparator.reverseOrder()).forEach(path->{try{Files.delete(path);}catch(IOException e){throw new UncheckedIOException(e);}});
                }
            }
        }
        System.out.println("APK recipe, unknown Mod song text, missing DLC, escape sequences, untouched reading fields and unsafe atlas rejection passed.");
    }
}
