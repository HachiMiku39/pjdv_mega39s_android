package org.pjdv.android;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.*;
import java.util.zip.*;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Local decoding of the sprite/font/data archives supported by the Apple renderer. */
final class GameFontFarc {
    static final int LIMIT = 64 << 20;
    static void require(boolean ok) throws IOException {
        if (!ok) throw new IOException("Unsupported font resource layout");
    }
    static byte[] read(InputStream in, int max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[32768];
        for (int n; (n = in.read(buf)) >= 0;) {
            require(n <= max - out.size());
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
    static byte[] part(byte[] b, int i, int n) throws IOException {
        require(i >= 0 && n >= 0 && i <= b.length - n);
        return Arrays.copyOfRange(b, i, i+n);
    }
    static int le(byte[] b, int i) { return ByteBuffer.wrap(b,i,4).order(ByteOrder.LITTLE_ENDIAN).getInt(); }
    static void put(byte[] b, int i, int n) { ByteBuffer.wrap(b,i,4).order(ByteOrder.LITTLE_ENDIAN).putInt(n); }
    static int be(byte[] b, int i) { return ByteBuffer.wrap(b,i,4).getInt(); }
    static int end(byte[] b, int i) throws IOException {
        require(i >= 0);
        for(int j=i; j < b.length && j-i <= (1<<20); ++j) if(b[j]==0) return j;
        throw new IOException("Unterminated font resource string");
    }
    private static byte[] cbc(byte[] b, byte[] iv) throws IOException {
        // This is the FARC format constant used by the existing Apple resource parser.
        byte[] format={19,114,-43,123,110,-98,49,-21,-94,57,-72,60,21,87,-58,-69};
        try {
            Cipher c=Cipher.getInstance("AES/CBC/NoPadding");
            c.init(Cipher.DECRYPT_MODE,new SecretKeySpec(format,"AES"),new IvParameterSpec(iv));
            return c.doFinal(b);
        } catch(GeneralSecurityException e){throw new IOException("Unsupported FARC",e);}
    }
    static Map<String,byte[]> unpack(byte[] b) throws IOException {
        require(b.length>=16);
        int magic=be(b,0), stop=be(b,4)+8;
        require(stop>=12 && stop<=b.length);
        boolean counted=magic==0x46415243, compressed=magic==0x46417243;
        require(counted || compressed || magic==0x46417263);
        byte[] h=b; int p=12, count=4096, step=compressed?12:8;
        if(counted){
            h=(be(b,8)&4)!=0 ? cbc(part(b,32,stop-32),part(b,16,16)) : part(b,16,stop-16);
            p=be(h,0); count=be(h,8); step=be(h,12); stop=h.length;
            require(count>=0 && count<=4096 && step>=16 && p>=16);
        }
        Map<String,byte[]> parts=new LinkedHashMap<>();
        int total=0;
        for(int j=0;j<count && p<stop && h[p]!=0;j++){
            int z=end(h,p); require(z>p && z-p<=256 && z+1<=stop-step);
            String name=new String(h,p,z-p,StandardCharsets.UTF_8);
            int off=be(h,z+1), packed=be(h,z+5), raw=(compressed||counted)?be(h,z+9):0;
            int flags=counted?be(h,z+13):0;
            require(packed>=0 && packed<=LIMIT && raw>=0 && raw<=LIMIT-total);
            byte[] data=part(b,off,(flags&4)!=0?(packed+15)&~15:packed);
            if((flags&4)!=0) data=cbc(part(data,16,data.length-16),part(data,0,16));
            boolean inflate=counted?(flags&2)!=0 && raw!=packed:compressed && raw!=0;
            if(inflate) try(InputStream gz=new GZIPInputStream(new ByteArrayInputStream(data))){data=read(gz,raw);}
            else if(counted) data=part(data,0,raw);
            if(inflate)require(data.length==raw);
            total+=data.length;require(total<=LIMIT && parts.put(name,data)==null);
            p=z+1+step;
        }
        require(!parts.isEmpty() && (!counted || parts.size()==count));
        return parts;
    }
    static byte[] pack(Map<String,byte[]> parts) throws IOException {
        int len=12;
        for(String name:parts.keySet()) len+=name.getBytes(StandardCharsets.UTF_8).length+13;
        int offset=(len+15)&~15;
        ByteArrayOutputStream head=new ByteArrayOutputStream(), body=new ByteArrayOutputStream();
        DataOutputStream hdr=new DataOutputStream(head);
        hdr.writeInt(0x46417243);hdr.writeInt(len-8);hdr.writeInt(16);
        for(Map.Entry<String,byte[]> e:parts.entrySet()){
            ByteArrayOutputStream out=new ByteArrayOutputStream();
            try(GZIPOutputStream gz=new GZIPOutputStream(out)){gz.write(e.getValue());}
            hdr.write(e.getKey().getBytes(StandardCharsets.UTF_8));hdr.writeByte(0);
            hdr.writeInt(offset+body.size());hdr.writeInt(out.size());hdr.writeInt(e.getValue().length);
            out.writeTo(body);body.write(new byte[(-body.size())&15]);
        }
        hdr.write(new byte[offset-len]);body.writeTo(head);
        require(head.size()<=LIMIT);return head.toByteArray();
    }
}
