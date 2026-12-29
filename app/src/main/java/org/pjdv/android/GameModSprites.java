package org.pjdv.android;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Join classic Switch sprite databases. Only portraits (looked up by name)
 * can move. Song/animation IDs remain pinned, including referenced AET sets. */
final class GameModSprites {
    static boolean registry(String rel) {
        return rel.matches("rom_(?:switch(?:_[a-z0-9]+)?|ps4(?:_patch)?)/(?:dlc[0-9]+/)?rom/2d/spr_db\\.bin");
    }
    private static final int LIMIT=8<<20, MAX_ROWS=4096, MAX_MEMBERS=100000;
    private static IOException conflict(String detail) {
        return new GameModAnalysis.Problem(GameModAnalysis.Kind.CONFLICT,"Conflict: sprite registry / "+detail);
    }
    static final class Member {
        int id;
        final String name;
        final int info;
        Member(int id,String name,int info){this.id=id;this.name=name;this.info=info;}
    }
    static final class Row {
        int id;
        final String name,file;
        final ArrayList<Member> members=new ArrayList<>();
        final boolean portrait;
        Row(int id,String name,String file) {
            this.id=id;this.name=name;this.file=file;
            portrait=name.matches("SPR_(?:SEL_MD[0-9]+CMN|CMNITM_THMB[0-9]+)");
        }
        boolean includes(Row other) {
            if(id!=other.id || !file.equals(other.file) || members.size()<other.members.size())return false;
            for(int i=0;i<other.members.size();i++) {
                Member a=members.get(i),b=other.members.get(i);
                if(a.id!=b.id || !a.name.equals(b.name) || a.info!=b.info)return false;
            }
            return true;
        }
    }
    private static void check(boolean ok)throws IOException {
        if(!ok)throw conflict("invalid or unsupported spr_db.bin");
    }
    private static final class Table {
        final ByteBuffer data;
        int textBudget=LIMIT;
        Table(Path source)throws IOException {
            check(Files.isRegularFile(source,LinkOption.NOFOLLOW_LINKS) && Files.size(source)<=LIMIT);
            data=ByteBuffer.wrap(Files.readAllBytes(source)).order(ByteOrder.LITTLE_ENDIAN);
        }
        String text(int field)throws IOException {
            int p=data.getInt(field),e=p;
            check(p>0 && p<data.limit());
            while(e<data.limit() && e-p<4096 && data.get(e)!=0)e++;
            check(e>p && e<data.limit() && data.get(e)==0 && (textBudget-=e-p)>=0);
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data.array(),p,e-p)).toString();
        }
        List<Row> read()throws IOException {
            check(data.limit()>=16);
            int n=data.getInt(0),so=data.getInt(4),m=data.getInt(8),mo=data.getInt(12);
            check(n>0 && n<=MAX_ROWS && m>=0 && m<=MAX_MEMBERS &&
                    so>=16 && so<=data.limit()-16*n && mo>=so+16*n && mo<=data.limit()-12*m);
            List<Row> rows=new ArrayList<>(n);
            Set<String> names=new HashSet<>(); Set<Integer> ids=new HashSet<>();
            for(int i=0;i<n;i++){
                int q=so+i*16;
                Row r=new Row(data.getInt(q),text(q+4),text(q+8));
                check(data.getInt(q+12)==i && r.id>=0 && ids.add(r.id) && names.add(r.name));
                rows.add(r);
            }
            ids.clear();
            for(int i=0;i<m;i++){
                int q=mo+i*12,info=data.getInt(q+8),index=(info>>>16)&4095,id=data.getInt(q);
                check((info&0xe0000000)==0 && index<n && id>=0 && ids.add(id));
                rows.get(index).members.add(new Member(id,text(q+4),info&0x1000ffff));
            }
            // Texture and sprite rows can be interleaved differently in otherwise identical tables.
            for(Row r:rows)r.members.sort(Comparator.comparingInt(v->v.id));
            return rows;
        }
    }
    private final LinkedHashMap<String,Row> rows=new LinkedHashMap<>();
    private int total;
    void add(Path db)throws IOException {
        for(Row row:new Table(db).read()){
            Row old=rows.get(row.name);
            if(old!=null){
                if(old.includes(row))continue;
                if(row.name.equals("SPR_SEL_PVTMB") && row.includes(old)) {
                    // An extended song atlas replaces only the stock subset.
                } else if(row.portrait && row.id==old.id && row.file.equals(old.file) &&
                        row.members.size()==2 && old.members.size()==2) {
                    // Some PC portrait conversions keep the sprite but replace its
                    // single stock texture with a local MERGE_* texture.
                    Member a=old.members.get(0),b=row.members.get(0);
                    if((a.info&0x10000000)!=0) a=old.members.get(1);
                    if((b.info&0x10000000)!=0) b=row.members.get(1);
                    if(a.id!=b.id || a.info!=b.info || !a.name.equals(b.name) || a.info!=0)throw conflict(row.name);
                    Member x=old.members.get(0)==a?old.members.get(1):old.members.get(0);
                    Member y=row.members.get(0)==b?row.members.get(1):row.members.get(0);
                    if(x.info!=0x10000000 || x.info!=y.info || x.name.startsWith("MERGE_")==y.name.startsWith("MERGE_"))
                        throw conflict(row.name);
                    if(x.name.startsWith("MERGE_"))continue;
                } else throw conflict(row.name);
                total-=old.members.size();
            }
            total+=row.members.size();
            rows.put(row.name,row);
            check(rows.size()<=MAX_ROWS && total<=MAX_MEMBERS);
        }
    }
    private static int reserve(Set<Integer> ids,int id,boolean canMove,int[] next)throws IOException {
        if(ids.add(id))return id;
        if(!canMove)throw conflict("pinned ID "+id);
        while(next[0]<Integer.MAX_VALUE && !ids.add(next[0]))next[0]++;
        check(next[0]<Integer.MAX_VALUE);
        return next[0]++;
    }
    private static int text(ByteBuffer out,String name){
        int at=out.position();out.put(name.getBytes(StandardCharsets.UTF_8)).put((byte)0);return at;
    }
    byte[] encode()throws IOException {
        int mo=16+rows.size()*16,p=mo+12*total;
        long size=p;
        int[] set={0},member={0};
        for(Row r:rows.values()){
            check(r.id<Integer.MAX_VALUE);
            set[0]=Math.max(set[0],r.id+1);
            size+=2+r.name.getBytes(StandardCharsets.UTF_8).length+r.file.getBytes(StandardCharsets.UTF_8).length;
            for(Member m:r.members){
                check(m.id<Integer.MAX_VALUE);
                member[0]=Math.max(member[0],m.id+1);
                size+=1+m.name.getBytes(StandardCharsets.UTF_8).length;
            }
        }
        check(size<=LIMIT);
        Set<Integer> setIDs=new HashSet<>(),memberIDs=new HashSet<>();
        for(boolean portraits:new boolean[]{false,true})for(Row r:rows.values())if(r.portrait==portraits){
            r.id=reserve(setIDs,r.id,portraits,set);
            for(Member m:r.members)m.id=reserve(memberIDs,m.id,portraits,member);
        }
        ByteBuffer b=ByteBuffer.allocate((int)size).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(rows.size()).putInt(16).putInt(total).putInt(mo);
        b.position(p);int i=0;
        for(Row row:rows.values()){
            int q=16+16*i;
            b.putInt(q,row.id).putInt(q+4,text(b,row.name)).putInt(q+8,text(b,row.file)).putInt(q+12,i);
            for(Member m:row.members){
                b.putInt(mo,m.id).putInt(mo+4,text(b,m.name)).putInt(mo+8,m.info|(i<<16));mo+=12;
            }
            i++;
        }
        return b.array();
    }
}
