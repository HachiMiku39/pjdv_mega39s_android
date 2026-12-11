import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.Locale;

/** Analyzes the monotonic FT/Mega Mix DSC format used by the Ghost Rule benchmark.
 * stdin accepts a privately supplied chart. stdout includes only aggregate measurements.
 * No runtime events, inputs or scores are generated.
 */
public final class ChartProfile {
    // Parameter counts for opcodes 0x00..0x6a. Format reference in README.md.
    private static final int[] ARITY = {
        0,1,4,2,2,2,7,4,2,6,2,1,6,2,1,1,
        3,2,3,5,5,4,4,5,2,0,2,4,2,2,1,21,
        0,3,2,5,1,1,7,1,1,2,1,2,1,2,3,3,
        1,2,2,3,6,6,1,1,2,3,1,2,2,4,4,1,
        2,1,2,1,1,3,3,3,2,1,9,3,2,4,2,3,
        2,24,1,2,1,3,1,3,4,1,2,6,3,2,3,3,
        4,1,1,3,3,4,2,3,3,8,2
    };
    private static final int SECOND = 100_000;
    private static final int MAX_WORDS = (16 << 20) / 4;
    private final InputStream input;
    private int words;

    private ChartProfile(InputStream input) { this.input = input; }

    private int word() throws IOException {
        if (++words > MAX_WORDS) throw new IOException("DSC size limit");
        int a = input.read(), b = input.read(), c = input.read(), d = input.read();
        if (d < 0) throw new EOFException("Incomplete DSC word or missing END");
        return a | b << 8 | c << 16 | d << 24;
    }

    private void inspect(MessageDigest digest) throws IOException {
        if (word() != 0x15122517) throw new IOException("Unsupported chart header");
        int tick = 0, musicTick = -1, endTick = -1, firstTarget = -1, lastTarget = -1;
        int targets = 0, groups = 0, peakTargets = 0, peakStart = 0;
        ArrayDeque<Integer> recentTargets = new ArrayDeque<>();
        while (true) {
            int op = word();
            if (op < 0 || op >= ARITY.length) throw new IOException("Unsupported opcode at word " + (words - 1));
            int value = 0;
            if (ARITY[op] > 0) value = word();
            for (int j = 1; j < ARITY[op]; j++) word();
            if (op == 0) break;
            if (op == 1) {
                if (value < tick) throw new IOException("Branching timeline requires guest observation");
                tick = value;
            } else if (op == 0x41 && value != 0) {
                throw new IOException("Conditional branch requires guest observation");
            } else if (op == 0x19) {
                if (musicTick >= 0) throw new IOException("Multiple music clocks");
                musicTick = tick;
            } else if (op == 0x20) {
                if (endTick >= 0) throw new IOException("Ambiguous PV duration");
                endTick = tick;
            } else if (op == 6) {
                if (endTick >= 0) throw new IOException("TARGET after PV_END");
                if (targets == 0) firstTarget = tick;
                if (lastTarget != tick) groups++;
                lastTarget = tick;
                targets++;
                while (!recentTargets.isEmpty() && tick - recentTargets.peekFirst() >= 5 * SECOND)
                    recentTargets.removeFirst();
                recentTargets.addLast(tick);
                if (recentTargets.size() > peakTargets) {
                    peakTargets = recentTargets.size();
                    peakStart = recentTargets.peekFirst();
                }
            }
        }
        if (input.read() != -1 || musicTick < 0 || endTick <= musicTick || targets == 0)
            throw new IOException("Incomplete chart structure");
        StringBuilder hash = new StringBuilder(64);
        for (byte b : digest.digest()) hash.append(String.format(Locale.ROOT, "%02x", b & 255));
        System.out.printf(Locale.ROOT,
            "{\"bytes\":%d,\"sha256\":\"%s\",\"music_to_pv_end_s\":%.5f,\"target_commands\":%d,"
            + "\"distinct_target_times\":%d,\"first_target_s\":%.5f,\"last_target_s\":%.5f,"
            + "\"peak_5s_start_s\":%.5f,\"peak_5s_targets\":%d}%n",
            words * 4, hash, (endTick - musicTick) / (double)SECOND, targets, groups,
            (firstTarget - musicTick) / (double)SECOND, (lastTarget - musicTick) / (double)SECOND,
            (peakStart - musicTick) / (double)SECOND, peakTargets);
    }

    public static void main(String[] args) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = new BufferedInputStream(new DigestInputStream(System.in, digest))) {
            new ChartProfile(input).inspect(digest);
        }
    }
}
