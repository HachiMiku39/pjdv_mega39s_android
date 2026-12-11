package org.pjdv.android;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** Device-independent NVN translation artifacts. Call from a background worker. */
public final class ShaderContentCache {
    public static final long DEFAULT_BUDGET = 64L << 20;
    private static final int MAX_MODULE = 16 << 20, MAX_METADATA = 1 << 20, MAX_ENTRIES = 2048;
    private static final int MAGIC = 0x504a5301, HEADER = 4 + 32 + 4 + 4 + 32 + 32;
    private static final Object PROCESS_LOCK = new Object();
    private static final java.util.regex.Pattern ENTRY_NAME = java.util.regex.Pattern.compile("[0-9a-f]{64}\\.pjs");
    private final Path root;
    private final long budget;

    public ShaderContentCache(File privateDirectory, long byteBudget) {
        if (byteBudget <= 0) throw new IllegalArgumentException("byteBudget");
        root = privateDirectory.toPath();
        budget = byteBudget;
    }

    public interface Compiler {
        Product compile(byte[] machine, byte[] control, byte[] options) throws IOException;
    }

    public static final class Product {
        public final byte[] spirv, reflection;
        public Product(byte[] spirv, byte[] reflection) {
            this.spirv = spirv;
            this.reflection = reflection;
        }
    }

    public enum Status { HIT, COMPILED, UNCACHED }

    public static final class Result {
        public final String key;
        public final Product product;
        public final Status status;
        private Result(String key, Product product, Status status) {
            this.key = key;
            this.product = product;
            this.status = status;
        }
    }

    private static MessageDigest sha() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }

    private static byte[] utf8(String value) { return value.getBytes(StandardCharsets.UTF_8); }

    private static byte[] identity(byte[]... fields) {
        MessageDigest m = sha();
        for (byte[] field : fields) {
            m.update(ByteBuffer.allocate(4).putInt(field.length).array());
            m.update(field);
        }
        return m.digest();
    }

    private static String hex(byte[] data) {
        char[] digits = "0123456789abcdef".toCharArray(), out = new char[data.length * 2];
        for (int i=0; i<data.length; i++) {
            int value = data[i] & 255;
            out[i*2] = digits[value >>> 4];
            out[i*2+1] = digits[value & 15];
        }
        return new String(out);
    }

    private static void check(boolean valid, String message) throws IOException {
        if (!valid) throw new IOException(message);
    }

    private static int model(String stage) throws IOException {
        switch (stage) {
            case "vs": return 0;
            case "tcs": return 1;
            case "tes": return 2;
            case "gs": return 3;
            case "ps": return 4;
            case "cs": return 5;
            default: throw new IOException("unknown shader stage");
        }
    }

    private static void validate(Product p, int executionModel) throws IOException {
        byte[] b = p.spirv;
        check(b.length >= 24 && b.length <= MAX_MODULE && b.length % 4 == 0, "SPIR-V size");
        check(p.reflection.length > 0 && p.reflection.length <= MAX_METADATA, "reflection size");
        ByteBuffer v = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
        check(v.getInt(0) == 0x07230203 && v.getInt(16) == 0, "SPIR-V header");
        int version = v.getInt(4);
        check(version >= 0x10000 && version <= 0x10600 && (version & 0xff) == 0 &&
                v.getInt(12) > 0, "SPIR-V version or ID bound");
        boolean entry = false;
        for (int off=20; off<b.length;) {
            int w = v.getInt(off), count = w >>> 16;
            check(count != 0 && count <= (b.length-off)/4, "SPIR-V instruction size");
            if ((w & 65535) == 15) {
                check(count >= 4, "SPIR-V entry point length");
                entry |= v.getInt(off+4) == executionModel;
            }
            off += count * 4;
        }
        check(entry, "SPIR-V execution model mismatch");
    }

    private Product read(Path path, byte[] key, int stage) throws IOException {
        long size = Files.size(path);
        check(size >= HEADER && size <= Math.min(budget, (long)HEADER + MAX_MODULE + MAX_METADATA), "entry size");
        try (DataInputStream d = new DataInputStream(new BufferedInputStream(Files.newInputStream(path)))) {
            byte[] id = new byte[32], codeHash = new byte[32], metadataHash = new byte[32];
            check(d.readInt() == MAGIC, "cache format");
            d.readFully(id);
            check(Arrays.equals(id, key), "entry belongs to another key");
            int n = d.readInt(), m = d.readInt();
            check(n >= 24 && n <= MAX_MODULE && m > 0 && m <= MAX_METADATA &&
                    (long)HEADER + n + m == size, "entry lengths");
            d.readFully(codeHash);
            d.readFully(metadataHash);
            Product p = new Product(new byte[n], new byte[m]);
            d.readFully(p.spirv);
            d.readFully(p.reflection);
            check(d.read() == -1 && Arrays.equals(codeHash, sha().digest(p.spirv)) &&
                    Arrays.equals(metadataHash, sha().digest(p.reflection)), "entry digest mismatch");
            validate(p, stage);
            return p;
        }
    }

    private void publish(Path dest, byte[] id, Product p) throws IOException {
        long available = budget - HEADER - p.spirv.length - p.reflection.length;
        check(available >= 0, "artifact exceeds budget");
        List<File> entries = new ArrayList<>();
        long used = 0;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(root)) {
            for (Path path : files) {
                String name = path.getFileName().toString();
                if (name.startsWith(".building-") && name.endsWith(".tmp")) {
                    Files.deleteIfExists(path);
                } else if (ENTRY_NAME.matcher(name).matches()) {
                    if (!path.equals(dest)) {
                        entries.add(path.toFile());
                        used += Files.size(path);
                    }
                }
            }
        }
        entries.sort(Comparator.comparingLong(File::lastModified).thenComparing(File::getName));
        int remaining = entries.size();
        for (File f : entries) {
            if (used <= available && remaining < MAX_ENTRIES) break;
            long n = Files.size(f.toPath());
            Files.delete(f.toPath());
            used -= n;
            remaining--;
        }
        Path temp = Files.createTempFile(root, ".building-", ".tmp");
        try {
            try (FileOutputStream file = new FileOutputStream(temp.toFile());
                 DataOutputStream out = new DataOutputStream(new BufferedOutputStream(file))) {
                out.writeInt(MAGIC);
                out.write(id);
                out.writeInt(p.spirv.length);
                out.writeInt(p.reflection.length);
                out.write(sha().digest(p.spirv));
                out.write(sha().digest(p.reflection));
                out.write(p.spirv);
                out.write(p.reflection);
                out.flush();
                file.getFD().sync();
            }
            Files.move(temp, dest, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    public Result getOrCompile(String stage, byte[] machine, byte[] control, String compilerIdentity,
                               byte[] options, Compiler compiler) throws IOException {
        return resolve(stage, machine, control, compilerIdentity, options, Objects.requireNonNull(compiler), false);
    }

    public Result rebuild(String stage, byte[] machine, byte[] control, String compilerIdentity,
                          byte[] options, Compiler compiler) throws IOException {
        return resolve(stage, machine, control, compilerIdentity, options, Objects.requireNonNull(compiler), true);
    }

    /** Missing or invalid ready translations return null when the handset has no local compiler. */
    public Result lookup(String stage, byte[] machine, byte[] control, String compilerIdentity,
                         byte[] options) throws IOException {
        return resolve(stage, machine, control, compilerIdentity, options, null, false);
    }

    public static final class Snapshot {
        public final int entries;
        public final long bytes, budgetBytes;
        private Snapshot(int entries, long bytes, long budgetBytes) {
            this.entries = entries;
            this.bytes = bytes;
            this.budgetBytes = budgetBytes;
        }
    }

    /** Header and payload bytes in the published entries. No rehash or compilation. */
    public Snapshot snapshot() throws IOException {
        synchronized (PROCESS_LOCK) {
            if (!Files.isDirectory(root)) return new Snapshot(0, 0, budget);
            int count = 0;
            long bytes = 0;
            try (FileChannel ch = FileChannel.open(root.resolve(".lock"), StandardOpenOption.WRITE, StandardOpenOption.CREATE);
                 FileLock lock = ch.lock();
                 DirectoryStream<Path> files = Files.newDirectoryStream(root)) {
                for (Path p : files) {
                    if (ENTRY_NAME.matcher(p.getFileName().toString()).matches() &&
                            Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                        count++;
                        bytes += Files.size(p);
                    }
                }
            }
            return new Snapshot(count, bytes, budget);
        }
    }

    public void clear() throws IOException {
        synchronized (PROCESS_LOCK) {
            if (!Files.isDirectory(root)) return;
            try (FileChannel ch = FileChannel.open(root.resolve(".lock"), StandardOpenOption.WRITE, StandardOpenOption.CREATE);
                 FileLock lock = ch.lock();
                 DirectoryStream<Path> files = Files.newDirectoryStream(root)) {
                for (Path p : files) {
                    String name = p.getFileName().toString();
                    if (ENTRY_NAME.matcher(name).matches() || (name.startsWith(".building-") && name.endsWith(".tmp")))
                        Files.deleteIfExists(p);
                }
            }
        }
    }

    private Result resolve(String stage, byte[] machine, byte[] control, String compilerIdentity,
                           byte[] options, Compiler compiler, boolean force) throws IOException {
        int executionModel = model(stage);
        check(machine.length > 0 && machine.length <= MAX_MODULE && control.length <= MAX_METADATA &&
                options.length <= MAX_METADATA && !compilerIdentity.isEmpty() && compilerIdentity.length() <= 4096,
                "invalid shader inputs");
        // Snapshot the bytes once. A concurrently replaced mod file cannot change the compile input.
        byte[] code = machine.clone(), ctl = control.clone(), config = options.clone();
        byte[] id = identity(utf8("pjdv-nvn-spirv-v1"), utf8(stage), utf8(compilerIdentity), config, code, ctl);
        String key = hex(id);
        Path dest = root.resolve(key + ".pjs");
        synchronized (PROCESS_LOCK) {
            FileChannel channel;
            try {
                Files.createDirectories(root);
                channel = FileChannel.open(root.resolve(".lock"), StandardOpenOption.WRITE, StandardOpenOption.CREATE);
            } catch (IOException unavailable) {
                if (compiler == null) return null;
                Product fresh = compiler.compile(code, ctl, config);
                validate(fresh, executionModel);
                return new Result(key, fresh, Status.UNCACHED);
            }
            try (FileChannel ch = channel; FileLock lock = ch.lock()) {
                Product cached = null;
                if (!force && Files.isRegularFile(dest, LinkOption.NOFOLLOW_LINKS)) {
                    try { cached = read(dest, id, executionModel); }
                    catch (IOException invalid) {
                        // Remove only this rejected artifact. A read-only cache can still serve other entries.
                        try { Files.deleteIfExists(dest); } catch (IOException ignored) {}
                    }
                }
                if (cached != null) {
                    dest.toFile().setLastModified(System.currentTimeMillis());
                    return new Result(key, cached, Status.HIT);
                }
                if (compiler == null) return null;
                Product fresh = compiler.compile(code, ctl, config);
                validate(fresh, executionModel);
                try { publish(dest, id, fresh); }
                catch (IOException unavailable) { return new Result(key, fresh, Status.UNCACHED); }
                return new Result(key, fresh, Status.COMPILED);
            }
        }
    }
}
