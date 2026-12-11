package org.pjdv.android;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.stream.Stream;
import java.util.zip.*;

/** Data-only Switch LayeredFS packages. Stage on the same volume as the final mount. */
public final class GameModStore {
    public static final String TITLE = "0100F3100DA46000";
    private static final String PREFIX = "PJDV Mod - ";
    private static final long RESERVE = 128L << 20;
    private static final long LIMIT = 64L << 30;
    
    private final Path root, disabled, mounts;

    public GameModStore(Path coreRoot) {
        root = coreRoot;
        disabled = root.resolve("PjdvMods/disabled");
        mounts = root.resolve("load").resolve(TITLE);
    }

    public static final class Item {
        public final String name;
        public final boolean enabled;
        Item(String name, boolean enabled) { this.name = name; this.enabled = enabled; }
    }

    private static String label(String value) throws IOException {
        String name = value.trim().replaceFirst("(?i)\\.zip$", "").trim();
        if (name.isEmpty() || name.startsWith(".") || name.length() > 96
                || name.matches(".*[\\\\/:\\p{Cntrl}].*")) throw new IOException("Invalid package name");
        return name;
    }

    public List<Item> list() throws IOException {
        List<Item> items = new ArrayList<>();
        for (Path parent : new Path[]{disabled, mounts}) {
            if (!Files.isDirectory(parent)) continue;
            try (DirectoryStream<Path> paths = Files.newDirectoryStream(parent, PREFIX + "*")) {
                for (Path path : paths) if (Files.isDirectory(path.resolve("romfs")))
                    items.add(new Item(path.getFileName().toString().substring(PREFIX.length()), parent.equals(mounts)));
            }
        }
        items.sort(Comparator.comparing(i -> i.name, String.CASE_INSENSITIVE_ORDER));
        return items;
    }

    @FunctionalInterface interface Opener { InputStream open() throws IOException; }
    @FunctionalInterface interface Visitor {
        void file(String relative, boolean directory, long size, long crc, Opener opener) throws IOException;
    }
    @FunctionalInterface interface Contents { void visit(Visitor visitor) throws IOException; }

    public String install(String name, InputStream input) throws IOException {
        try (ZipInputStream zip = new ZipInputStream(new BufferedInputStream(input))) {
            return install(name, visitor -> {
                ZipEntry entry;
                while ((entry = zip.getNextEntry()) != null) {
                    // Reading to the end verifies the ZIP CRC and accounts for discarded stream entries.
                    visitor.file(entry.getName(),entry.isDirectory(),entry.getSize(),entry.getCrc(),()->new FilterInputStream(zip){
                        @Override public void close() { /* owned by the outer ZIP stream */ }
                    });
                }
            },true);
        }
    }

    String installZip(String name, ZipFile zip) throws IOException {
        GameModAnalysis.inspect(zip).requireLayer();
        return install(name, visitor -> {
            Enumeration<? extends ZipEntry> entries=zip.entries();
            while(entries.hasMoreElements()){
                ZipEntry entry=entries.nextElement();
                visitor.file(entry.getName(),entry.isDirectory(),entry.getSize(),entry.getCrc(),()->zip.getInputStream(entry));
            }
        },false);
    }

    public String installDirectory(String name, Path source) throws IOException {
        if(!Files.isDirectory(source,LinkOption.NOFOLLOW_LINKS))throw new IOException("Select a regular Mod directory");
        Path base=source.toRealPath();
        Path dest=root.toAbsolutePath().normalize();
        if(base.startsWith(dest) || dest.startsWith(base))throw new IOException("Cannot import a directory containing the Mod store");
        GameModAnalysis.inspect(base).requireLayer();
        String prefix=GameModAnalysis.containerPrefix(base.getFileName().toString());
        return install(name,visitor->Files.walkFileTree(base,new SimpleFileVisitor<Path>(){
            @Override public FileVisitResult preVisitDirectory(Path path,BasicFileAttributes a)throws IOException{
                if(!path.equals(base))visitor.file(prefix+base.relativize(path).toString(),true,0,-1,null);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path path,BasicFileAttributes a)throws IOException{
                if(!a.isRegularFile())throw new IOException("Special file in Mod directory");
                visitor.file(prefix+base.relativize(path).toString(),false,a.size(),-1,()->Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS));
                return FileVisitResult.CONTINUE;
            }
        }),false);
    }

    String install(String rawName, Contents contents, boolean drain) throws IOException {
        synchronized (GameModStore.class) {
            String name = label(rawName);
            for(Item item:list()) if(item.name.equalsIgnoreCase(name))throw new GameModAnalysis.Problem(GameModAnalysis.Kind.CONFLICT,"Already installed: "+item.name);
            Files.createDirectories(disabled);
            try (DirectoryStream<Path> stale = Files.newDirectoryStream(disabled.getParent(), ".import-*")) {
                for (Path path : stale) removeTree(path);
            }
            Path stage = Files.createTempDirectory(disabled.getParent(), ".import-");
            try {
                GameModAnalysis.Scan scan=new GameModAnalysis.Scan();
                long[] total={0}, written={0}, nextSpaceCheck={0};
                byte[] buffer=new byte[64*1024];
                contents.visit((key,dir,size,crc,opener)->{
                    String relative=scan.add(key,dir,size);
                    if(dir && !drain)return;
                    boolean config=!dir && GameModAnalysis.config(key);
                    if(relative==null && !drain && !config)return;
                    Path target=relative==null?null:stage.resolve("romfs").resolve(relative);
                    if(target!=null)Files.createDirectories(target.getParent());
                    ByteArrayOutputStream metadata=config?new ByteArrayOutputStream():null;
                    long read=0; CRC32 checksum=new CRC32();
                    try(InputStream input=opener.open();
                        OutputStream output=target==null?null:Files.newOutputStream(target,StandardOpenOption.CREATE_NEW)) {
                        for(int n;(n=input.read(buffer))!=-1;){
                            if(dir)throw new IOException("Invalid ZIP directory");
                            total[0]+=n;read+=n;
                            if(total[0]>LIMIT)throw new IOException("Mod exceeds import limit");
                            if(output!=null){
                                if(written[0]>=nextSpaceCheck[0]){
                                    long spare=stage.toFile().getUsableSpace()-RESERVE;
                                    if(spare<n)throw new IOException("Insufficient space for Mod resources");
                                    nextSpaceCheck[0]=written[0]+Math.min(8L<<20,spare);
                                }
                                written[0]+=n;
                            }
                            if(config){
                                if(read>GameModAnalysis.MAX_CONFIG)throw new IOException("Mod config exceeds limit");
                                metadata.write(buffer,0,n);
                            }
                            if(crc>=0)checksum.update(buffer,0,n);
                            if(output!=null)output.write(buffer,0,n);
                        }
                    }
                    if((size>=0 && size!=read) || (crc>=0 && crc!=checksum.getValue()))throw new IOException("Incomplete or corrupt Mod resource");
                    if(config)scan.config(key,metadata.toByteArray());
                });
                scan.finish().requireLayer();
                Files.move(stage,disabled.resolve(PREFIX+name),StandardCopyOption.ATOMIC_MOVE);
                return name;
            } finally {removeTree(stage);}
        }
    }

    public void enable(String name, boolean on) throws IOException {
        synchronized (GameModStore.class) {
            String folder = PREFIX + label(name);
            Path from = (on ? disabled : mounts).resolve(folder);
            Path to = (on ? mounts : disabled).resolve(folder);
            Files.createDirectories(to.getParent());
            if (!Files.isDirectory(from.resolve("romfs"))) throw new IOException("Package missing");
            if (on) {
                try (DirectoryStream<Path> active = Files.newDirectoryStream(mounts)) {
                    for (Path other : active) if(Files.isDirectory(other.resolve("romfs"),LinkOption.NOFOLLOW_LINKS)) checkOverlap(from, other);
                }
            }
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
        }
    }

    private static void checkOverlap(Path pack, Path other) throws IOException {
        Path base=pack.resolve("romfs"), peer=other.resolve("romfs");
        Map<String,Boolean> occupied=new HashMap<>();
        try(Stream<Path> paths=Files.walk(peer)){
            Iterator<Path> it=paths.iterator();
            while(it.hasNext()){
                Path p=it.next();
                occupied.put(peer.relativize(p).toString().toLowerCase(Locale.ROOT),Files.isDirectory(p,LinkOption.NOFOLLOW_LINKS));
            }
        }
        try(Stream<Path> paths=Files.walk(base)){
            Iterator<Path> it=paths.iterator();
            while(it.hasNext()){
                Path p=it.next();
                String rel=base.relativize(p).toString();
                Boolean directory=occupied.get(rel.toLowerCase(Locale.ROOT));
                if(directory!=null && !(directory && Files.isDirectory(p,LinkOption.NOFOLLOW_LINKS))){
                    String label=other.getFileName().toString();
                    if(label.startsWith(PREFIX))label=label.substring(PREFIX.length());
                    throw new GameModAnalysis.Problem(GameModAnalysis.Kind.CONFLICT,"Conflict: "+label+" / "+rel);
                }
            }
        }
    }

    private static void removeTree(Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            try (DirectoryStream<Path> children = Files.newDirectoryStream(path)) {
                for (Path child : children) removeTree(child);
            }
        }
        Files.delete(path);
    }
}
