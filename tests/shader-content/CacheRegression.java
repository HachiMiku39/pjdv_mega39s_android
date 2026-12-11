import org.pjdv.android.ShaderContentCache;
import org.pjdv.android.ShaderContentCache.Product;
import org.pjdv.android.ShaderContentCache.Result;
import org.pjdv.android.ShaderContentCache.Status;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Host JVM and Android app_process regression for the production Tier 1 class. */
public final class CacheRegression {
    static final byte[] CODE = {1,2}, CTL = {3}, OPT = {4};
    static byte[] text(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    static void check(boolean v, String message) { if (!v) throw new AssertionError(message); }

    // This is a structural cache fixture only. Vulkan validation is exercised by translate-sprite.
    static Product sample(int model) {
        int[] words = {0x07230203,0x10000,0,3,0,(5<<16)|15,model,1,0x6e69616d,0};
        ByteBuffer b = ByteBuffer.allocate(words.length*4).order(ByteOrder.LITTLE_ENDIAN);
        for (int w : words) b.putInt(w);
        return new Product(b.array(), text("{\"layout\":1}"));
    }

    static Result get(ShaderContentCache c, byte[] code) throws Exception {
        return c.getOrCompile("vs",code,CTL,"compiler1",OPT,(m,h,o)->sample(0));
    }

    static void expectFailure(Callable<?> a) throws Exception {
        try { a.call(); throw new AssertionError("expected rejection"); }
        catch (IOException expected) { /* Callback or marker integrity failed. */ }
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory(Paths.get(args[0]), "pjdv-tier1-");
        ShaderContentCache c = new ShaderContentCache(dir.toFile(), 2048);
        AtomicInteger calls = new AtomicInteger();
        ShaderContentCache.Compiler compile = (m,h,o)->{ calls.incrementAndGet(); return sample(0); };
        ExecutorService pool = Executors.newFixedThreadPool(4);
        Path marker = dir.resolve("do-not-touch");
        try {
            check(c.lookup("vs",CODE,CTL,"compiler1",OPT) == null, "missing compiler result");
            check(c.snapshot().entries == 0, "initial entries");
            CountDownLatch start = new CountDownLatch(1);
            java.util.List<Future<Result>> futures = new java.util.ArrayList<>();
            for (int n=0; n<8; ++n) futures.add(pool.submit(()->{
                start.await(); return c.getOrCompile("vs",CODE,CTL,"compiler1",OPT,compile);
            }));
            start.countDown();
            int cooked = 0;
            for (Future<Result> f:futures) if(f.get().status == Status.COMPILED) cooked++;
            check(cooked == 1 && calls.get() == 1, "single compile for concurrent same key");
            Result first = c.lookup("vs",CODE,CTL,"compiler1",OPT);
            check(first != null && first.status == Status.HIT, "warm");
            check(get(c,new byte[]{1,3}).status == Status.COMPILED && get(c,CODE).status == Status.HIT,
                    "mod changes one entry only");
            check(c.lookup("vs",CODE,new byte[]{9},"compiler1",OPT) == null, "control contents separate");
            check(c.lookup("vs",CODE,CTL,"compiler2",OPT) == null, "compiler upgrade");
            check(c.lookup("vs",CODE,CTL,"compiler1",new byte[]{8}) == null, "profile differs");
            check(c.lookup("ps",CODE,CTL,"compiler1",OPT) == null, "stage differs");
            expectFailure(()->c.getOrCompile("ps",CODE,CTL,"compiler1",OPT,compile));
            check(c.snapshot().entries == 2, "invalid stage result not written");
            expectFailure(()->c.rebuild("vs",CODE,CTL,"compiler1",OPT,(m,h,o)->{throw new IOException("failed");}));
            check(c.lookup("vs",CODE,CTL,"compiler1",OPT) != null, "failed forced rebuild preserved good entry");
            Path entry = dir.resolve(first.key + ".pjs");
            byte[] corrupt = Files.readAllBytes(entry);
            corrupt[corrupt.length-1] ^= 1;
            Files.write(entry,corrupt);
            check(c.lookup("vs",CODE,CTL,"compiler1",OPT) == null, "same-size corruption detected");
            check(get(c,CODE).status == Status.COMPILED, "recovered");
            check(c.rebuild("vs",CODE,CTL,"compiler1",OPT,compile).status == Status.COMPILED, "forced rebuild");
            Files.write(marker,text("preserve"));
            Files.write(dir.resolve(".building-orphan.tmp"),new byte[]{123});
            c.clear();
            check(c.snapshot().entries == 0 && Files.exists(marker) && !Files.exists(entry), "selective clear");
            ShaderContentCache tiny = new ShaderContentCache(dir.toFile(), 350);
            Result old = get(tiny,new byte[]{8}), fresh = get(tiny,new byte[]{9});
            Files.setLastModifiedTime(dir.resolve(old.key+".pjs"),FileTime.fromMillis(10));
            get(tiny,new byte[]{10});
            check(tiny.lookup("vs",new byte[]{8},CTL,"compiler1",OPT)==null &&
                  tiny.lookup("vs",new byte[]{9},CTL,"compiler1",OPT)!=null && !old.key.equals(fresh.key),
                  "evicted oldest");
            check(tiny.snapshot().bytes <= 350 && tiny.snapshot().entries == 2, "disk budget");
            check(get(new ShaderContentCache(dir.toFile(), 1),new byte[]{11}).status == Status.UNCACHED,
                  "oversized item remains usable in memory");
            check(get(new ShaderContentCache(marker.toFile(),2048),CODE).status == Status.UNCACHED,
                  "unavailable storage");
            System.out.println("PASS: concurrent cold/warm, MOD delta, control, stage, compiler, options, corruption, rebuild rollback, LRU, quota, storage failure and clear");
        } finally {
            pool.shutdownNow();
            c.clear();
            Files.deleteIfExists(marker);
            Files.deleteIfExists(dir.resolve(".lock"));
            Files.delete(dir);
        }
    }
}
