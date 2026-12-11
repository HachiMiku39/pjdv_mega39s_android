package org.pjdv.android.qa;

import android.content.Context;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import org.pjdv.android.AndroidRomFsMount;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;

/** Read-only diagnostic against the same mounted descriptor passed to guest startup.
 * Resolves names using the on-volume hash tables, and reads only two sample files. */
final class RomFsMountCheck {
    private final FileDescriptor fd;
    private final long size;
    private final long[] header = new long[10];
    private RomFsMountCheck(ParcelFileDescriptor pfd) throws Exception {
        fd = pfd.getFileDescriptor();
        size = pfd.getStatSize();
        ByteBuffer h = read(0,80);
        for (int i=0;i<10;i++) header[i]=h.getLong();
        if (header[0]!=80 || header[9]<80 || header[9]>size) throw new IOException("Invalid RomFS header");
        for (int i=1;i<9;i+=2) {
            if (header[i]<80 || header[i+1]<4 || header[i+1]>16L<<20 ||
                header[i]>size-header[i+1]) throw new IOException("Invalid RomFS metadata");
        }
    }
    private ByteBuffer read(long offset,int length) throws Exception {
        if(offset<0 || length<0 || length>8192 || length>size || offset>size-length)
            throw new IOException("RomFS read outside volume");
        byte[] b=new byte[length];
        for(int done=0;done<length;) {
            int n=Os.pread(fd,b,done,length-done,offset+done);
            if(n<=0) throw new IOException("Short RomFS read");
            done+=n;
        }
        return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
    }
    private String verify(String path,long expectedSize,String expectedHash) throws Exception {
        int parent=0;
        String[] parts=path.split("/");
        for(int i=0;i<parts.length;i++) {
            boolean file=i==parts.length-1;
            int table=file?5:1;
            byte[] name=parts[i].getBytes(StandardCharsets.UTF_8);
            int hash=parent ^ 123456789;
            for(byte c:name) hash=Integer.rotateRight(hash,5) ^ (c&255);
            long bucket=Integer.toUnsignedLong(hash) % (header[table+1]/4);
            int item=read(header[table]+4*bucket,4).getInt();
            boolean found=false;
            for(int visited=0;item!=-1 && visited<65_536;visited++) {
                int baseSize=file?32:24;
                long tableSize=header[table+3];
                if(item<0 || (item&3)!=0 || item>tableSize-baseSize) throw new IOException("Invalid RomFS entry");
                long off=header[table+2]+item;
                ByteBuffer e=read(off,baseSize);
                int nameBytes=e.getInt(baseSize-4);
                if(nameBytes<0 || nameBytes>255 || nameBytes>tableSize-item-baseSize)
                    throw new IOException("Invalid entry name");
                if(e.getInt(0)==parent && nameBytes==name.length &&
                        Arrays.equals(read(off+baseSize,name.length).array(),name)) {
                    if(file) {
                        long start=Math.addExact(header[9],e.getLong(8)), length=e.getLong(16);
                        if(length!=expectedSize || start<header[9] || start>size-length)
                            throw new IOException("Invalid sample extent");
                        MessageDigest md=MessageDigest.getInstance("SHA-256");
                        for(long n=0;n<length;n+=8192)
                            md.update(read(start+n,(int)Math.min(8192,length-n)).array());
                        StringBuilder digest=new StringBuilder();
                        for(byte v:md.digest()) digest.append(String.format(Locale.ROOT,"%02x",v&255));
                        if(!expectedHash.contentEquals(digest)) throw new IOException("Sample digest mismatch");
                        return digest.toString();
                    }
                    parent=item; found=true; break;
                }
                item=e.getInt(baseSize-8);
            }
            if(!found) throw new IOException("Sample path absent");
        }
        throw new IOException("Sample path absent");
    }
    static String run(Context ctx) throws Exception {
        try(ParcelFileDescriptor pfd=AndroidRomFsMount.openSelected(ctx)) {
            if(pfd==null) throw new IOException("No selected or imported RomFS");
            RomFsMountCheck v=new RomFsMountCheck(pfd);
            String catalog=v.verify("rom_switch/rom/pv_db.txt",762981,
                    "e0b0de84803b057845d4e962ac767b81e66e36fb95836226926e77dc8e74fc55");
            String chart=v.verify("rom_ps4_dlc/rom/script/pv_266_extreme.dsc",73836,
                    "c1a0c480d8042ef3a89081af241e939742f4aed98d1bf6e4ee28857207b59613");
            return "scope=mounted_resource_read\nvolumeBytes="+v.size+"\ncatalogSha256="+catalog+"\nchartSha256="+chart+"\n";
        }
    }
}
