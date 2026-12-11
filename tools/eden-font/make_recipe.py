"""Build a data-only glyph recipe from a local Apple scoped-font conversion.

New records contain private glyph IDs/metrics and BC3 bands rasterized from the
OFL faces. Source textures, text, strings, atlas tables and archive entries are
read again from the player's own effective RomFS on Android.
"""
import argparse, gzip, hashlib, io, struct, subprocess, unicodedata, zlib
from pathlib import Path

def u(b,p):return struct.unpack_from('<I',b,p)[0]
def be(b,p):return struct.unpack_from('>I',b,p)[0]
def dec(b,iv):
    return subprocess.run(['openssl','enc','-d','-aes-128-cbc','-nopad','-K','1372d57b6e9e31eba239b83c1557c6bb','-iv',iv.hex()],input=b,stdout=subprocess.PIPE,check=True).stdout
def archive(b):
    end=be(b,4)+8; out={}
    if b[:4]==b'FARC':
        flags=be(b,8); h=dec(b[32:end],b[16:32]) if flags&4 else b[16:end]
        p=be(h,0)
        for _ in range(be(h,8)):
            z=h.index(0,p); name=h[p:z].decode(); off,n,raw,fl=struct.unpack_from('>4I',h,z+1)
            d=b[off:off+((n+15)&~15 if fl&4 else n)]
            if fl&4:d=dec(d[16:],d[:16])
            if fl&2 and raw!=n:d=zlib.decompress(d,31)
            assert len(d)>=raw; out[name]=d[:raw];p=z+1+be(h,12)
    else:
        assert b[:4] in (b'FArc',b'FArC')
        packed=b[:4]==b'FArC';p=12
        while p<end and b[p]:
            z=b.index(0,p);name=b[p:z].decode();off,n=struct.unpack_from('>II',b,z+1)
            d=b[off:off+n];raw=be(b,z+9) if packed else 0
            out[name]=zlib.decompress(d,31) if raw else d;p=z+1+(12 if packed else 8)
    return out

def mappings(b):
    for i in range(u(b,8)):
        p=u(b,u(b,12)+4*i); n=u(b,p+20); a=u(b,p+24)
        yield p,u(b,p),[b[a+j*8:a+j*8+8] for j in range(n)]

def strings(b):return [(b[n:b.index(0,n)].decode() if n else '') for (n,) in struct.iter_unpack('<I',b[:u(b,0)])]

def main():
    p=argparse.ArgumentParser();p.add_argument('addon',type=Path);p.add_argument('rom',type=Path)
    p.add_argument('dlc',type=Path);p.add_argument('out',type=Path);p.add_argument('mods',nargs='*',type=Path)
    args=p.parse_args()
    roots=args.mods+[args.rom]+sorted(x for x in args.dlc.iterdir() if x.is_dir())
    lines=(args.addon/'pjdv-font.tsv').read_text().splitlines()
    b=io.BytesIO(); b.write(b'PFN1')
    def word(i): b.write(struct.pack('>I',i))
    def data(d):word(len(d));b.write(d)
    def string(s): data(s.encode())
    string(lines[1]); aliases={}; maps={}; sprites=[]; text=[]; slots=[]
    def learn(old,new):
        if old==new:return
        old=unicodedata.normalize('NFC',old)
        if len(old)!=len(new):return
        for a,c in zip(old,new):
            if a!=c and 0xe800<=ord(c)<=0xf7ff:
                if a in aliases: assert aliases[a]==ord(c)
                aliases[a]=ord(c)
    for row in lines[2:]:
        path,sha,target=row.split('\t');old=next(r/path for r in roots if (r/path).is_file()).read_bytes()
        new=(args.addon/'romfs'/path).read_bytes(); assert hashlib.sha256(old).hexdigest()==sha and hashlib.sha256(new).hexdigest()==target
        if path.endswith('.bin'):
            oldstr=strings(old);newstr=strings(new);indices=[i for i in range(len(oldstr)) if oldstr[i]!=newstr[i]]
            for i in indices: learn(oldstr[i],newstr[i])
            slots.append((path,sha,indices));continue
        if path.endswith('.txt'):
            for a,c in zip(old.decode().splitlines(),new.decode().splitlines()):learn(a,c)
            text.append(path);continue
        a,c=archive(old),archive(new);assert a.keys()==c.keys()
        if path.endswith('fontmap.farc'):
            g={}
            for (at,id,src),(_,j,dst) in zip(mappings(next(iter(a.values()))),mappings(next(iter(c.values())))):
                assert id==j
                present=set(src); add=[r for r in dst if r not in present]
                assert present.issubset(set(dst))
                if add:
                    assert all(0xe800<=int.from_bytes(x[:2],'little')<=0xf7ff and x[2] in (0,1) and x[3]==0 for x in add)
                    g[id]=(at,add)
            maps[path]=(sha,g)
        elif '/2d/spr_fnt_' in path:
            sprites.append((path,sha,next(iter(c.values()))))
        else:
            for name in a:
                if a[name]==c[name]:continue
                for x,y in zip(a[name].decode().splitlines(),c[name].decode().splitlines()):learn(x,y)
            text.append(path)
    word(len(aliases))
    for s,n in sorted(aliases.items()):word(ord(s));word(n)
    word(len(maps))
    for path,(sha,rows) in maps.items():
        string(path);string(sha);word(len(rows))
        for _,(at,records) in rows.items():word(at);data(b''.join(records))
    grids={}
    for sha,rows in maps.values():
        for id,(_,r) in rows.items():
            grid=(max(x[4] for x in r)+1,min(x[5] for x in r),max(x[5] for x in r)+1)
            if id in grids: assert grids[id]==grid
            grids[id]=grid
    word(len(sprites))
    for path,sha,raw in sprites:
        id=18 if 'cn2.farc' in path else 16 if 'cn.farc' in path else 19 if 'kr.farc' in path else 15
        cols,first,stop=grids[id]; pw=(cols*38+3)&~3;ph=((stop-first)*38+3)&~3
        tx=u(raw,4);t=tx+u(raw,tx+12);w=u(raw,t+20);h=u(raw,t+24);off=t+40
        by=(h-first*38-ph)//4
        band=b''.join(raw[off+(by+y)*4*w:off+(by+y)*4*w+4*pw] for y in range(ph//4))
        assert len(band)==pw*ph
        # The generator's white ink has fixed BC3 endpoints. Real source atlas
        # art is never admitted to the APK as a fallback for an unmatched block.
        assert all(band[o:o+2]==b'\xff\0' and band[o+8:o+16]==b'\xff\xff\xff\xff\0\0\0\0' for o in range(0,len(band),16))
        string(path);string(sha);word(first*38);word(pw);word(ph);data(band)
    word(len(text))
    for path in text:string(path)
    word(len(slots))
    for path,sha,indices in slots:
        string(path);string(sha);word(len(indices))
        for i in indices:word(i)
    args.out.parent.mkdir(parents=True,exist_ok=True);args.out.write_bytes(gzip.compress(b.getvalue(),compresslevel=9,mtime=0))
    print(lines[1],len(aliases),'mapped characters;',len(sprites),'generated bands;',args.out.stat().st_size,'bytes')
if __name__=='__main__':main()
