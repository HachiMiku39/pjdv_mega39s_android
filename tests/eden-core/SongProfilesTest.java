package org.pjdv.android;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.nio.*;
public final class SongProfilesTest {
    public static void main(String[] args)throws Exception{
        Path home=Files.createTempDirectory(Path.of(args[0]),"scores-").toRealPath();
        Path packs=home.resolve("load/"+GameModStore.TITLE);
        assert M39SongProfiles.plan(home).domain.isEmpty();
        Path one=packs.resolve("PJDV Mod - Metal/romfs/rom");
        Path two=packs.resolve("PJDV Mod - Dark/romfs/rom_switch");
        Files.createDirectories(one);Files.createDirectories(two);
        StringBuilder list=new StringBuilder();
        for(int i=1000;i<1410;i++)list.append("pv_"+i+".song_name=PV\n");
        Files.writeString(one.resolve("pv_db.txt"),list.toString());
        Path chart=two.resolve("remix.dsc");
        Files.writeString(chart,"A");
        var original=M39SongProfiles.plan(home);
        assert original.ids.length==410 && original.ids[0]==1000;
        Path sys=home.resolve("nand/user/save/1/sys.dat");
        Files.createDirectories(sys.getParent());
        ByteBuffer buf=ByteBuffer.allocate(0x15264c).order(ByteOrder.LITTLE_ENDIAN);
        for(int i=0;i<300;i++)buf.putInt(4+4596*i,i<255?i+1:-1);
        Files.write(sys,buf.array());
        Files.write(sys.resolveSibling("pl.dat"),new byte[195768]);
        original.prepare();
        original.seed(home,"/user/save/1");
        Path profileSys=original.root.resolve("nand/user/save/1/sys.dat");
        var rows=new M39SongProfiles.Rows(original.ids,profileSys);
        assert rows.extra.length==410;
        Files.write(profileSys,new byte[]{47},StandardOpenOption.APPEND);
        original.seed(home,"/user/save/1");
        assert Files.size(sys)==0x15264c && Files.size(profileSys)==0x15264d;
        try{new M39SongProfiles.Rows(original.ids,profileSys);throw new AssertionError();}catch(IOException expected){}
        Files.move(one.getParent().getParent(),home.resolve("disabled"));
        assert !original.domain.equals(M39SongProfiles.plan(home).domain);
        Files.move(home.resolve("disabled"),one.getParent().getParent());
        assert original.domain.equals(M39SongProfiles.plan(home).domain);
        Files.writeString(chart,"B");
        assert !original.domain.equals(M39SongProfiles.plan(home).domain);
        Files.writeString(chart,"A");
        assert M39SongProfiles.plan(home).root.equals(original.root);
        Files.writeString(one.resolve("pv_db.txt"),"pv_24576.song_name=invalid\n");
        try{M39SongProfiles.plan(home);throw new AssertionError();}catch(IOException expected){}
        System.out.println("PASS 410 custom rows, reorder, remove/restore, changed chart, seed once, corrupt file, ID bounds");
    }
}
