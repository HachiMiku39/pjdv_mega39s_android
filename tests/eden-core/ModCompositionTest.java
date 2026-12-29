package org.pjdv.android;

import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/** Deliberately overlapping song and costume IDs; synthetic files only. */
public final class ModCompositionTest {
    static final String DB="rom_switch/rom/2d/spr_db.bin",PREFIX="PJDV Mod - ";
    static int text(ByteBuffer b,String value){
        int offset=b.position();b.put(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)).put((byte)0);return offset;
    }
    static byte[] sprite(String name) {
        ByteBuffer b=ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(1).putInt(16).putInt(1).putInt(32);
        b.position(44);
        b.putInt(16,4583).putInt(20,text(b,name)).putInt(24,text(b,name+".bin")).putInt(28,0);
        b.putInt(32,60133).putInt(36,text(b,name+"_TITLE")).putInt(40,0);
        return Arrays.copyOf(b.array(),b.position());
    }
    static InputStream archive(byte[] data)throws IOException {
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        try(ZipOutputStream z=new ZipOutputStream(out)){
            z.putNextEntry(new ZipEntry("romfs/"+DB));z.write(data);z.closeEntry();
        }
        return new ByteArrayInputStream(out.toByteArray());
    }
    static void check(boolean condition){if(!condition)throw new AssertionError();}
    public static void main(String[] args)throws Exception {
        Path home=Files.createTempDirectory(Paths.get(args[0]),"composition"),mods=home.resolve("PjdvMods");
        Path active=home.resolve("load/"+GameModStore.TITLE),idle=mods.resolve("disabled");
        var store=new GameModStore(home);
        String[] labels={"song","coat","hair","clash","malformed"};
        byte[][] sources={sprite("SPR_GAM_PV237"),sprite("SPR_SEL_MD123CMN"),sprite("SPR_SEL_MD140CMN"),
            sprite("SPR_GAM_PV806"),new byte[]{1,2,3}};
        for(int i=0;i<labels.length;i++)store.install(labels[i],archive(sources[i]));
        for(int i=0;i<3;i++)store.enable(labels[i],true);
        Path file=active.resolve(PREFIX+"song/romfs/"+DB);
        byte[] published=Files.readAllBytes(file);
        ByteBuffer b=ByteBuffer.wrap(published).order(ByteOrder.LITTLE_ENDIAN);
        check(b.getInt()==3 && b.getInt(8)==3 && store.verifyAll().enabled==3 && store.verifyAll().ok());
        Set<Integer> sets=new HashSet<>(),members=new HashSet<>();
        for(int i=0;i<3;i++){
            check(sets.add(b.getInt(16+16*i)) && members.add(b.getInt(b.getInt(12)+12*i)));
            check(Arrays.equals(published,Files.readAllBytes(active.resolve(PREFIX+labels[i]+"/romfs/"+DB))));
        }
        check(sets.contains(4583) && members.contains(60133));
        for(String key:new String[]{"clash","malformed"}){
            try{store.enable(key,true);throw new AssertionError();}catch(GameModAnalysis.Problem expected){
                check(expected.kind==GameModAnalysis.Kind.CONFLICT);
            }
            check(Arrays.equals(published,Files.readAllBytes(file)) && store.verifyAll().enabled==3);
        }
        // A process dies between writing a replacement and moving the package.
        Path tx=mods.resolve(".switch-pending");
        Files.createDirectories(tx.resolve("on/"+PREFIX+"song"));
        Path old=tx.resolve("old/"+PREFIX+"song/"+DB);
        Files.createDirectories(old.getParent());
        Files.move(file,old);Files.write(file,new byte[]{0});
        Files.move(active.resolve(PREFIX+"song"),idle.resolve(PREFIX+"song"));
        store=new GameModStore(home);
        check(store.verifyAll().ok() && store.verifyAll().enabled==3 && Arrays.equals(published,Files.readAllBytes(file)));
        Files.write(file,new byte[]{0});check(!store.verifyAll().ok());
        check(store.disableAll()==3);
        for(int i=0;i<3;i++)check(Arrays.equals(sources[i],Files.readAllBytes(idle.resolve(PREFIX+labels[i]+"/romfs/"+DB))));
        for(int i=2;i>=0;i--)store.enable(labels[i],true);
        check(Arrays.equals(published,Files.readAllBytes(file)));
        store.delete("coat");store.enable("hair",false);
        check(Arrays.equals(sources[0],Files.readAllBytes(file)) && store.verifyAll().enabled==1);
        System.out.println("PASS 3 shared registries, pinning, reverse order, corrupt registry, conflict, interrupted commit, restore and deletion");
    }
}
