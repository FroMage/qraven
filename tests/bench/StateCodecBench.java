import io.github.fromage.qraven.hardcoded.ModuleInfo;
import io.github.fromage.qraven.hardcoded.StateStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

/**
 * Times the state codec on a real state: StateStore.write of every module (cold, then warm), StateStore.read alone
 * (CRC, string table, schema hash) and the decoding of every module (what an {@code -i} run does). Not part of the
 * build or of CI: it is run by hand, on a quiet machine, once on the code to compare and once on the new code.
 *
 * <pre>
 * mvn -q install -DskipTests                       # the model classes are in model/target/classes
 * mvn -q -f cli/pom.xml dependency:build-classpath -Dmdep.outputFile=/tmp/qraven-cp.txt
 * CP="model/target/classes:$(cat /tmp/qraven-cp.txt)"
 * java -cp "$CP" tests/bench/StateCodecBench.java ~/quarkus/target/qraven/state.cbor [rounds]
 * </pre>
 *
 * The state must have been written by the same code (the schema hash is checked); the bytes it writes go to a
 * temporary file next to the JVM's temp directory and are deleted at the end. The thread's allocation per write is
 * reported too. Run each of the two builds a few times: the figures of one JVM are only as stable as the machine.
 */
public class StateCodecBench {

    @SuppressWarnings("deprecation")
    public static void main(String[] args) throws Exception {
        Path in = Path.of(args[0]);
        int rounds = args.length > 1 ? Integer.parseInt(args[1]) : 30;
        Path out = Files.createTempFile("state-codec-bench", ".cbor");
        try {
            var state = StateStore.read(in, null, null, null).orElseThrow(
                    () -> new IllegalStateException("no usable state in " + in + " (written by other code?)"));
            List<ModuleInfo> modules = state.modules();
            System.out.println("modules=" + modules.size() + " bytes=" + Files.size(in));

            com.sun.management.ThreadMXBean threads =
                    (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
            long thread = Thread.currentThread().getId(); // threadId() needs a JDK 19

            long[] write = new long[rounds];
            long allocated = 0;
            for (int i = 0; i < rounds; i++) {
                long before = threads.getThreadAllocatedBytes(thread);
                long t0 = System.nanoTime();
                StateStore.write(out, "bench", Path.of("/bench"), "key", modules);
                write[i] = System.nanoTime() - t0;
                if (i == rounds / 2) {
                    allocated = threads.getThreadAllocatedBytes(thread) - before;
                }
            }
            System.out.printf("write: cold %.1f ms, warm median %.1f ms (min %.1f ms), %.1f MB allocated per write%n",
                    write[0] / 1e6, median(write), min(write), allocated / 1e6);

            long[] read = new long[rounds];
            long[] decode = new long[rounds];
            for (int i = 0; i < rounds; i++) {
                long t0 = System.nanoTime();
                var s = StateStore.read(out, "bench", Path.of("/bench"), "key").orElseThrow();
                read[i] = System.nanoTime() - t0;
                t0 = System.nanoTime();
                int count = s.modules().size();
                decode[i] = System.nanoTime() - t0;
                if (count != modules.size()) {
                    throw new IllegalStateException("decoded " + count + " modules, expected " + modules.size());
                }
            }
            System.out.printf("StateStore.read alone: cold %.1f ms, warm median %.1f ms%n", read[0] / 1e6, median(read));
            // the first round is not cold: the modules were decoded once above to have something to write
            System.out.printf("decode all modules: first %.1f ms, warm median %.1f ms (min %.1f ms)%n",
                    decode[0] / 1e6, median(decode), min(decode));
        } finally {
            Files.deleteIfExists(out);
        }
    }

    private static double median(long[] nanos) {
        long[] sorted = nanos.clone();
        Arrays.sort(sorted);
        return sorted[sorted.length / 2] / 1e6;
    }

    private static double min(long[] nanos) {
        return Arrays.stream(nanos).min().orElse(0) / 1e6;
    }
}
