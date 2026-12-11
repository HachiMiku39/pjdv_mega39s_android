import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.pjdv.android.GuestBootstrap;
import org.pjdv.android.ProgramIdentity;

/** Optional local QA. Reads a player-owned ExeFS without copying it or logging its contents. */
public final class BootstrapRegression {
    interface Attempt { void run() throws IOException; }
    static void rejects(Attempt operation) throws IOException {
        try { operation.run(); } catch (IOException expected) { return; }
        throw new AssertionError("Invalid input was accepted");
    }
    static void require(boolean value) { if (!value) throw new AssertionError(); }
    public static void main(String[] args) throws Exception {
        var root=Path.of(args[0]);
        var bad=new ByteArrayInputStream(new byte[256]);
        rejects(()->GuestBootstrap.run(bad));
        rejects(()->GuestBootstrap.runModules(new String[]{"rtld","rtld"},new InputStream[]{bad,bad}));
        rejects(()->GuestBootstrap.runModules(new String[]{"rtld"},new InputStream[]{bad},8193));
        ProgramIdentity identity;
        try(var meta=Files.newInputStream(root.resolve("main.npdm"))) { identity=ProgramIdentity.read(meta); }
        require(identity.titleId==ProgramIdentity.MEGA39_JP);
        try(var stream=Files.newInputStream(root.resolve("rtld"))) {
            var solo=GuestBootstrap.run(stream);
            require("unresolved_entry".equals(solo.stopReason) && solo.queryMemoryCalls==10 && solo.debugStringCalls==3);
        }
        var names=List.of("rtld","main","subsdk0","subsdk1","subsdk2","sdk");
        var streams=new ArrayList<InputStream>();
        try {
            for(String name:names) streams.add(Files.newInputStream(root.resolve(name)));
            boolean mounted=args.length==2 && args[1].equals("mounted");
            var r=GuestBootstrap.runModules(names.toArray(String[]::new),streams.toArray(InputStream[]::new),
                identity,mounted?3:-1,0,null,mounted?new UUID(40,2):null,mounted?4:-1,true);
            require(r.loggerPackets==0 && r.bulkZeroBytes>0 && r.instructions>0 && r.moduleCount==6 && r.infoCalls>0);
            require(r.needsServiceManager && r.guestThreadCount>=2 && r.currentGuestThreadId>=1);
            require(r.ipcCalls>=38 && r.queryMemoryCalls>=30);
            if (mounted) require(r.mainEntries>0 && r.ipcCalls>=76);
            else require("guest_break".equals(r.stopReason) && r.svc==0x26);
            System.out.printf("PASS: %d modules, %d threads, %d successful IPC calls, stop=%s (svc=%d cmd=%d service=%s), %d interpreted instructions%n",
                              r.moduleCount,r.guestThreadCount,r.ipcCalls,r.stopReason,r.svc,r.lastIpcCommand,r.requestedService,r.instructions);
        } finally { for(var stream:streams) stream.close(); }
    }
}
