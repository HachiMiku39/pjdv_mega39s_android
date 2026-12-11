package org.pjdv.android;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.ArrayDeque;
import java.util.HashMap;

/** Bounded ARM64 startup session for the supported DIVA rtld. Run off the UI thread. */
public final class GuestBootstrap {
    private GuestBootstrap() {}
    static { System.loadLibrary("pjdv_bootstrap"); }

    /** Owned by one foreground play session. Cancellation also releases a paused worker. */
    public static final class SessionControl {
        private volatile int state;
        private boolean monitorDisplay;
        private Runnable requestFrame;
        private long displayTick;
        public synchronized void attachDisplayClock(Runnable request) {
            requestFrame=request;
            if (request!=null && monitorDisplay && state==0) request.run();
        }
        public synchronized long sampleDisplayTick() {
            if (!monitorDisplay) {
                monitorDisplay=true;
                if (requestFrame!=null && state==0) requestFrame.run();
            }
            return displayTick;
        }
        public synchronized boolean displayFrame(long nanos) {
            if (!monitorDisplay || state!=0 || requestFrame==null) return false;
            // VI represents the 60 Hz guest display. At 90/120 Hz, coalesce
            // host ticks on a stable timeline without inventing a present.
            long slot=nanos / 16_666_667L;
            if (slot>displayTick) { displayTick=slot; notifyAll(); }
            return true;
        }
        public synchronized void awaitDisplayChange(long previous,int millis) {
            if (displayTick!=previous || state!=0 || millis<=0) return;
            try { wait(Math.min(millis,50)); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); state=2; }
        }
        private final GuestInputState inputs = new GuestInputState();
        public synchronized void setForeground(boolean active) {
            if (!active) inputs.clear();
            if (state != 2) state = active ? 0 : 1;
            if (state==0 && monitorDisplay && requestFrame!=null) requestFrame.run();
            notifyAll();
        }
        public synchronized void cancel() { state = 2; inputs.clear(); notifyAll(); }
        public synchronized void clearInput() { inputs.clear(); }
        public synchronized void setButtons(long source,long mask) { if (state==0) inputs.buttons(source,mask); }
        public synchronized void setTouches(int[] triples) { if (state==0) inputs.touches(triples); }
        public synchronized long sampleNpadButtons() { return inputs.sampleButtons(); }
        public synchronized int sampleNpadTouches(int[] out) { return inputs.sampleTouches(out); }
        public int state() { return state; }
        public synchronized int awaitForeground() {
            while (state == 1) {
                try { wait(); } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    state = 2;
                }
            }
            return state;
        }
    }

    private static final class GuestInputState {
        private static final int LIMIT=32;
        private static final int[] EMPTY=new int[0];
        private final HashMap<Long,Long> buttonsBySource=new HashMap<>();
        private final ArrayDeque<Long> buttonHistory=new ArrayDeque<>();
        private final ArrayDeque<int[]> touchHistory=new ArrayDeque<>();
        private long held;
        private int[] fingers=EMPTY;
        void clear() {
            buttonsBySource.clear(); buttonHistory.clear(); touchHistory.clear(); held=0; fingers=EMPTY;
        }
        void buttons(long source,long mask) {
            if (mask==0) buttonsBySource.remove(source);
            else buttonsBySource.put(source,mask);
            long next=0;
            for (long value : buttonsBySource.values()) next|=value;
            if (held==next) return;
            held=next;
            if (buttonHistory.size()==LIMIT) buttonHistory.removeFirst();
            buttonHistory.addLast(next);
        }
        long sampleButtons() { return buttonHistory.isEmpty() ? held : buttonHistory.removeFirst(); }
        void touches(int[] input) {
            if (input==null || input.length>48 || input.length%3!=0 || Arrays.equals(input,fingers)) return;
            int seen=0;
            for (int i=0;i<input.length;i+=3) {
                int id=input[i];
                if (id<0 || id>31 || (seen & (1<<id))!=0 || input[i+1]<0 || input[i+1]>=1280 ||
                        input[i+2]<0 || input[i+2]>=720) return;
                seen|=1<<id;
            }
            // Coalesce motion while retaining quick contact down/up transitions.
            boolean same=input.length==fingers.length;
            for(int i=0;same && i<input.length;i+=3) same=input[i]==fingers[i];
            if (same && !touchHistory.isEmpty()) touchHistory.removeLast();
            fingers=input.clone();
            if (touchHistory.size()==LIMIT) touchHistory.removeFirst();
            touchHistory.addLast(fingers);
        }
        int sampleTouches(int[] output) {
            if (output==null || output.length<48) throw new IllegalArgumentException("HID touch sample");
            int[] selected=touchHistory.isEmpty() ? fingers : touchHistory.removeFirst();
            System.arraycopy(selected,0,output,0,selected.length);
            return selected.length/3;
        }
    }

    public static final class Result {
        public final String stopReason;
        public final long instructions, pc, handledServices, bulkZeroBytes;
        public final int svc;
        public final boolean needsServiceManager;
        public final int ipcCalls, lastIpcCommand;
        public final long loggerPackets, mainEntries, nvnBootstrapCalls;
        public final int watchedEntries;
        public final long openedFiles, storageReads, storageBytes;
        public final long guestTerminateResult, guestBreakReason;
        public final int ipcType, ipcDescriptors, ipcKind, wireCommand;
        public final long guestThreadCount, currentGuestThreadId, spritePrograms, spriteIndexedDraws, spriteGeometryMask;
        public final long nvnProcedures, nvnDevices, nvnWindows, nvnAcquires, nvnSubmits, nvnPresentCalls, nvnMatchedPresents;
        public final String requestedService;
        public final int moduleCount;
        public final String module;
        public final long moduleOffset;
        public final int queryMemoryCalls, debugStringCalls, infoCalls, lastInfoId;
        Result(long[] values, String[] names) {
            String[] stops = {"unsupported_service", "guest_memory_fault", "instruction_budget", "time_budget",
                "guest_exception", "unresolved_entry", "backing_budget", "execution_error",
                "ipc_service_unavailable", "ipc_unsupported_request", "ipc_invalid_message", "guest_threads_waiting", "stopped_by_player", "guest_break", "guest_exit"};
            int index = (int) values[0];
            stopReason = index >= 0 && index < stops.length ? stops[index] : "execution_error";
            instructions = values[1]; pc = values[2]; svc = (int) values[3]; handledServices = values[4];
            int image = (int) values[5];
            module = image >= 0 && image < names.length ? names[image] : "";
            moduleOffset = values[6]; queryMemoryCalls = (int) values[7]; debugStringCalls = (int) values[8];
            bulkZeroBytes = values[9]; infoCalls = (int) values[10]; lastInfoId = (int) values[11]; needsServiceManager = values[12] != 0; ipcCalls = (int) values[13]; lastIpcCommand = (int) values[14];
            StringBuilder service = new StringBuilder(8);
            for (long name=values[15]; name!=0; name>>>=8) service.append((char)(name & 255));
            watchedEntries = (int) values[17]; mainEntries = values[18]; nvnBootstrapCalls = values[19];
            nvnProcedures=values[20]; nvnDevices=values[21]; nvnWindows=values[22]; nvnAcquires=values[23];
            nvnSubmits=values[24]; nvnPresentCalls=values[25]; nvnMatchedPresents=values[26];
            guestThreadCount=values[27]; currentGuestThreadId=values[28];
            spritePrograms=values[29]; spriteIndexedDraws=values[30]; spriteGeometryMask=values[31];
            openedFiles=values[32]; storageReads=values[33]; storageBytes=values[34];
            ipcType=(int)values[35]; ipcDescriptors=(int)values[36]; ipcKind=(int)values[37]; wireCommand=(int)values[38];
            guestTerminateResult=values[39]; guestBreakReason=values[40];
            loggerPackets = values[16]; requestedService = service.toString(); moduleCount = names.length;
        }
    }

    private static final int MAX_FILE = 48 << 20;
    private static final String KNOWN_RTLD =
        "15bc8ea67f381a95ad0c9f3e0f7fc4c8af2164bd2d0582cbfacc8f106fdcd99e";
    private static final String[] LOAD_ORDER = {"rtld", "main", "subsdk0", "subsdk1", "subsdk2", "subsdk3",
        "subsdk4", "subsdk5", "subsdk6", "subsdk7", "subsdk8", "subsdk9", "sdk"};

    private static native void attachSaveRoot(long engine,int fd,boolean temporary) throws IOException;
    private static native void setLanguage(long engine,int id);
    private static native void setLocalUser(long engine,long high,long low);
    private static native void setServiceAccess(long engine,String[] names) throws IOException;
    private static native long openEngine(int stackBytes,int priority,int idealCore,int romFsFd,int coreMask,long priorityMask) throws IOException;
    private static native void observeEntry(long engine, int image, int kind, long rva) throws IOException;
    private static native void attachOutput(long engine, long session);
    private static native void closeEngine(long engine);
    private static native void mapSegment(long engine, int image, int segment, long rva, long zeroFill,
        byte[] raw) throws IOException;
    private static native byte[] inflate(byte[] stored, int decodedSize) throws IOException;
    private static native long[] execute(long engine, SessionControl control) throws IOException;
    private static long u32(ByteBuffer b, int pos) { return Integer.toUnsignedLong(b.getInt(pos)); }

    public static Result run(InputStream rtld) throws IOException {
        return runModules(new String[]{"rtld"}, new InputStream[]{rtld});
    }

    /** Streams must belong to one ExeFS. The caller owns all streams; SDK aliases remain distinct. */
    public static Result runModules(String[] names, InputStream[] streams) throws IOException {
        return runModules(names,streams,2<<20);
    }

    public static Result runModules(String[] names, InputStream[] streams, int stackBytes) throws IOException {
        return runModules(names,streams,stackBytes,44,0);
    }

    public static Result runModules(String[] names, InputStream[] streams, int stackBytes, int priority, int idealCore) throws IOException {
        return runModules(names,streams,stackBytes,priority,idealCore,-1);
    }

    /** Optional seekable O_RDONLY RomFS descriptor. Caller owns it throughout this call. */
    public static Result runModules(String[] names, InputStream[] streams, int stackBytes, int priority, int idealCore, int romFsFd) throws IOException {
        // Legacy diagnostic entry points use the known JP base/update thread envelope.
        return runModules(names,streams,stackBytes,priority,idealCore,romFsFd,7,0x0ffffffff0000000L,0,null,null,null,-1,true);
    }

    public static Result runModules(String[] names, InputStream[] streams, ProgramIdentity process, int romFsFd) throws IOException {
        return runModules(names,streams,process,romFsFd,0);
    }

    public static Result runModules(String[] names, InputStream[] streams, ProgramIdentity process, int romFsFd,
                                    long outputSession) throws IOException {
        return runModules(names,streams,process,romFsFd,outputSession,null);
    }

    public static Result runModules(String[] names, InputStream[] streams, ProgramIdentity process, int romFsFd,
                                    long outputSession, SessionControl control) throws IOException {
        return runModules(names,streams,process,romFsFd,outputSession,control,null,-1,true);
    }
    public static Result runModules(String[] names,InputStream[] streams,ProgramIdentity process,int romFsFd,
                                    long outputSession,SessionControl control,java.util.UUID localUser,
                                    int privateFilesDirFd,boolean temporarySave) throws IOException {
        return runModules(names,streams,process.mainStackBytes,process.mainPriority,process.mainCore,romFsFd,
            process.coreMask,process.priorityMask,outputSession,control,process.serviceAccess,localUser,privateFilesDirFd,temporarySave);
    }

    private static Result runModules(String[] names,InputStream[] streams,int stackBytes,int priority,int idealCore,
                                     int romFsFd,int coreMask,long priorityMask,long outputSession,SessionControl control,String[] services,java.util.UUID localUser,int saveFd,boolean temporary) throws IOException {
        if (names.length == 0 || names.length != streams.length || names.length > LOAD_ORDER.length ||
                !"rtld".equals(names[0])) throw new IOException("Invalid ExeFS module set");
        int last = -1;
        for (String name : names) {
            int order = Arrays.asList(LOAD_ORDER).indexOf(name);
            if (order <= last) throw new IOException("Unexpected or duplicate ExeFS module");
            last = order;
        }
        long engine = openEngine(stackBytes,priority,idealCore,romFsFd,coreMask,priorityMask);
        try {
            var language=java.util.Locale.getDefault();
            if ("zh".equals(language.getLanguage())) {
                String region=language.getCountry(), script=language.getScript();
                boolean traditional=script.equals("Hant") || (!script.equals("Hans") &&
                    (region.equals("TW") || region.equals("HK") || region.equals("MO")));
                setLanguage(engine, traditional?2:1);
            }
            if (localUser!=null) setLocalUser(engine,localUser.getMostSignificantBits(),localUser.getLeastSignificantBits());
            if (saveFd>=0) attachSaveRoot(engine,saveFd,temporary);
            if (services!=null) setServiceAccess(engine,services);
            if (outputSession!=0) attachOutput(engine,outputSession);
            for (int i = 0; i < streams.length; ++i) readModule(engine, i, streams[i]);
            return new Result(execute(engine,control), names);
        } finally { closeEngine(engine); }
    }

    private static final byte[][] ENTRY_NAMES = {
        "nnMain".getBytes(java.nio.charset.StandardCharsets.US_ASCII),
        "nvnBootstrapLoader".getBytes(java.nio.charset.StandardCharsets.US_ASCII)
    };

    // NSO records ELF64 symbols and strings relative to read-only data.
    // Modules without these optional tables can still execute normally.
    private static void observeExports(long engine, int image, ByteBuffer h, byte[] ro) throws IOException {
        long strings = u32(h,0x90), stringSize = u32(h,0x94);
        long symbols = u32(h,0x98), symbolSize = u32(h,0x9c);
        if (stringSize == 0 || symbolSize == 0 || symbolSize % 24 != 0 ||
            strings + stringSize > ro.length || symbols + symbolSize > ro.length) return;
        long textEnd = u32(h,0x18);
        ByteBuffer b = ByteBuffer.wrap(ro).order(ByteOrder.LITTLE_ENDIAN);
        int found = 0;
        for (int i = (int)symbols; i < symbols + symbolSize && found != 3; i += 24) {
            if ((ro[i+4] & 15) != 2 || b.getShort(i+6) == 0) continue;
            long rva = b.getLong(i+8);
            if (rva < 0 || (rva & 3) != 0 || rva >= textEnd) continue;
            long name = u32(b,i);
            for (int k = 0; k < ENTRY_NAMES.length; ++k) {
                byte[] wanted = ENTRY_NAMES[k];
                if ((found & (1 << k)) != 0 || name + wanted.length >= stringSize) continue;
                int begin = (int)(strings + name);
                if (ro[begin] != wanted[0] || ro[begin+wanted.length] != 0) continue;
                int j = 1;
                while (j < wanted.length && ro[begin+j] == wanted[j]) ++j;
                if (j == wanted.length) {
                    observeEntry(engine, image, k, rva);
                    found |= 1 << k;
                }
            }
        }
    }

    private static long shaderControlId(byte[] control) {
        return ByteBuffer.wrap(sha().digest(control)).getLong();
    }
    private static MessageDigest sha() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }

    private static void readModule(long engine, int image, InputStream source) throws IOException {
        MessageDigest rtldHash = image == 0 ? sha() : null;
        DataInputStream in = new DataInputStream(rtldHash != null ?
            new java.security.DigestInputStream(source, rtldHash) : source);
        byte[] header = new byte[256]; in.readFully(header);
        ByteBuffer h = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
        if (h.getInt() != 0x304f534e || h.getInt(4) != 0 || u32(h, 0x14) != 0)
            throw new IOException("Unsupported NSO header");
        int flags = h.getInt(12);
        if ((flags & ~0x3f) != 0) throw new IOException("Unsupported NSO flags");
        long consumed = header.length;
        long previousEnd = 0;
        for (int s = 0; s < 3; ++s) {
            int pos = 0x10 + 16*s;
            long offset = u32(h, pos), rva = u32(h, pos+4), decoded = u32(h,pos+8);
            long stored = u32(h,0x60+4*s), bss = s == 2 ? u32(h,0x3c) : 0;
            if (decoded < 1 || decoded > MAX_FILE || stored < 1 || stored > MAX_FILE ||
                offset < consumed || offset + stored > MAX_FILE || (rva & 4095) != 0 || rva < previousEnd ||
                ((flags & (1<<s)) == 0 && stored != decoded)) throw new IOException("Invalid NSO segment");
            previousEnd = rva + decoded + bss;
            // Read padding through DigestInputStream; skipping would exclude it from the rtld hash.
            byte[] scratch = new byte[4096];
            while (consumed < offset) {
                int take = (int)Math.min(scratch.length, offset-consumed); in.readFully(scratch,0,take); consumed += take;
            }
            byte[] bytes = new byte[(int)stored]; in.readFully(bytes); consumed += stored;
            byte[] digest = (flags & (8<<s)) != 0 ? Arrays.copyOfRange(header,0xa0+32*s,0xc0+32*s) : null;
            byte[] raw = (flags & (1<<s)) == 0 ? bytes : inflate(bytes, (int)decoded);
            if (digest != null && !MessageDigest.isEqual(digest, sha().digest(raw)))
                throw new IOException("NSO segment digest mismatch");
            mapSegment(engine,image,s,rva,bss,raw);
            if (s == 1) observeExports(engine, image, h, raw);
        }
        if (rtldHash != null) {
            if (in.read() != -1) throw new IOException("Unsupported rtld trailing bytes");
            StringBuilder text = new StringBuilder(64);
            for (byte b : rtldHash.digest()) text.append(Character.forDigit((b >>> 4)&15,16)).append(Character.forDigit(b&15,16));
            if (!KNOWN_RTLD.contentEquals(text)) throw new IOException("Unrecognized DIVA rtld build");
        }
    }
}
