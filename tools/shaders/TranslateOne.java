import org.pjdv.android.ShaderContentCache;
import java.io.IOException;
import java.nio.file.*;

/** Host reference adapter. The cache itself is the unmodified Android library class. */
public final class TranslateOne {
    private static void run(Path cwd, String... args) throws IOException {
        Process p = new ProcessBuilder(args).directory(cwd.toFile()).inheritIO().start();
        try {
            if (p.waitFor() != 0) throw new IOException("failed: " + args[0]);
        } catch (InterruptedException e) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("translation interrupted", e);
        }
    }

    public static void main(String[] a) throws Exception {
        Path work = Paths.get(a[0]), cache = Paths.get(a[1]), out = Paths.get(a[8]);
        ShaderContentCache store = new ShaderContentCache(cache.toFile(), ShaderContentCache.DEFAULT_BUDGET);
        ShaderContentCache.Result result = store.getOrCompile(a[2],
                Files.readAllBytes(Paths.get(a[3])), Files.readAllBytes(Paths.get(a[4])),
                a[5], Files.readAllBytes(work.resolve("profile.json")), (code, control, options) -> {
                    Files.write(work.resolve("machine.bin"), code);
                    run(work, a[6], a[7], "job.json", ".");
                    run(work, a[9], "--target-env", "vulkan1.1", "shader.spv");
                    return new ShaderContentCache.Product(Files.readAllBytes(work.resolve("shader.spv")),
                                                          Files.readAllBytes(work.resolve("shader.res.json")));
                });
        Files.write(out.resolve(a[10] + ".spv"), result.product.spirv);
        Files.write(out.resolve(a[10] + ".res.json"), result.product.reflection);
        System.out.println(a[2] + " " + result.status + " " + result.key);
    }
}
