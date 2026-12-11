package org.pjdv.android;

import java.io.*;
import java.nio.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** One fingerprinted Japanese release, one stock judgement call in a disposable root. */
final class M39JudgePatch {
    static final String BUILD="179265BD41F7781DAC979E77702011241B442BA1";
    private static final String MAIN="a370a68b4700a63d943a316916eb41ddedea5f5382c5b04eb3f126a9b8614e52";
    private static final String UPDATE="8289aa4a9f4ba06a14eaf05fb40b21f4bdb26bd6b121eeb07dde250c6e63971a";
    private static final int CALL=0x1af6a4, STUB=0x9fad40, HEADER=0x100;
    // Assembled from tools/eden-autoplay/judge.S. The host regression assembles
    // it again and compares every byte with the actual IPS installed by this class.
    private static final String CODE=
        "600300b4410300b4291700b0290543f9e90200b43f010079090040398902"+
        "0034494426f029211e912a0140390a0200342a054039ca0100352a1440b9"+
        "5f61007168010054201840bd0a00261e4a7917535ffd0371c00000540820"+
        "201e8c0000543f1c00b900008052c0035fd6a0028052c0035fd6";

    static void verify(FileChannel xci, Path main) throws IOException {
        XciCatalog cat=XciCatalog.inspect(xci);
        XciCatalog.Entry update=cat.secureMember("ba9d8ba79c3ca77f7a271c3b49ddd2e5.nca");
        XciCatalog.Entry base=cat.secureMember("80cd21b28e6031ae82d7b65fcd446993.nca");
        if (base==null || base.length!=14873313280L || update==null || update.length!=738329088 ||
            !equalsDigest(xci,update.start,update.length,UPDATE)) throw unsupported();
        // Fresh installations use XCI + keys only. The in-process loader checks
        // the actual decrypted main in both load passes, regardless of this extra QA input.
        if (main==null || !Files.exists(main,LinkOption.NOFOLLOW_LINKS)) return;
        if (!Files.isRegularFile(main, LinkOption.NOFOLLOW_LINKS)) throw unsupported();
        try (FileChannel f=FileChannel.open(main,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)) {
            if (f.size()!=13529617 || !equalsDigest(f,0,f.size(),MAIN)) throw unsupported();
            ByteBuffer h=ByteBuffer.allocate(0x100).order(ByteOrder.LITTLE_ENDIAN);
            read(f,0,h);
            if (h.getInt(0)!=0x304f534e || h.getInt(12)!=0 ||
                h.getInt(20)!=0 || h.getInt(24)!=STUB || h.getInt(36)!=0x9fb000) throw unsupported();
            byte[] expected=hex(BUILD);
            for (int i=0;i<32;++i) if (h.get(0x40+i)!=(i<expected.length?expected[i]:0)) throw unsupported();
            ByteBuffer bl=ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
            read(f,Integer.toUnsignedLong(h.getInt(16))+CALL,bl);
            if (bl.getInt(0)!=0x940006d3 || STUB+CODE.length()/2>h.getInt(36)) throw unsupported();
        }
    }

    // Only called by EdenDiagnosticRun for its newly created private, empty root.
    static void write(Path root) throws IOException {
        Path dir=root.resolve("load").resolve(EdenStockFonts.TITLE).resolve("M39 Diagnostic AutoPlay").resolve("exefs");
        Files.createDirectories(dir);
        try (DataOutputStream out=new DataOutputStream(Files.newOutputStream(dir.resolve(BUILD+".ips"),StandardOpenOption.CREATE_NEW))) {
            out.writeBytes("IPS32");
            out.writeInt(HEADER+CALL); out.writeShort(4);
            out.writeInt(Integer.reverseBytes(0x94000000|((STUB-CALL)/4)));
            byte[] stub=hex(CODE);
            out.writeInt(HEADER+STUB); out.writeShort(stub.length); out.write(stub);
            out.writeBytes("EEOF");
        }
    }
    private static byte[] hex(String s) {
        byte[] out=new byte[s.length()/2];
        for (int i=0;i<out.length;i++) out[i]=(byte)Integer.parseInt(s.substring(i*2,i*2+2),16);
        return out;
    }
    private static boolean equalsDigest(FileChannel f,long offset,long length,String expected) throws IOException {
        MessageDigest d;
        try { d=MessageDigest.getInstance("SHA-256"); } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
        ByteBuffer buf=ByteBuffer.allocate(256*1024);
        while (length>0) {
            int n=(int)Math.min(buf.capacity(),length); buf.clear(); buf.limit(n);
            read(f,offset,buf); d.update(buf.array(),0,n); length-=n; offset+=n;
        }
        return MessageDigest.isEqual(d.digest(),hex(expected));
    }
    private static void read(FileChannel f,long pos,ByteBuffer dst) throws IOException {
        while (dst.hasRemaining()) { int n=f.read(dst,pos); if(n<=0) throw unsupported(); pos+=n; }
    }
    private static IOException unsupported() { return new IOException("AutoPlay requires the verified M39 JP 1.0.9 program and update"); }
}
