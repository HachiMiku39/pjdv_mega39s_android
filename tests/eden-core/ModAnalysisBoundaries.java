package org.pjdv.android;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

public final class ModAnalysisBoundaries {
    static void expect(GameModAnalysis.Kind kind, GameModAnalysis.Scan scan) {
        if(scan.finish().kind!=kind)throw new AssertionError(scan.finish().detail);
    }
    static void put(ZipOutputStream zip,String path,String data)throws IOException {
        zip.putNextEntry(new ZipEntry(path));
        zip.write(data.getBytes(java.nio.charset.StandardCharsets.UTF_8));zip.closeEntry();
    }
    static void reject(GameModAnalysis.Kind kind,Op fn)throws Exception {
        try{fn.run();}catch(GameModAnalysis.Problem e){if(e.kind==kind)return;throw e;}
        throw new AssertionError("Missing rejection: "+kind);
    }
    interface Op{void run()throws Exception;}
    public static void main(String[] a)throws Exception{
        Path work=Paths.get(a[0]),files=Files.createTempDirectory(work,"mod-check-");
        try{
            GameModAnalysis.Scan pc=new GameModAnalysis.Scan();pc.add("rom/song/pv_456.ogg",false,3);
            pc.add("config.toml",false,20);pc.config("config.toml","# dll = [\"ignored.dll\"]\ndll = [\"\"]".getBytes());
            expect(GameModAnalysis.Kind.NEEDS_CONVERSION,pc);
            pc.config("config.toml","dll = [\n \"required.dll\" ]".getBytes());expect(GameModAnalysis.Kind.WINDOWS_ONLY,pc);
            GameModAnalysis.Scan wrong=new GameModAnalysis.Scan();wrong.add("contents/0000000000000111/romfs/misc/test",false,4);
            expect(GameModAnalysis.Kind.WRONG_TITLE,wrong);
            GameModAnalysis.Scan collision=new GameModAnalysis.Scan();collision.add("romfs/rom_switch/A/B",false,2);
            reject(GameModAnalysis.Kind.CONFLICT,()->collision.add("romfs/rom_switch/a",false,3));
            Path zip=files.resolve("model.zip");
            try(ZipOutputStream out=new ZipOutputStream(Files.newOutputStream(zip))){
                put(out,"model/romfs/rom_switch_cn/rom/2d/A.farc","test");
            }
            GameModStore store=new GameModStore(files.resolve("app"));
            try(ZipFile z=new ZipFile(zip.toFile())){store.enable(store.installZip("model.zip",z),true);}
            Path layer=Files.createDirectories(files.resolve("other/rom_switch_cn/rom/2d"));
            Files.write(layer.resolve("a.farc"),new byte[]{2});
            String name=store.installDirectory("other",files.resolve("other"));
            reject(GameModAnalysis.Kind.CONFLICT,()->store.enable(name,true));
            if(store.list().stream().filter(x->x.enabled).count()!=1)throw new AssertionError("Active layer changed");
        }finally{
            try(java.util.stream.Stream<Path> s=Files.walk(files)){
                for(Path p:(Iterable<Path>)s.sorted(Comparator.reverseOrder())::iterator)Files.delete(p);
            }
        }
        System.out.println("Folder/ZIP import, language namespace, wrong title, Windows dependency, case collision and active-state rollback passed.");
    }
}
