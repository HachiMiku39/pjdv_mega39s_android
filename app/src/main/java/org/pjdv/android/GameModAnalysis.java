package org.pjdv.android;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.regex.*;
import java.util.zip.*;

/** Structural preflight for archives and directories. Never loads package code. */
public final class GameModAnalysis {
    public enum Kind { SWITCH_LAYER, NEEDS_CONVERSION, WINDOWS_ONLY, WRONG_TITLE, UNSUPPORTED, CONFLICT }
    public static final class Problem extends IOException {
        public final Kind kind;
        public Problem(Kind kind, String detail) { super(detail); this.kind = kind; }
    }
    public final Kind kind;
    public final String detail;
    public final int assetCount;
    public final long assetBytes;
    private GameModAnalysis(Kind kind, String detail, int count, long bytes) {
        this.kind = kind;
        this.detail = detail;
        this.assetCount = count;
        this.assetBytes = bytes;
    }
    void requireLayer() throws Problem {
        if (kind != Kind.SWITCH_LAYER) throw new Problem(kind, detail);
    }
    static final int MAX_ENTRIES = 200_000;
    static final int MAX_CONFIG = 1 << 20;
    static final long MAX_BYTES = 64L << 30;
    private static final Pattern NS = Pattern.compile("rom_(?:switch|ps4)(?:_patch|_dlc|_cn|_tw|_kr|_en|_jp)?");
    private static final Pattern TITLE_ID = Pattern.compile("(?i)[a-f0-9]{16}");
    private static final Pattern DLL = Pattern.compile("(?im)^\\s*dll\\s*=\\s*\\[([^\\]]{0,65536})\\]");
    private static final Pattern PLUGIN = Pattern.compile("(?i)[\"']([^\"'\\r\\n]+\\.(?:dll|asi))[\"']");
    private static final Pattern CODE = Pattern.compile("(?i).*\\.(?:nso|nro|kip|kip1|so|ips|pchtxt|dylib|sh|py|class|jar|dex|apk)");
    private static final Pattern WINDOWS = Pattern.compile("(?i).*\\.(?:dll|asi|exe|cmd|bat|ps1)");
    private static String[] path(String name, boolean directory) throws IOException {
        if (directory && name.endsWith("/")) name = name.substring(0,name.length()-1);
        if (name.length() > 1024 || name.indexOf('\\') >= 0 || name.indexOf(':') >= 0 ||
            name.chars().anyMatch(Character::isISOControl)) throw new IOException("Invalid Mod resource path");
        String[] parts=name.split("/",-1);
        if(parts.length>64) throw new IOException("Too many nested Mod directories");
        for(String p:parts) if(p.isEmpty() || p.equals(".") || p.equals("..")) throw new IOException("Invalid Mod resource path");
        return parts;
    }
    static String containerPrefix(String folderName) {
        return folderName.equals("romfs") || folderName.equals("overlay") ? folderName+"/" : "";
    }
    static boolean config(String key) { return key.equals("config.toml") || key.endsWith("/config.toml"); }
    static final class Scan {
        private final NavigableSet<String> assets = new TreeSet<>();
        private final Set<String> unwrappedGenericRoots = new HashSet<>();
        private String prefix, plugin, executable, code, wrong, invalid;
        private boolean pc, newClassics, configured, platformNamespace;
        private int count;
        private long bytes, pathChars;
        void config(String key, byte[] data) {
            String s = new String(data,StandardCharsets.UTF_8);
            if(s.startsWith("\uFEFF")) s=s.substring(1);
            StringBuilder clean=new StringBuilder(s.length());
            char quote=0;
            boolean comment=false;
            for(int j=0;j<s.length();j++){
                char c=s.charAt(j);
                if(c=='\n'){comment=false;clean.append(c);continue;}
                if(comment)continue;
                if(quote==0 && c=='#'){comment=true;continue;}
                if((c=='\'' || c=='"') && (j==0 || s.charAt(j-1)!='\\')){
                    if(quote==c)quote=0;else if(quote==0)quote=c;
                }
                clean.append(c);
            }
            Matcher m=DLL.matcher(clean);
            if(m.find()){
                Matcher binary=PLUGIN.matcher(m.group(1));
                if(binary.find())plugin=binary.group(1);
            }
            newClassics |= clean.toString().toLowerCase(Locale.ROOT).contains("new classics");
        }
        String add(String name, boolean dir, long size) throws IOException {
            if(++count>MAX_ENTRIES || (pathChars+=name.length()) > (16<<20))
                throw new IOException("Mod file list exceeds limit");
            String[] parts=path(name,dir);
            for(String p:parts) if(p.equals("__MACOSX") || p.startsWith("._") || p.equals(".DS_Store"))return null;
            if(dir)return null;
            if(size>MAX_BYTES) throw new IOException("Mod file exceeds size limit");
            String leaf=parts[parts.length-1];
            int fs=-1, ns=-1;
            for(int i=0;i<parts.length-1;i++){
                String p=parts[i];
                if(p.equalsIgnoreCase("exefs"))code="exefs";
                if(p.equals("romfs") && fs<0)fs=i;
                if(NS.matcher(p).matches() && ns<0)ns=i;
            }
            if(WINDOWS.matcher(leaf).matches())executable=leaf;
            if(CODE.matcher(leaf).matches())code=leaf;
            configured |= GameModAnalysis.config(name);
            int anchor = fs>=0 ? fs : ns;
            for(int i=0;i<anchor;i++)
                if(TITLE_ID.matcher(parts[i]).matches() && !GameModStore.TITLE.equalsIgnoreCase(parts[i])) wrong=parts[i];
            int start;
            if(fs>=0){
                start=fs+1;
                if(!(parts[start].equals("rom") || NS.matcher(parts[start]).matches())){
                    invalid="Unrecognized resource namespace in romfs";return null;
                }
            }else if(ns>=0){
                // A Windows tree may itself contain an asset directory named rom_switch.
                // Only normalize a layer outside a raw PC rom/ or tool/example subtree.
                for(int i=0;i<ns;i++){
                    String part=parts[i].toLowerCase(Locale.ROOT);
                    if(part.equals("rom") || part.equals("tools") || part.equals("examples") || part.equals("samples")){
                        pc|=part.equals("rom");
                        return null;
                    }
                }
                start=ns;
                platformNamespace=true;
            }else{
                int generic=Arrays.asList(parts).indexOf("rom");
                if(generic<0)return null;
                pc=true;
                if(generic>0 && parts[generic-1].equals("overlay")) {
                    // An explicitly prepared overlay can contain generic assets beside platform-specific ones.
                    start=generic;
                }else{
                    unwrappedGenericRoots.add(String.join("/",Arrays.copyOf(parts,generic)));
                    return null;
                }
            }
            String group=String.join("/",Arrays.copyOf(parts,start));
            if(prefix==null)prefix=group;
            else if(!prefix.equals(group))invalid="Several separate Switch layers; select one package";
            String relative=String.join("/",Arrays.copyOfRange(parts,start,parts.length));
            String folded=relative.toLowerCase(Locale.ROOT);
            String child=assets.ceiling(folded+"/");
            if((child!=null && child.startsWith(folded+"/")) || !assets.add(folded))
                throw new Problem(Kind.CONFLICT,"Repeated resource or directory: "+relative);
            for(int slash=folded.indexOf('/');slash!=-1;slash=folded.indexOf('/',slash+1)){
                String parent=folded.substring(0,slash);
                if(assets.contains(parent))throw new Problem(Kind.CONFLICT,"Resource is also a directory: "+parent);
            }
            if(size>=0){if(size>MAX_BYTES-bytes)throw new IOException("Mod size exceeds limit");bytes+=size;}
            return relative;
        }
        GameModAnalysis finish(){
            if(wrong!=null)return result(Kind.WRONG_TITLE,"Different game title ID: "+wrong);
            if(invalid!=null)return result(Kind.UNSUPPORTED,invalid);
            if(executable!=null && !assets.isEmpty())return result(Kind.UNSUPPORTED,"Mixed executable and Switch resources: "+executable);
            if(code!=null)return result(Kind.UNSUPPORTED,"Requires executable patches: "+code);
            if(plugin!=null)return result(Kind.WINDOWS_ONLY,"Windows loader plugin: "+plugin);
            if(!assets.isEmpty()){
                if(unwrappedGenericRoots.contains(prefix))
                    return result(Kind.UNSUPPORTED,"Mixed raw namespaces: put the complete resource tree inside romfs");
                if(pc && !platformNamespace && prefix!=null && (prefix.equals("overlay") || prefix.endsWith("/overlay")))
                    return result(Kind.NEEDS_CONVERSION,"Generic data without a Switch namespace");
                return result(Kind.SWITCH_LAYER,"Switch resource layer");
            }
            if(pc)return result(Kind.NEEDS_CONVERSION,newClassics?"PC data requires conversion and New Classics gameplay":"PC resources require conversion to Switch format");
            if(executable!=null)return result(Kind.WINDOWS_ONLY,"Windows executable: "+executable);
            if(configured)return result(Kind.UNSUPPORTED,"Desktop Mod configuration contains no game resource files");
            return result(Kind.UNSUPPORTED,"No recognized Switch or PC Mod resources");
        }
        private GameModAnalysis result(Kind kind,String text){return new GameModAnalysis(kind,text,assets.size(),bytes);}
    }
    public static GameModAnalysis inspect(Path source) throws IOException {
        Scan scan=new Scan();
        if(Files.isDirectory(source,LinkOption.NOFOLLOW_LINKS)){
            String prefix=containerPrefix(source.getFileName().toString());
            Files.walkFileTree(source,new SimpleFileVisitor<Path>(){
                @Override public FileVisitResult preVisitDirectory(Path dir,BasicFileAttributes a) throws IOException {
                    if(!dir.equals(source))scan.add(prefix+source.relativize(dir).toString(),true,0);
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFile(Path file,BasicFileAttributes a)throws IOException{
                    if(!a.isRegularFile())throw new Problem(Kind.UNSUPPORTED,"Special file in Mod directory");
                    String name=prefix+source.relativize(file).toString();
                    scan.add(name,false,a.size());
                    if(config(name))try(InputStream in=Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)){scan.config(name,readConfig(in));}
                    return FileVisitResult.CONTINUE;
                }
            });
        }else try(BufferedInputStream in=new BufferedInputStream(Files.newInputStream(source), 64 * 1024)){
            if (!GameModArchive.isRar(in)) {
                try (ZipFile zip = new ZipFile(source.toFile())) { return inspect(zip); }
            }
            byte[] buffer = new byte[64 * 1024];
            GameModArchive.visit(in, (name, dir, size, crc, opener) -> {
                scan.add(name, dir, size);
                if (dir) return;
                try (InputStream data = opener.open()) {
                    if (config(name)) {
                        byte[] metadata = readConfig(data);
                        if (metadata.length != size) throw new GameModArchive.InvalidRar("Incomplete config");
                        scan.config(name, metadata);
                    } else {
                        long bytes = 0;
                        for (int n; (n = data.read(buffer)) != -1; ) {
                            bytes += n;
                            if (bytes > size) throw new GameModArchive.InvalidRar("Invalid entry size");
                        }
                        if (bytes != size) throw new GameModArchive.InvalidRar("Incomplete RAR entry");
                    }
                }
            });
        }
        return scan.finish();
    }
    static GameModAnalysis inspect(ZipFile zip)throws IOException{
        Scan scan=new Scan();
        Enumeration<? extends ZipEntry> entries=zip.entries();
        while(entries.hasMoreElements()){
            ZipEntry e=entries.nextElement();
            scan.add(e.getName(),e.isDirectory(),e.getSize());
            if(!e.isDirectory() && config(e.getName()))try(InputStream in=zip.getInputStream(e)){scan.config(e.getName(),readConfig(in));}
        }
        return scan.finish();
    }
    static byte[] readConfig(InputStream in)throws IOException{
        ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] buf=new byte[8192];
        for(int n;(n=in.read(buf))!=-1;){if(n>MAX_CONFIG-out.size())throw new IOException("Mod config exceeds limit");out.write(buf,0,n);}
        return out.toByteArray();
    }
}
