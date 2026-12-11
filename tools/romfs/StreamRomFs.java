package org.pjdv.android;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.*;
import java.util.stream.Stream;

/** Streams a private extracted game volume to stdout; progress and its digest go to stderr. */
public final class StreamRomFs {
    static final class Source implements ExtractedRomFs.Source, AutoCloseable {
        FileChannel current;
        String last;
        public List<ExtractedRomFs.Entry> children(String directory) throws IOException {
            List<ExtractedRomFs.Entry> found=new ArrayList<>();
            try (Stream<Path> paths=Files.list(Paths.get(directory))) {
                for(Path p:(Iterable<Path>)paths::iterator) {
                    BasicFileAttributes a=Files.readAttributes(p,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
                    if (a.isDirectory() || a.isRegularFile())
                        found.add(new ExtractedRomFs.Entry(p.toString(),p.getFileName().toString(),a.isDirectory(),a.size()));
                }
            }
            return found;
        }
        public void read(String id,long expected,long offset,byte[] out,int index,int length) throws IOException {
            if (!id.equals(last)) {
                close();
                current=FileChannel.open(Paths.get(id),StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS);
                if (current.size()!=expected) throw new IOException("File changed during export");
                last=id;
            }
            ByteBuffer target=ByteBuffer.wrap(out,index,length);
            while(target.hasRemaining()) {
                int n=current.read(target,offset);
                if(n<=0) throw new IOException("Unexpected EOF");
                offset+=n;
            }
        }
        public void close() throws IOException {
            last=null;
            if(current!=null) { current.close(); current=null; }
        }
    }
    public static void main(String[] args) throws Exception {
        if(args.length!=1) throw new IOException("Pass the extracted RomFS root");
        try (Source source=new Source(); OutputStream output=new FileOutputStream(FileDescriptor.out)) {
            ExtractedRomFs img=new ExtractedRomFs(source,args[0]);
            System.err.println("size="+img.size());
            MessageDigest sha=MessageDigest.getInstance("SHA-256");
            byte[] block=new byte[1024*1024];
            long mark=0;
            for(long at=0; at<img.size();) {
                int n=(int)Math.min(img.size()-at,block.length);
                img.read(at,block,0,n); output.write(block,0,n); sha.update(block,0,n); at+=n;
                if(at-mark>=(1L<<30)) { System.err.println("sent="+at); mark=at; }
            }
            output.flush();
            StringBuilder text=new StringBuilder();
            for(byte b:sha.digest()) text.append(String.format(Locale.ROOT,"%02x",b&255));
            System.err.println("sha256="+text);
        }
    }
}
