package org.pjdv.android;

import static org.pjdv.android.GameFontFarc.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.regex.*;
import java.util.zip.GZIPInputStream;

/** Adds OFL glyphs to the player's own fontmap and scopes aliases to display text. */
final class GoogleFontRecipe {
    private final DataInputStream recipe;
    private final ScopedGameFont.Sources sources;
    private final Path overlay;
    private final char[] aliases=new char[65536];
    private final ArrayList<String> manifest=new ArrayList<>();
    private static final String LOCALE="(?:_(?:en|cn|tw|kr|jp))?";
    private static final Pattern PV=Pattern.compile("pv_[0-9]+\\.(?:song_name"+LOCALE+"|lyric"+LOCALE+"\\.[0-9]+|another_song\\.[0-9]+\\.name"+LOCALE+")");
    private static final Pattern MODULE=Pattern.compile("module\\.[0-9]+\\.name"), LIST=Pattern.compile("pv_list\\.[0-9]+\\.name");
    private GoogleFontRecipe(DataInputStream r,ScopedGameFont.Sources s,Path o){recipe=r;sources=s;overlay=o;}
    static void apply(InputStream in,String locale,ScopedGameFont.Sources sources,Path stage) throws IOException {
        try(DataInputStream r=new DataInputStream(new GZIPInputStream(in))){
            new GoogleFontRecipe(r,sources,stage.resolve("romfs")).generate(locale);
        }catch(IndexOutOfBoundsException | IllegalArgumentException e){throw new IOException("Invalid scoped font layout",e);}
    }
    private int number(int max) throws IOException {int n=recipe.readInt();require(n>=0 && n<=max);return n;}
    private byte[] bytes(int max) throws IOException {byte[] b=new byte[number(max)];recipe.readFully(b);return b;}
    private String string() throws IOException {return new String(bytes(256),StandardCharsets.UTF_8);}
    private String path() throws IOException {String s=string();require(ScopedGameFont.resourceName(s));return s;}
    private byte[] source(String path,boolean optional) throws IOException {
        InputStream stream;
        try{stream=sources.openWinning(path);}catch(FileNotFoundException e){if(optional)return null;throw e;}
        if(stream==null && optional)return null;
        require(stream!=null);
        try(InputStream in=stream){return read(in,LIMIT);}
    }
    private static String sha(byte[] b){
        try {byte[] d=MessageDigest.getInstance("SHA-256").digest(b);
            StringBuilder out=new StringBuilder(64);for(byte x:d){out.append(Character.forDigit((x>>>4)&15,16));out.append(Character.forDigit(x&15,16));}return out.toString();
        }catch(NoSuchAlgorithmException e){throw new AssertionError(e);}
    }
    private void save(String path,byte[] base,byte[] edited) throws IOException {
        if(Arrays.equals(base,edited))return;
        require(edited.length<=LIMIT);
        Path output=overlay.resolve(path);Files.createDirectories(output.getParent());
        Files.write(output,edited,StandardOpenOption.CREATE_NEW);
        manifest.add(path+"\t"+sha(base)+"\t"+sha(edited));
    }
    private void generate(String lang) throws IOException {
        require(recipe.readInt()==0x50464e31 && string().equals(lang));
        for(int n=number(4096);n>0;n--){
            int code=number(0xffff),alias=number(0xf7ff);require(alias>=0xe800 && aliases[code]==0);aliases[code]=(char)alias;
        }
        for(int n=number(16);n>0;n--){
            String path=path(),hash=string();byte[] base=source(path,false);require(hash.equals(sha(base)));
            Map<String,byte[]> entries=unpack(base);require(entries.size()==1);
            Map.Entry<String,byte[]> entry=entries.entrySet().iterator().next();
            entry.setValue(map(entry.getValue()));save(path,base,pack(entries));
        }
        for(int n=number(24);n>0;n--){
            String path=path(),hash=string(); int y=number(16384),w=number(16384),h=number(16384);
            byte[] band=bytes(16<<20), base=source(path,false);require(hash.equals(sha(base)) && band.length==w*h);
            Map<String,byte[]> entries=unpack(base);require(entries.size()==1);
            Map.Entry<String,byte[]> entry=entries.entrySet().iterator().next();
            entry.setValue(sprite(entry.getValue(),y,w,h,band));save(path,base,pack(entries));
        }
        for(int n=number(1024);n>0;n--){
            String path=path();byte[] base=source(path,true);if(base==null)continue;
            if(path.endsWith(".txt"))save(path,base,text(base,PV));
            else{
                Map<String,byte[]> parts=unpack(base);
                String name=path.endsWith("/gm_module_tbl.farc")?"gm_module_id.bin":"gm_pv_list.bin";
                if(!parts.containsKey(name)) continue;
                byte[] old=parts.get(name), next=text(old,name.equals("gm_module_id.bin")?MODULE:LIST);
                if(!Arrays.equals(next,old)){parts.put(name,next);save(path,base,pack(parts));}
            }
        }
        for(int n=number(32);n>0;n--){
            String path=path(),hash=string();int[] slots=new int[number(65536)];for(int j=0;j<slots.length;j++)slots[j]=number(65535);
            byte[] base=source(path,true);
            if(base!=null && hash.equals(sha(base)))save(path,base,strings(base,slots));
        }
        require(recipe.read()==-1 && !manifest.isEmpty());
        Collections.sort(manifest);manifest.add(0,lang);manifest.add(0,"pjdv-scoped-font-v1");
        Files.write(overlay.getParent().resolve("pjdv-font.tsv"),manifest,StandardCharsets.UTF_8,StandardOpenOption.CREATE_NEW);
        ScopedGameFont.verifyPackage(overlay.getParent(),lang);
    }
    private byte[] map(byte[] orig) throws IOException {
        require(be(orig,0)==0x464d4833);
        byte[] header=orig.clone();ByteArrayOutputStream extra=new ByteArrayOutputStream();
        for(int rows=number(256);rows>0;rows--){
            int p=number(header.length-28);byte[] add=bytes(32768);
            int count=le(header,p+20), start=le(header,p+24);
            require(count>=0 && count<=65536 && add.length%8==0 && start>=0 && start<=orig.length-count*8);
            Map<Integer,byte[]> sorted=new TreeMap<>();
            for(byte[] records:new byte[][]{part(orig,start,count*8),add}){
                for(int j=0;j<records.length;j+=8){
                    int key=(records[j]&255)|((records[j+1]&255)<<8);
                    require(sorted.put(key,part(records,j,8))==null);
                }
            }
            extra.write(new byte[(-(header.length+extra.size()))&15]);
            put(header,p+20,sorted.size());put(header,p+24,header.length+extra.size());
            for(byte[] record:sorted.values())extra.write(record);
            require(extra.size()<=LIMIT-header.length);
        }
        ByteArrayOutputStream out=new ByteArrayOutputStream();out.write(header);extra.writeTo(out);return out.toByteArray();
    }
    private static int append(ByteArrayOutputStream out,byte[] b,int align) throws IOException {
        out.write(new byte[(-out.size())&(align-1)]);int off=out.size();out.write(b);return off;
    }
    private static int label(ByteArrayOutputStream out,byte[] raw,int table) throws IOException {
        int a=le(raw,table),z=end(raw,a);byte[] pointer=new byte[4];
        put(pointer,0,append(out,part(raw,a,z-a+1),1));return append(out,pointer,4);
    }
    private static byte[] sprite(byte[] raw,int first,int bw,int bh,byte[] band) throws IOException {
        require(le(raw,0)==0 && le(raw,8)==1 && le(raw,12)==1 && first%4==0 && bw%4==0 && bh%4==0);
        int tx=le(raw,4),t=tx+le(raw,tx+12),w=le(raw,t+20),h=le(raw,t+24),nh=Math.max(h,first+bh);
        require(le(raw,t)==0x04505854 && le(raw,t+16)==0x02505854 && le(raw,t+28)==9 && w>=bw && h>=38
                && w<=16384 && nh<=16384 && w%4==0 && h%4==0 && (long)w*nh<LIMIT-4096 && w*h==le(raw,t+36));
        byte[] tex=new byte[40+w*nh];System.arraycopy(raw,t,tex,0,40);
        System.arraycopy(raw,t+40,tex,40+w*(nh-h),w*h);put(tex,24,nh);put(tex,36,w*nh);
        int by=(nh-first-bh)/4;
        for(int i=0;i<bh/4;i++)System.arraycopy(band,i*bw*4,tex,40+(by+i)*w*4,bw*4);
        byte[] row=part(raw,le(raw,16),40);if(nh>h)put(row,36,Float.floatToIntBits(nh));
        ByteArrayOutputStream out=new ByteArrayOutputStream();out.write(new byte[32]);
        int so=append(out,row,16),mo=append(out,part(raw,le(raw,28),8),16),tn=label(out,raw,le(raw,20)),sn=label(out,raw,le(raw,24));
        byte[] txh=new byte[16];put(txh,0,0x03505854);put(txh,4,1);put(txh,8,0x01010101);put(txh,12,16);
        int nt=append(out,txh,16);append(out,tex,4);byte[] dst=out.toByteArray();
        int[] head={0,nt,1,1,so,tn,sn,mo};for(int i=0;i<head.length;i++)put(dst,i*4,head[i]);return dst;
    }
    private String encoded(String input) {
        StringBuilder out=new StringBuilder(input.length());boolean escaped=false;
        for(int j=0;j<input.length();j++){
            char c=input.charAt(j);out.append(!escaped && c!='\\' && aliases[c]!=0?aliases[c]:c);
            escaped=!escaped && c=='\\';
        }
        return out.toString();
    }
    private byte[] text(byte[] raw,Pattern keys) throws IOException {
        ByteArrayOutputStream out=new ByteArrayOutputStream(raw.length);
        for(int pos=0;pos<raw.length;){
            int z=pos;while(z<raw.length && raw[z]!=10)z++;
            int valueEnd=z>pos && raw[z-1]==13?z-1:z;
            int start=(pos==0 && raw.length>=3 && raw[0]==(byte)0xef && raw[1]==(byte)0xbb && raw[2]==(byte)0xbf)?3:pos;
            int eq=start;while(eq<valueEnd && eq-start<160 && raw[eq]!=61)eq++;
            int next=z<raw.length?z+1:z;
            if(eq<valueEnd && raw[eq]==61 && keys.matcher(new String(raw,start,eq-start,StandardCharsets.UTF_8)).matches()){
                out.write(raw,pos,eq+1-pos);out.write(encoded(new String(raw,eq+1,valueEnd-eq-1,StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8));out.write(raw,valueEnd,next-valueEnd);
            }else out.write(raw,pos,next-pos);
            require(out.size()<=LIMIT);pos=next;
        }
        return out.toByteArray();
    }
    private byte[] strings(byte[] original,int[] slots) throws IOException {
        byte[] header=original.clone();ByteArrayOutputStream tail=new ByteArrayOutputStream();
        int count=le(original,0)/4;require(count>=0 && count<=65536);
        for(int i:slots){
            require(i>0 && i<count);int at=le(original,4*i);if(at==0)continue;
            String src=new String(original,at,end(original,at)-at,StandardCharsets.UTF_8),changed=encoded(src);
            if(changed.equals(src))continue;
            put(header,4*i,original.length+tail.size());tail.write(changed.getBytes(StandardCharsets.UTF_8));tail.write(0);
            require(tail.size()<=LIMIT-original.length);
        }
        ByteArrayOutputStream out=new ByteArrayOutputStream();out.write(header);tail.writeTo(out);return out.toByteArray();
    }
}
