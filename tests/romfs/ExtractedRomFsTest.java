package org.pjdv.android;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.*;
import java.util.stream.Stream;

/** Exercises public volume reads; the resolver below looks up each component
 * through the on-disk RomFS hash chain, just like an external filesystem client. */
public final class ExtractedRomFsTest {
    static byte[] bytes(ExtractedRomFs volume,long offset,int length) throws IOException {
        byte[] b = new byte[length]; volume.read(offset,b,0,b.length); return b;
    }
    static ByteBuffer read(ExtractedRomFs v,long off,int len) throws IOException {
        return ByteBuffer.wrap(bytes(v,off,len)).order(ByteOrder.LITTLE_ENDIAN);
    }
    static long[] locate(ExtractedRomFs v,String path) throws IOException {
        ByteBuffer header = read(v,0,80);
        if (header.getLong()!=80) throw new IOException("Bad header");
        long[] h = new long[9]; for (int i=0;i<9;i++) h[i]=header.getLong();
        int parent=0;
        String[] parts=path.split("/");
        for (int i=0;i<parts.length;i++) {
            boolean file=i==parts.length-1;
            int table=file ? 4 : 0;
            byte[] target=parts[i].getBytes(StandardCharsets.UTF_8);
            int hash=parent ^ 123456789;
            for (byte b:target) hash = Integer.rotateRight(hash,5) ^ (b&255);
            long bucket=Integer.toUnsignedLong(hash)%(h[table+1]/4);
            int entry=read(v,h[table]+bucket*4,4).getInt();
            boolean found=false;
            while (entry!=-1) {
                if (entry<0 || entry>=h[table+3]) throw new IOException("Invalid table offset");
                long base=h[table+2]+entry;
                int len=file ? 32 : 24;
                ByteBuffer record=read(v,base,len);
                if (record.getInt(0)==parent && record.getInt(len-4)==target.length &&
                        Arrays.equals(bytes(v,base+len,target.length),target)) {
                    if (file) return new long[]{h[8]+record.getLong(8),record.getLong(16)};
                    parent=entry; found=true; break;
                }
                entry=record.getInt(len-8);
            }
            if (!found) throw new FileNotFoundException(parts[i]);
        }
        throw new FileNotFoundException(path);
    }
    static final class FilesSource implements ExtractedRomFs.Source {
        long inputBytes;
        public List<ExtractedRomFs.Entry> children(String directory) throws IOException {
            List<ExtractedRomFs.Entry> entries=new ArrayList<>();
            try (Stream<Path> s=Files.list(Paths.get(directory))) {
                for (Path p : (Iterable<Path>)s::iterator) {
                    BasicFileAttributes a=Files.readAttributes(p,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
                    if (a.isRegularFile() || a.isDirectory())
                        entries.add(new ExtractedRomFs.Entry(p.toString(),p.getFileName().toString(),a.isDirectory(),a.size()));
                }
            }
            return entries;
        }
        public void read(String file,long size,long off,byte[] b,int start,int n) throws IOException {
            try (RandomAccessFile f=new RandomAccessFile(file,"r")) {
                if (f.length()!=size) throw new IOException("Changed source");
                f.seek(off); f.readFully(b,start,n); inputBytes += n;
            }
        }
    }
    private static void testReadBoundaries() throws Exception {
        class Small implements ExtractedRomFs.Source {
            int reads;
            boolean cycle, duplicate;
            final byte[] a={11,12,13}, b={21,22};
            public List<ExtractedRomFs.Entry> children(String dir) {
                if (dir.equals("root")) return Arrays.asList(
                        new ExtractedRomFs.Entry("d","rom",true,0),
                        new ExtractedRomFs.Entry("secret","prod.keys",false,999));
                if (cycle) return Collections.singletonList(new ExtractedRomFs.Entry("d","cycle",true,0));
                return Arrays.asList(new ExtractedRomFs.Entry("one","a",false,3),
                        new ExtractedRomFs.Entry("empty","b",false,0),
                        new ExtractedRomFs.Entry("two",duplicate?"a":"c",false,2));
            }
            public void read(String id,long size,long off,byte[] dst,int start,int n) throws IOException {
                byte[] src=id.equals("one")?a:id.equals("two")?b:null;
                if(src==null || size!=src.length) throw new IOException();
                System.arraycopy(src,(int)off,dst,start,n); reads++;
            }
        }
        Small s=new Small();
        ExtractedRomFs v=new ExtractedRomFs(s,"root");
        if (s.reads!=0) throw new AssertionError("File contents read during indexing");
        long[] a=locate(v,"rom/a"), empty=locate(v,"rom/b"), c=locate(v,"rom/c");
        if(empty[1]!=0 || a[0]!=512 || c[0]!=528) throw new AssertionError();
        byte[] cross=bytes(v,510,20), expected=new byte[20];
        expected[2]=11; expected[3]=12; expected[4]=13; expected[18]=21; expected[19]=22;
        if(!Arrays.equals(cross,expected) || s.reads!=2) throw new AssertionError("Cross-file read failed");
        try { locate(v,"prod.keys"); throw new AssertionError("Unexpected resource"); } catch(FileNotFoundException ok) {}
        s.cycle=true;
        try { new ExtractedRomFs(s,"root"); throw new AssertionError("Cycle accepted"); } catch(IOException ok) {}
        s.cycle=false; s.duplicate=true;
        try { new ExtractedRomFs(s,"root"); throw new AssertionError("Ambiguous name accepted"); } catch(IOException ok) {}
    }
    public static void main(String[] args) throws Exception {
        testReadBoundaries();
        FilesSource source=new FilesSource();
        ExtractedRomFs volume=new ExtractedRomFs(source,args[0]);
        int count=0;
        for (int i=1; i<args.length; ++i) {
            long[] found=locate(volume,args[i]);
            MessageDigest original=MessageDigest.getInstance("SHA-256"), virtual=MessageDigest.getInstance("SHA-256");
            Path file=Paths.get(args[0]).resolve(args[i]);
            try(InputStream actual=Files.newInputStream(file)) {
                if(Files.size(file)!=found[1]) throw new IOException("Wrong file size");
                long done=0;
                byte[] buf=new byte[8192];
                for(int n;(n=actual.read(buf))!=-1;done+=n) {
                    original.update(buf,0,n);
                    virtual.update(bytes(volume,found[0]+done,n));
                }
                if(!Arrays.equals(original.digest(),virtual.digest())) throw new IOException("File content mismatch");
            }
            count++;
        }
        try { locate(volume,"complete.json"); throw new AssertionError("Published host metadata"); }
        catch(FileNotFoundException expected) {}
        try { bytes(volume,volume.size(),1); throw new AssertionError("Read past end"); }
        catch(IOException expected) {}
        System.out.println("virtual_size="+volume.size()+" matched_files="+count+" source_bytes_read="+source.inputBytes);
    }
}
