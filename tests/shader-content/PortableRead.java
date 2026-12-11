import org.pjdv.android.ShaderContentCache;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.Arrays;

/** Pass private test inputs over stdin. Persist only the Tier 1 test entry until lookup returns. */
public final class PortableRead {
    static byte[] field(DataInputStream stream, int max) throws IOException {
        int n = stream.readInt();
        if (n < 0 || n > max) throw new IOException("invalid field length");
        byte[] out = new byte[n];
        stream.readFully(out);
        return out;
    }
    public static void main(String[] args) throws Exception {
        String key = args[1], stage = args[2];
        if (!key.matches("[a-f0-9]{64}")) throw new IOException("invalid content key");
        DataInputStream in = new DataInputStream(System.in);
        byte[] machine = field(in,16<<20), control = field(in,1<<20), profile = field(in,1<<20);
        String compiler = new String(field(in,4096), StandardCharsets.UTF_8);
        byte[] packageData = field(in,18<<20), expected = field(in,32);
        if (in.read() != -1) throw new IOException("trailing input");
        Path temp = Files.createTempDirectory(Paths.get(args[0]), "portable-");
        ShaderContentCache cache = new ShaderContentCache(temp.toFile(),ShaderContentCache.DEFAULT_BUDGET);
        try {
            Files.write(temp.resolve(key + ".pjs"),packageData);
            ShaderContentCache.Result r = cache.lookup(stage,machine,control,compiler,profile);
            if (r == null || !key.equals(r.key) || r.status != ShaderContentCache.Status.HIT ||
                    !Arrays.equals(MessageDigest.getInstance("SHA-256").digest(r.product.spirv),expected))
                throw new IOException("portable hit failed");
            System.out.println(stage + " device HIT " + r.key + ", " + r.product.spirv.length + " bytes");
        } finally {
            cache.clear();
            Files.deleteIfExists(temp.resolve(".lock"));
            Files.delete(temp);
        }
    }
}
