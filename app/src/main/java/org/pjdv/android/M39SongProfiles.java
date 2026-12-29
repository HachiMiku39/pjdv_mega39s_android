package org.pjdv.android;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.*;
import java.util.*;
import java.util.regex.*;

/** Stable namespace for a set of Switch layers. Never select by slot/order. */
final class M39SongProfiles {
    static final int MAX_ID=24575, MAX_EXTRA=2048;
    private static final Pattern NAME=Pattern.compile("^\\s*pv_([0-9]+)\\.song_name\\s*=");
    static native boolean attach(String domain);
    private static native boolean bindRows(int[] rows, byte[] defaults, boolean unlock);
    final String domain;
    final int[] ids;
    final Path root;
    private M39SongProfiles(Path home, String digest, SortedSet<Integer> numbers) {
        domain=digest;ids=numbers.stream().mapToInt(Integer::intValue).toArray();
        root=domain.isEmpty()?home:home.resolve("PjdvMods/profiles").resolve(domain);
    }
    static M39SongProfiles plan(Path home) throws IOException {
        home=home.toRealPath();
        Path mounts=home.resolve("load").resolve(GameModStore.TITLE);
        SortedSet<Integer> numbers=new TreeSet<>();
        Map<Integer,String> pvOwners=new HashMap<>();
        Map<String,String> pvDbHash=new HashMap<>();
        SortedMap<String,Path> files=new TreeMap<>();
        if(Files.isDirectory(mounts)){
            if(!mounts.toRealPath().equals(mounts))throw new IOException("Linked Mod mount");
            try(DirectoryStream<Path> entries=Files.newDirectoryStream(mounts,"PJDV Mod - *")){
                for(Path pack: entries){
                    String packName=pack.getFileName().toString();
                    Path base=pack.resolve("romfs");
                    if(!Files.isDirectory(base) || !base.toRealPath().equals(base))throw new IOException("Invalid layer");
                    files.put(packName+"/",base);
                    Map<Integer,String> packPvNames=new HashMap<>();
                    Files.walkFileTree(base,new SimpleFileVisitor<Path>(){
                        @Override public FileVisitResult visitFile(Path path,BasicFileAttributes a)throws IOException{
                            if(!a.isRegularFile())throw new IOException("Invalid Mod entry");
                            String name=path.getFileName().toString().toLowerCase(Locale.ROOT);
                            boolean db=name.equals("pv_db.txt")||name.equals("mod_pv_db.txt");
                            if(db || name.endsWith(".dsc") || name.equals("gm_pv_list_tbl.farc")){
                                if(a.size()>(32L<<20)||files.size()>50000)throw new IOException("Oversized song metadata");
                                files.put(mounts.relativize(path).toString(),path);
                                if(db){
                                    String rel=base.relativize(path).toString().replace('\\','/');
                                    String hash=fileSha256(path);
                                    String prevHash=pvDbHash.putIfAbsent(rel,hash);
                                    boolean identicalMergedDb=prevHash!=null && prevHash.equals(hash);
                                    try(BufferedReader r=Files.newBufferedReader(path,StandardCharsets.UTF_8)){
                                        for(String line;(line=r.readLine())!=null;){
                                            Matcher m=NAME.matcher(line);
                                            if(m.find()){
                                                int id=add(numbers,m.group(1));
                                                if(id>0 && !identicalMergedDb){
                                                    String val=line.substring(line.indexOf('=')+1);
                                                    packPvNames.put(id,val);
                                                    String priorOwner=pvOwners.get(id);
                                                    if(priorOwner!=null && !priorOwner.equals(packName)){
                                                        throw new GameModAnalysis.Problem(GameModAnalysis.Kind.CONFLICT,
                                                            "Conflict: duplicate PV "+id+" in "+priorOwner+" + "+packName);
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            return FileVisitResult.CONTINUE;
                        }
                    });
                    for(Integer id:packPvNames.keySet()) pvOwners.put(id,packName);
                }
            }
        }
        if(files.isEmpty())return new M39SongProfiles(home,"",numbers);
        try{
            MessageDigest sha=MessageDigest.getInstance("SHA-256");
            for(Map.Entry<String,Path> e:files.entrySet()){
                sha.update(e.getKey().getBytes(StandardCharsets.UTF_8));sha.update((byte)0);
                if(e.getKey().endsWith("/"))continue;
                sha.update(fileSha256Bytes(e.getValue()));
            }
            StringBuilder hex=new StringBuilder();
            for(byte b:sha.digest())hex.append(String.format(Locale.ROOT,"%02x",b&255));
            return new M39SongProfiles(home,hex.toString(),numbers);
        }catch(NoSuchAlgorithmException e){throw new AssertionError(e);}
    }
    private static byte[] fileSha256Bytes(Path file)throws IOException{
        String key=file.toString()+"\t"+Files.size(file)+"\t"+Files.getLastModifiedTime(file,LinkOption.NOFOLLOW_LINKS).toMillis();
        byte[] cached=hashCache.get(key);
        if(cached!=null)return cached;
        try{
            MessageDigest content=MessageDigest.getInstance("SHA-256");
            byte[] buf=new byte[65536];
            try(InputStream in=Files.newInputStream(file)){
                for(int n;(n=in.read(buf))!=-1;)content.update(buf,0,n);
            }
            byte[] digest=content.digest();
            if(hashCache.size()>4096)hashCache.clear();
            hashCache.put(key,digest);
            return digest;
        }catch(NoSuchAlgorithmException e){throw new AssertionError(e);}
    }
    private static String fileSha256(Path file)throws IOException{
        byte[] d=fileSha256Bytes(file);
        StringBuilder sb=new StringBuilder(64);
        for(byte b:d)sb.append(String.format(Locale.ROOT,"%02x",b&255));
        return sb.toString();
    }
    private static final Map<String,byte[]> hashCache=Collections.synchronizedMap(new LinkedHashMap<>());
    private static int add(Set<Integer> ids,String text)throws IOException{
        int id;
        try{id=Integer.parseInt(text);}catch(NumberFormatException e){throw new IOException("Invalid PV number",e);}
        if(id>MAX_ID)throw new IOException("PV number out of range");
        if(id>0 && ids.add(id) && ids.size()>MAX_EXTRA+300)throw new IOException("Too many PVs");
        return id;
    }
    // The ordinary profile lease must cover both selection and native shutdown.
    void prepare() throws IOException{
        if(domain.isEmpty())return;
        Path nand=root.resolve("nand");
        Files.createDirectories(nand);
        if(!nand.equals(nand.toRealPath()))throw new IOException("Invalid save directory");
    }
    void seed(Path home,String relative)throws IOException{
        if(domain.isEmpty())return;
        String r=relative.startsWith("/")?relative.substring(1):relative;
        if(!r.startsWith("user/save/")||r.contains(".."))throw new IOException("Invalid relative save");
        Path from=home.toRealPath().resolve("nand").resolve(r),to=root.resolve("nand").resolve(r);
        if (Files.exists(to.resolve("sys.dat")) || Files.exists(to.resolve("pl.dat"))) {
            if (!to.equals(to.toRealPath()) || !Files.isRegularFile(to.resolve("sys.dat"),LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(to.resolve("pl.dat"),LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Incomplete profile");
            return;
        }
        if(!Files.exists(from.resolve("sys.dat")))return;
        if(!from.equals(from.toRealPath()))throw new IOException("Invalid save source");
        Files.createDirectories(to);
        if(!to.equals(to.toRealPath()))throw new IOException("Invalid save target");
        // Copy a complete pair only. Never overwrite a previously played profile.
        for(String name:new String[]{"sys.dat","pl.dat"}){
            Path src=from.resolve(name);
            if(!Files.isRegularFile(src,LinkOption.NOFOLLOW_LINKS) ||
               Files.size(src)!=(name.equals("sys.dat")?0x15264c:195768))throw new IOException("Unsupported save");
        }
        Path tmp = Files.createTempDirectory(to.getParent(), ".seed-");
        try {
            for(String name:new String[]{"pl.dat","sys.dat"}) Files.copy(from.resolve(name),tmp.resolve(name));
            // Atomic rename can replace only an empty directory, never a played save.
            Files.move(tmp,to,StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp.resolve("pl.dat"));
            Files.deleteIfExists(tmp.resolve("sys.dat"));
            Files.deleteIfExists(tmp);
        }
    }
    static final class Rows {
        final byte[] defaults=new byte[52];
        final int[] extra;
        Rows(int[] candidates,Path sys) throws IOException {
            Set<Integer> nativeIds=new HashSet<>();
            if(Files.exists(sys)) {
                if(!Files.isRegularFile(sys,LinkOption.NOFOLLOW_LINKS)||Files.size(sys)!=0x15264c)
                    throw new IOException("Unknown native score layout");
                try(RandomAccessFile in=new RandomAccessFile(sys.toFile(),"r")){
                    for(int i=0;i<300;i++){
                        in.seek(4L+4596L*i);
                        int id=Integer.reverseBytes(in.readInt());
                        if(id==-1){
                            in.seek(4L+4596L*i+4544);
                            in.readFully(defaults);
                        }else if(id<=0||id>MAX_ID||!nativeIds.add(id))
                            throw new IOException("Invalid native score row");
                    }
                }
            }
            extra=Arrays.stream(candidates).filter(x->!nativeIds.contains(x)).toArray();
            if(extra.length>MAX_EXTRA)throw new IOException("Too many custom songs");
        }
    }
    boolean configure(String path,boolean unlock) throws IOException {
        if(domain.isEmpty()||ids.length==0)return true;
        String r=path.startsWith("/")?path.substring(1):path;
        if(!r.startsWith("user/save/")||r.contains(".."))throw new IOException("Invalid relative save");
        Path sys=root.resolve("nand").resolve(r).resolve("sys.dat");
        if(!Files.exists(sys))throw new IOException("Create the original save before adding songs");
        Rows rows=new Rows(ids,sys);
        return bindRows(rows.extra,rows.defaults,unlock);
    }
}
