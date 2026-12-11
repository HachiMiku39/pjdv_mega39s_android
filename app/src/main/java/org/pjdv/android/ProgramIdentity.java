package org.pjdv.android;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Reads the identity claimed by a Switch process metadata file. */
public final class ProgramIdentity {
    public static final long MEGA39_JP = 0x0100f3100da46000L;
    private static final int LIMIT = 1024 * 1024;

    public final long titleId;
    public final int mainStackBytes;
    public final int mainPriority;
    public final int mainCore;
    public final int coreMask;
    public final long priorityMask;

    final String[] serviceAccess;

    private ProgramIdentity(long titleId,int mainStackBytes,int mainPriority,int mainCore,int coreMask,long priorityMask,String[] serviceAccess) {
        this.titleId = titleId;
        this.serviceAccess=serviceAccess;
        this.mainStackBytes = mainStackBytes;
        this.mainPriority = mainPriority;
        this.mainCore = mainCore; this.coreMask=coreMask; this.priorityMask=priorityMask;
    }

    private static long[] schedulingMasks(ByteBuffer b,int start,int sectionSize,int tableHeader) throws IOException {
        int offset=b.getInt(start+tableHeader), length=b.getInt(start+tableHeader+4);
        if (offset<tableHeader+8 || length<4 || (length&3)!=0 || offset>sectionSize-length)
            throw new IOException("Invalid kernel capability table");
        long cores=0,priorities=0;
        for (int pos=start+offset;pos<start+offset+length;pos+=4) {
            int entry=b.getInt(pos);
            if ((entry&15)!=7) continue;
            int high=(entry>>>10)&63, low=(entry>>>4)&63, first=(entry>>>16)&255, last=entry>>>24;
            if (cores!=0 || high>low || first>last || last>3) throw new IOException("Invalid CPU capability");
            for (int i=first;i<=last;++i) cores|=1L<<i;
            for (int i=high;i<=low;++i) priorities|=1L<<i;
        }
        if (cores==0) throw new IOException("Missing CPU capability");
        return new long[]{cores,priorities};
    }

    private static java.util.List<String> serviceClients(ByteBuffer b,int section,int size,int table) throws IOException {
        int offset=b.getInt(section+table),length=b.getInt(section+table+4);
        if (offset<table+8 || length<0 || length>4096 || offset>size-length)
            throw new IOException("Invalid service access range");
        java.util.List<String> names=new java.util.ArrayList<>();
        for (int at=section+offset,end=at+length;at<end;) {
            int flags=b.get(at++)&255, count=(flags&7)+1;
            if ((flags&0x78)!=0 || count>end-at) throw new IOException("Invalid service access entry");
            StringBuilder name=new StringBuilder(count);
            for (int i=0;i<count;i++) {
                char c=(char)(b.get(at++)&255);
                if (c<0x21 || c>0x7e || (c=='*' && i!=count-1)) throw new IOException("Invalid service name");
                name.append(c);
            }
            if ((flags&0x80)==0) names.add(name.toString());
        }
        return names;
    }

    public static ProgramIdentity read(InputStream input) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] block = new byte[8192];
        int n;
        while ((n = input.read(block)) != -1) {
            if (n == 0 || n > LIMIT - out.size()) throw new IOException("Invalid NPDM length");
            out.write(block, 0, n);
        }
        ByteBuffer b = ByteBuffer.wrap(out.toByteArray()).order(ByteOrder.LITTLE_ENDIAN);
        if (b.remaining() < 0x80 || b.getInt(0) != 0x4154454d) throw new IOException("Invalid NPDM header");
        if (b.getInt(0x14) != 0) throw new IOException("Unsupported extra kernel resource pool");
        int aci = b.getInt(0x70), aciSize = b.getInt(0x74);
        int acid = b.getInt(0x78), acidSize = b.getInt(0x7c);
        if (aci < 0x80 || aciSize < 0x40 || aci > b.limit() - aciSize ||
            acid < 0x80 || acidSize < 0x240 || acid > b.limit() - acidSize ||
            !(aci + aciSize <= acid || acid + acidSize <= aci)) throw new IOException("Invalid NPDM ranges");
        int descriptor = acid + 0x200;
        if (b.getInt(aci) != 0x30494341 || b.getInt(descriptor) != 0x44494341)
            throw new IOException("Invalid NPDM descriptors");
        long title = b.getLong(aci + 0x10);
        if (Long.compareUnsigned(title, b.getLong(descriptor + 0x10)) < 0 ||
            Long.compareUnsigned(title, b.getLong(descriptor + 0x18)) > 0)
            throw new IOException("NPDM title outside declared range");
        int stack = b.getInt(0x1c);
        if (stack < 4096 || stack > (64 << 20) || (stack & 4095) != 0)
            throw new IOException("Invalid guest main thread stack size");
        int priority = Byte.toUnsignedInt(b.get(0x0e)), core = Byte.toUnsignedInt(b.get(0x0f));
        if (priority > 63 || core > 3) throw new IOException("Invalid guest main thread scheduling");
        long[] caps=schedulingMasks(b,aci,aciSize,0x30), permitted=schedulingMasks(b,acid,acidSize,0x230);
        if ((caps[0]&~permitted[0])!=0 || (caps[1]&~permitted[1])!=0 || (caps[0]&(1L<<core))==0 ||
            (caps[1]&(1L<<priority))==0) throw new IOException("Main thread exceeds CPU capabilities");
        var clients=serviceClients(b,aci,aciSize,0x28);
        var permittedClients=serviceClients(b,acid,acidSize,0x228);
        for (String name:clients) {
            boolean ok=false;
            for (String allowed:permittedClients) {
                if (allowed.equals(name) || (allowed.endsWith("*") && name.startsWith(allowed.substring(0,allowed.length()-1))))
                    { ok=true; break; }
            }
            if (!ok) throw new IOException("Service exceeds access descriptor");
        }
        return new ProgramIdentity(title,stack,priority,core,(int)caps[0],caps[1],clients.toArray(new String[0]));
    }
}
