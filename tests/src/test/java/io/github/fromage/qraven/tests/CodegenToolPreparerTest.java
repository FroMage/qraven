package io.github.fromage.qraven.tests;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.fromage.qraven.hardcoded.runtime.CodegenToolPreparer;
import io.github.fromage.qraven.hardcoded.runtime.CodegenToolPreparer.Tool;

class CodegenToolPreparerTest {

    @TempDir
    Path tmp;

    private Path source(String name, String content) throws IOException {
        Path p = tmp.resolve("m2").resolve(name);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content);
        return p;
    }

    @Test
    void preparesCompleteExecutableFilesBeforeAnyModuleRuns() throws IOException {
        Path v4 = source("protoc-4.exe", "#!/bin/sh\nexit 0\n".repeat(1000));
        Path v3 = source("protoc-3.exe", "#!/bin/sh\nexit 1\n");
        List<Tool> tools = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            tools.add(new Tool(i == 7 ? v3 : v4, tmp.resolve("mod" + i + "/target/protoc-exe")));
        }

        int n = CodegenToolPreparer.prepare(tools, tmp.resolve("canonical"));

        assertThat(n).isEqualTo(20);
        for (Tool t : tools) {
            assertThat(t.target()).isRegularFile().isExecutable();
            assertThat(Files.readString(t.target())).isEqualTo(Files.readString(t.source()));
        }
        // the version is per source artifact: the one module on 3.x did not get the 4.x file
        assertThat(Files.readString(tools.get(7).target())).contains("exit 1");
        assertThat(Files.readString(tools.get(8).target())).contains("exit 0");
        // the shared Maven repository file is left untouched (not made executable through a link)
        assertThat(Files.isExecutable(v4)).isFalse();
    }

    @Test
    void leavesExistingTargetsAndMissingSourcesAlone() throws IOException {
        Path src = source("protoc.exe", "new");
        Path existing = tmp.resolve("a/target/protoc-exe");
        Files.createDirectories(existing.getParent());
        Files.writeString(existing, "old");
        Path missingTarget = tmp.resolve("b/target/protoc-exe");

        int n = CodegenToolPreparer.prepare(List.of(
                new Tool(src, existing),
                new Tool(tmp.resolve("m2/absent.exe"), missingTarget)), tmp.resolve("canonical"));

        assertThat(n).isZero();
        assertThat(Files.readString(existing)).isEqualTo("old");
        assertThat(missingTarget).doesNotExist();
    }

    // ---- opt-in stress run: -Dqraven.etxtbsy.stress=true [-Dqraven.etxtbsy.iterations=N] ----

    /** A ~5 MB runnable binary, like protoc: /bin/true padded with zeros (ELF ignores trailing data). */
    private Path bigBinary() throws IOException {
        Path truePath = Path.of("/bin/true");
        Assumptions.assumeTrue(Files.isExecutable(truePath), "needs /bin/true");
        Path big = tmp.resolve("m2/big.exe");
        Files.createDirectories(big.getParent());
        Files.copy(truePath, big, StandardCopyOption.REPLACE_EXISTING);
        Files.write(big, new byte[5 << 20], java.nio.file.StandardOpenOption.APPEND);
        return big;
    }

    private static int spawnAll(List<Path> exes, int threads, boolean copyFirst, Path source) throws Exception {
        AtomicInteger busy = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> ts = new ArrayList<>();
        int per = exes.size() / threads;
        for (int t = 0; t < threads; t++) {
            List<Path> mine = exes.subList(t * per, (t + 1) * per);
            Thread th = new Thread(() -> {
                try {
                    start.await();
                    for (Path exe : mine) {
                        if (copyFirst) {
                            Files.createDirectories(exe.getParent());
                            Files.copy(source, exe, StandardCopyOption.REPLACE_EXISTING);
                            exe.toFile().setExecutable(true);
                        }
                        try {
                            new ProcessBuilder(exe.toString()).start().waitFor();
                        } catch (IOException e) {
                            if (String.valueOf(e.getMessage()).contains("Text file busy")) busy.incrementAndGet();
                            else throw e;
                        } finally {
                            if (copyFirst) Files.deleteIfExists(exe);
                        }
                    }
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            ts.add(th);
            th.start();
        }
        start.countDown();
        for (Thread th : ts) th.join();
        return busy.get();
    }

    @Test
    void stressPreparedExecutablesNeverReportTextFileBusy() throws Exception {
        Assumptions.assumeTrue(Boolean.getBoolean("qraven.etxtbsy.stress"), "opt-in stress test");
        int iterations = Integer.getInteger("qraven.etxtbsy.iterations", 3000);
        int threads = 12;
        int total = iterations / threads * threads;
        Path big = bigBinary();

        List<Path> baseline = new ArrayList<>();
        List<Path> prepared = new ArrayList<>();
        List<Tool> tools = new ArrayList<>();
        for (int i = 0; i < total; i++) {
            baseline.add(tmp.resolve("base" + i + "/target/exe"));
            Path p = tmp.resolve("prep" + i + "/target/exe");
            prepared.add(p);
            tools.add(new Tool(big, p));
        }

        // without preparation: every thread copies then spawns (what GrpcCodeGen does)
        int baselineBusy = spawnAll(baseline, threads, true, big);
        // with preparation: all files exist before any thread spawns
        CodegenToolPreparer.prepare(tools, tmp.resolve("canonical"));
        int preparedBusy = spawnAll(prepared, threads, false, big);

        System.out.println("ETXTBSY stress: iterations=" + total + " threads=" + threads
                + " withoutPreparation=" + baselineBusy + " withPreparation=" + preparedBusy);
        assertThat(preparedBusy).isZero();
    }
}
