package org.pjdv.android;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.os.ProxyFileDescriptorCallback;
import android.os.storage.StorageManager;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.IOException;
import java.io.File;
import java.io.FileDescriptor;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;

/** Borrows the read grant from the existing song-library folder picker. Returned
 * FD is owned by the caller; reading it never requests a write grant or copies the tree. */
public final class AndroidRomFsMount {
    private AndroidRomFsMount() {}
    // A provider can grant the selected tree for this process without supporting
    // a persisted read grant. Keep that user choice available to this launch.
    private static volatile Uri activeTree;
    static void setActiveTree(Uri tree) { activeTree = tree; }

    public static ParcelFileDescriptor openSelected(Context context) throws IOException {
        Uri uri = activeTree;
        if (uri == null) {
            SharedPreferences settings = context.getSharedPreferences("song_library",Context.MODE_PRIVATE);
            String saved = settings.getString("uri",null);
            if (saved != null && settings.getBoolean("tree",false)) uri = Uri.parse(saved);
        }
        if (uri != null) {
            ParcelFileDescriptor volume = open(context,uri);
            if (volume != null) return volume;
        }
        File local = new File(context.getFilesDir(),"GameProgram/game.romfs");
        FileDescriptor raw;
        try { raw = Os.open(local.getPath(),OsConstants.O_RDONLY | OsConstants.O_CLOEXEC | OsConstants.O_NOFOLLOW,0); }
        catch (ErrnoException e) {
            if (e.errno == OsConstants.ENOENT) return null;
            throw new IOException("Private RomFS unavailable",e);
        }
        try {
            android.system.StructStat s = Os.fstat(raw);
            if (!OsConstants.S_ISREG(s.st_mode) || s.st_size < 80) throw new IOException("Invalid private RomFS");
            return ParcelFileDescriptor.dup(raw);
        } catch (ErrnoException e) { throw new IOException("Invalid private RomFS",e); }
        finally { try { Os.close(raw); } catch (ErrnoException ignored) {} }
    }

    public static ParcelFileDescriptor open(Context context, Uri tree) throws IOException {
        if (!DocumentsContract.isTreeUri(tree) || !"content".equals(tree.getScheme()))
            throw new IOException("A read-granted document tree is required");
        Provider source = new Provider(context.getContentResolver(),tree);
        String root = source.resolveRoot(DocumentsContract.getTreeDocumentId(tree),0);
        // A single catalog or the rom_switch/rom subfolder is still a valid
        // source for song browsing, but contains no complete volume to mount.
        if (root == null) return null;
        ExtractedRomFs volume = new ExtractedRomFs(source,root);
        HandlerThread thread = new HandlerThread("PJDV RomFS");
        thread.start();
        ProxyFileDescriptorCallback callback = new ProxyFileDescriptorCallback() {
            @Override public long onGetSize() { return volume.size(); }
            @Override public int onRead(long offset,int size,byte[] data) throws ErrnoException {
                if (offset < 0 || size < 0 || size > data.length) throw new ErrnoException("read",OsConstants.EINVAL);
                if (offset >= volume.size()) return 0;
                int count = (int)Math.min(size,volume.size()-offset);
                try { volume.read(offset,data,0,count); return count; }
                catch(IOException | SecurityException e) { throw new ErrnoException("read",OsConstants.EIO,e); }
            }
            @Override public void onRelease() { source.release(); thread.quitSafely(); }
        };
        try {
            StorageManager storage = context.getSystemService(StorageManager.class);
            if (storage == null) throw new IOException("No Android storage service");
            return storage.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY,callback,new Handler(thread.getLooper()));
        } catch (IOException | RuntimeException e) { source.release(); thread.quitSafely(); throw e; }
    }

    static final class Provider implements ExtractedRomFs.Source {
        final ContentResolver resolver;
        final Uri tree;
        // Accessed by the single proxy callback thread after indexing.
        final LinkedHashMap<String,ParcelFileDescriptor> handles = new LinkedHashMap<>(16,0.75f,true);

        Provider(ContentResolver resolver,Uri tree) { this.resolver=resolver; this.tree=tree; }
        public List<ExtractedRomFs.Entry> children(String id) throws IOException {
            Uri uri=DocumentsContract.buildChildDocumentsUriUsingTree(tree,id);
            String[] projection={Document.COLUMN_DOCUMENT_ID,Document.COLUMN_DISPLAY_NAME,Document.COLUMN_MIME_TYPE,Document.COLUMN_SIZE};
            try (Cursor rows=resolver.query(uri,projection,null,null,null)) {
                if (rows==null) throw new IOException("Unreadable game directory");
                List<ExtractedRomFs.Entry> entries=new ArrayList<>();
                while (rows.moveToNext()) {
                    if (entries.size()>=65_536 || rows.isNull(0) || rows.isNull(1)) throw new IOException("Invalid directory entries");
                    entries.add(new ExtractedRomFs.Entry(rows.getString(0),rows.getString(1),
                        Document.MIME_TYPE_DIR.equals(rows.getString(2)),rows.isNull(3) ? -1 : rows.getLong(3)));
                }
                return entries;
            }
        }
        String resolveRoot(String id, int depth) throws IOException {
            List<ExtractedRomFs.Entry> entries=children(id);
            boolean hasSwitch=false, hasResources=false;
            String wrapper=null;
            int wrappers=0;
            for (ExtractedRomFs.Entry e : entries) if (e.directory) {
                if ("rom_switch".equals(e.name)) hasSwitch=true;
                if ("rom".equals(e.name) || "rom_ps4_dlc".equals(e.name)) hasResources=true;
                if ("romfs".equalsIgnoreCase(e.name) || "GameResources".equalsIgnoreCase(e.name) ||
                        e.name.regionMatches(true,0,"MEGA39",0,6)) { wrapper=e.id; wrappers++; }
            }
            if (hasSwitch && hasResources) return id;
            if (wrappers==1 && depth<2) return resolveRoot(wrapper,depth+1);
            return null;
        }
        public void read(String id,long size,long offset,byte[] out,int start,int length) throws IOException {
            ParcelFileDescriptor fd=handles.get(id);
            if (fd==null) {
                Uri uri=DocumentsContract.buildDocumentUriUsingTree(tree,id);
                fd=resolver.openFileDescriptor(uri,"r");
                if (fd==null) throw new IOException("Unreadable game file");
                if (fd.getStatSize()!=size) { fd.close(); throw new IOException("Changed or non-seekable game file"); }
                handles.put(id,fd);
                if (handles.size()>8) {
                    Map.Entry<String,ParcelFileDescriptor> oldest=handles.entrySet().iterator().next();
                    handles.remove(oldest.getKey()).close();
                }
            }
            try {
                while (length>0) {
                    int read=Os.pread(fd.getFileDescriptor(),out,start,length,offset);
                    if (read<=0) throw new IOException("Truncated game file");
                    start+=read; offset+=read; length-=read;
                }
            } catch (ErrnoException e) { throw new IOException("Random game file read failed",e); }
        }
        void release() {
            for (ParcelFileDescriptor fd:handles.values()) try { fd.close(); } catch (IOException ignored) {}
            handles.clear();
        }
    }
}
