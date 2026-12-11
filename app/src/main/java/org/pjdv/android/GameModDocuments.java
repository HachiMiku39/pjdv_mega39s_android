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
import java.util.zip.ZipFile;

/** Access packages in place through the system document picker; writes only into GameModStore. */
public final class GameModDocuments {
    private GameModDocuments() {}
    public static String installZip(GameModStore store, Context context, Uri uri, String name) throws IOException {
        ContentResolver resolver=context.getContentResolver();
        ParcelFileDescriptor descriptor;
        try { descriptor=resolver.openFileDescriptor(uri,"r"); }
        catch(FileNotFoundException unavailable){ descriptor=null; }
        try(ParcelFileDescriptor fd=descriptor){
            if(fd!=null){
                ZipFile zip=null;
                try{zip=new ZipFile("/proc/self/fd/"+fd.getFd());}
                catch(IOException notSeekable){/* Cloud providers can supply a pipe. */}
                if(zip!=null)try(ZipFile owned=zip){return store.installZip(name,owned);}
            }
        }
        try(InputStream in=resolver.openInputStream(uri)){
            if(in==null)throw new IOException("Cannot open the selected Mod ZIP");
            return store.install(name,in);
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
        content.visit((path,dir,size,crc,opener)->{
            scan.add(path,dir,size);
            if(!dir && GameModAnalysis.config(path)){
                try(InputStream in=opener.open()){scan.config(path,GameModAnalysis.readConfig(in));}
            }
        });
        scan.finish().requireLayer();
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
