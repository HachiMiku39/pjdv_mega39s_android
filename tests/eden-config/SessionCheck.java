package org.pjdv.android;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.channels.FileChannel;
import java.util.*;

// Host test using the user's actual XCI/main/source layers. No guest data is printed.
public final class SessionCheck {
    static void require(boolean b) { if (!b) throw new AssertionError(); }
    static void expectFailure(IO action) throws Exception {
        try { action.run(); } catch(IOException expected) { return; } throw new AssertionError();
    }
    interface IO { void run() throws Exception; }
    public static void main(String[] args) throws Exception {
        Path out=Files.createTempDirectory(Paths.get(args[0]),"session-");
        Path eden=Files.createDirectories(out.resolve("eden/keys")).getParent();
        Files.write(eden.resolve("keys/prod.keys"),new byte[]{1});
        Path save=eden.resolve("nand/user/save/account/test/pjdv");
        Files.createDirectories(save.getParent()); Files.write(save,new byte[]{2});
        Path title=eden.resolve("load").resolve(EdenStockFonts.TITLE);
        Files.createDirectories(title.resolve("PJDV Mod - Song/romfs/rom"));
        Files.write(title.resolve("PJDV Mod - Song/romfs/rom/test.txt"),new byte[]{1,2,3});
        Files.createDirectories(title.resolve("Unsupported/romfs"));
        Files.createDirectories(title.resolve("Unsupported/exefs"));
        Path copyTarget=out.resolve("fallback.bin");
        EdenDiagnosticRun.copyAtomic(save,copyTarget,1);
        require(Files.readAllBytes(copyTarget)[0]==2 && !Files.isSameFile(copyTarget,save));
        expectFailure(()->EdenDiagnosticRun.copyAtomic(save,out.resolve("short.bin"),2));
        expectFailure(()->EdenDiagnosticRun.copyAtomic(save,out.resolve("oversize.bin"),Long.MAX_VALUE));
        try (DirectoryStream<Path> debris=Files.newDirectoryStream(out,".copy-*.part")) {require(!debris.iterator().hasNext());}
        Path main=Paths.get(args[2]);
        try(FileChannel xci=FileChannel.open(Paths.get(args[1])); Closeable ordinary=EdenDiagnosticRun.acquireOrdinary(eden.toFile())) {
            expectFailure(()->EdenDiagnosticRun.prepare(eden.toFile(),xci,main));
        }
        try(FileChannel xci=FileChannel.open(Paths.get(args[1])); EdenDiagnosticRun run=EdenDiagnosticRun.prepare(eden.toFile(),xci,main)) {
            Path copy=run.root.toPath().resolve("nand/user/save/account/test/pjdv");
            require(!Files.isSameFile(save,copy) && Arrays.equals(Files.readAllBytes(copy),new byte[]{2}));
            Files.write(copy,new byte[]{77});
            require(Files.readAllBytes(save)[0]==2);
            Path ips=run.root.toPath().resolve("load/"+EdenStockFonts.TITLE+"/M39 Diagnostic AutoPlay/exefs/"+M39JudgePatch.BUILD+".ips");
            Files.copy(ips,Paths.get(args[0]).resolve("judge.ips"),StandardCopyOption.REPLACE_EXISTING);
            Path testMods=run.root.toPath().resolve("load/"+EdenStockFonts.TITLE);
            require(!Files.exists(title.resolve("M39 Diagnostic AutoPlay")) &&
                    !Files.exists(testMods.resolve("Unsupported")) &&
                    Files.readAllBytes(testMods.resolve("PJDV Mod - Song/romfs/rom/test.txt"))[2]==3);
            expectFailure(()->EdenDiagnosticRun.acquireOrdinary(eden.toFile()));
        }
        require(Files.readAllBytes(save)[0]==2);
        try(FileChannel xci=FileChannel.open(Paths.get(args[1])); EdenDiagnosticRun run=EdenDiagnosticRun.prepare(eden.toFile(),xci,null)) {
            require(Files.isRegularFile(run.root.toPath().resolve(".pjdv-autoplay-v1")));
        }
        try(FileChannel xci=FileChannel.open(Paths.get(args[1]))) {
            expectFailure(()->EdenDiagnosticRun.prepare(eden.toFile(),xci,Paths.get(args[3])));
        }

        Path pack=Paths.get(args[4]), mods=Paths.get(args[5]), base=Paths.get(args[6]), dlc=Paths.get(args[7]);
        List<Path> roots=new ArrayList<>(Arrays.asList(mods,base));
        try(DirectoryStream<Path> dirs=Files.newDirectoryStream(dlc)) { for(Path p:dirs) roots.add(p); }
        ScopedGameFont.Sources sources=name->{
            for(Path p:roots) if(Files.isRegularFile(p.resolve(name))) return Files.newInputStream(p.resolve(name));
            throw new IOException();
        };
        require(ScopedGameFont.verify(pack,"ja",sources).equals(pack.resolve("romfs")));
        expectFailure(()->ScopedGameFont.verify(pack,"en",sources));
        expectFailure(()->ScopedGameFont.verify(pack,"ja",name->new ByteArrayInputStream(new byte[1])));
        Path stored=EdenStockFonts.incoming(eden);
        try(java.util.stream.Stream<Path> entries=Files.walk(pack)) {
            for(Iterator<Path> it=entries.iterator();it.hasNext();) {
                Path p=it.next(),dest=stored.resolve(pack.relativize(p));
                if(Files.isDirectory(p)) Files.createDirectories(dest); else Files.copy(p,dest);
            }
        }
        require(EdenStockFonts.prepareBeforeBoot(eden,true,"ja",sources));
        require(Files.isDirectory(eden.resolve("load/"+EdenStockFonts.TITLE+"/"+EdenStockFonts.ADDON+"/romfs")));
        require(!EdenStockFonts.prepareBeforeBoot(eden,false,"ja",sources) && Files.isDirectory(stored));
        Files.createDirectory(stored.resolve("exefs"));
        require(!EdenStockFonts.prepareBeforeBoot(eden,true,"ja",sources) && Files.isDirectory(stored));
        System.out.println("Verified XCI and original 1.0.9 call; base build rejected. Save/IPS isolated. Scoped font verified, activated and restored.");
    }
}
