package org.pjdv.android;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import java.io.*;
import java.util.*;

/** Access packages in place through the system document picker; writes only into GameModStore. */
public final class GameModDocuments {
    private GameModDocuments() {}
    public static String installArchive(GameModStore store, Context context, Uri uri, String name) throws IOException {
        ContentResolver resolver=context.getContentResolver();
        try {
            ParcelFileDescriptor descriptor;
            try { descriptor=resolver.openFileDescriptor(uri,"r"); }
            catch(FileNotFoundException unavailable){ descriptor=null; }
            if(descriptor!=null){
                try(InputStream in=new ParcelFileDescriptor.AutoCloseInputStream(descriptor)){
                    File file=descriptor.getStatSize() >= 0 ? new File("/proc/self/fd/"+descriptor.getFd()) : null;
                    return store.installArchive(name,in,file);
                }
            }
            try(InputStream in=resolver.openInputStream(uri)){
                if(in==null)throw new IOException("Cannot open the selected Mod archive");
                return store.install(name,in);
            }
        } catch (GameModAnalysis.Problem e) {
            if (e.kind == GameModAnalysis.Kind.NEEDS_CONVERSION) {
                java.nio.file.Path gameRomFs = new File(context.getFilesDir(), "GameProgram/game.romfs").toPath();
                if (java.nio.file.Files.isRegularFile(gameRomFs)) {
                    return tryConvertPcSongArchive(store, resolver, uri, name, gameRomFs, e);
                }
            }
            throw e;
        }
    }

    private static String tryConvertPcSongArchive(GameModStore store, ContentResolver resolver, Uri uri,
                                                  String name, java.nio.file.Path gameRomFs,
                                                  GameModAnalysis.Problem original) throws IOException {
        boolean[] hasModPvDb = {false};
        try (InputStream in = resolver.openInputStream(uri)) {
            if (in == null) throw original;
            try (BufferedInputStream buf = new BufferedInputStream(in, 64 * 1024)) {
                if (GameModArchive.isRar(buf)) {
                    GameModArchive.visit(buf, (entry, dir, size, crc, opener) -> {
                        if (!dir && (entry.equals("rom/mod_pv_db.txt") || entry.endsWith("/rom/mod_pv_db.txt"))) hasModPvDb[0] = true;
                    });
                } else {
                    try (java.util.zip.ZipInputStream zip = new java.util.zip.ZipInputStream(buf)) {
                        for (java.util.zip.ZipEntry ze; (ze = zip.getNextEntry()) != null; ) {
                            String en = ze.getName();
                            if (!ze.isDirectory() && (en.equals("rom/mod_pv_db.txt") || en.endsWith("/rom/mod_pv_db.txt"))) hasModPvDb[0] = true;
                        }
                    }
                }
            }
        }
        if (!hasModPvDb[0]) throw original;
        try (InputStream in = resolver.openInputStream(uri)) {
            if (in == null) throw original;
            try (BufferedInputStream buf = new BufferedInputStream(in, 64 * 1024)) {
                if (GameModArchive.isRar(buf)) {
                    return store.installPcSongContents(name, visitor -> GameModArchive.visit(buf, visitor), gameRomFs, GameModPcVideo::convert);
                }
                try (java.util.zip.ZipInputStream zip = new java.util.zip.ZipInputStream(buf)) {
                    return store.installPcSongContents(name, visitor -> {
                        for (java.util.zip.ZipEntry ze; (ze = zip.getNextEntry()) != null; ) {
                            visitor.file(ze.getName(), ze.isDirectory(), ze.getSize(), ze.getCrc(), () -> new FilterInputStream(zip) {
                                @Override public void close() { /* owned by outer zip */ }
                            });
                        }
                    }, gameRomFs, GameModPcVideo::convert);
                }
            }
        }
    }

    public static String install(GameModStore store,Context context,Uri tree) throws IOException {
        ContentResolver resolver=context.getContentResolver();
        if(!DocumentsContract.isTreeUri(tree))throw new IOException("Select a Mod folder");
        String rootId=DocumentsContract.getTreeDocumentId(tree);
        Uri root=DocumentsContract.buildDocumentUriUsingTree(tree,rootId);
        String name;
        try(Cursor info=resolver.query(root,new String[]{Document.COLUMN_DISPLAY_NAME,Document.COLUMN_MIME_TYPE},null,null,null)){
            if(info==null || !info.moveToFirst() || info.isNull(0) || !Document.MIME_TYPE_DIR.equals(info.getString(1)))
                throw new IOException("Cannot read selected Mod folder");
            name=info.getString(0);
        }
        String prefix=GameModAnalysis.containerPrefix(name);
        GameModStore.Contents content=v->walk(resolver,tree,rootId,prefix,v);
        GameModAnalysis.Scan scan=new GameModAnalysis.Scan();
        boolean[] hasModPvDb={false};
        content.visit((path,dir,size,crc,opener)->{
            scan.add(path,dir,size);
            if(!dir && (path.equals("rom/mod_pv_db.txt") || path.endsWith("/rom/mod_pv_db.txt"))) hasModPvDb[0]=true;
            if(!dir && GameModAnalysis.config(path)){
                try(InputStream in=opener.open()){scan.config(path,GameModAnalysis.readConfig(in));}
            }
        });
        GameModAnalysis analysis=scan.finish();
        if(analysis.kind==GameModAnalysis.Kind.NEEDS_CONVERSION && hasModPvDb[0]){
            java.nio.file.Path gameRomFs=new File(context.getFilesDir(),"GameProgram/game.romfs").toPath();
            if(java.nio.file.Files.isRegularFile(gameRomFs)){
                return store.installPcSongContents(name,content,gameRomFs,GameModPcVideo::convert);
            }
        }
        analysis.requireLayer();
        return store.install(name,content,false);
    }

    private static void walk(ContentResolver resolver,Uri tree,String rootId,String prefix,GameModStore.Visitor visitor) throws IOException {
        Deque<String[]> pending=new ArrayDeque<>();
        Set<String> visited=new HashSet<>();
        pending.push(new String[]{rootId,prefix});
        String[] projection={Document.COLUMN_DOCUMENT_ID,Document.COLUMN_DISPLAY_NAME,Document.COLUMN_MIME_TYPE,Document.COLUMN_SIZE};
        while(!pending.isEmpty()){
            String[] next=pending.pop();
            if(!visited.add(next[0]))throw new IOException("Repeated folder in selected Mod");
            Uri children=DocumentsContract.buildChildDocumentsUriUsingTree(tree,next[0]);
            try(Cursor rows=resolver.query(children,projection,null,null,null)){
                if(rows==null)throw new IOException("Cannot read a Mod subfolder");
                while(rows.moveToNext()){
                    if(rows.isNull(0) || rows.isNull(1))throw new IOException("Incomplete Mod folder entry");
                    String id=rows.getString(0),name=rows.getString(1);
                    if(name.indexOf('/')>=0)throw new IOException("Invalid Mod document name");
                    String path=next[1]+name;
                    if(Document.MIME_TYPE_DIR.equals(rows.getString(2))){
                        visitor.file(path,true,0,-1,null);
                        pending.push(new String[]{id,path+"/"});
                    }else{
                        long size=rows.isNull(3)?-1:rows.getLong(3);
                        Uri file=DocumentsContract.buildDocumentUriUsingTree(tree,id);
                        visitor.file(path,false,size,-1,()->{
                            InputStream in=resolver.openInputStream(file);
                            if(in==null)throw new IOException("Cannot read Mod file");
                            return in;
                        });
                    }
                }
            }
        }
    }
}
