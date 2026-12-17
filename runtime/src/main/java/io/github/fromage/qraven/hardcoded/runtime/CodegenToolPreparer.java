package io.github.fromage.qraven.hardcoded.runtime;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Prepares, before any module thread starts, the executables that Quarkus' gRPC code generation
 * would otherwise copy into each module's {@code target/} and exec right away.
 *
 * <p>Copying an executable while another thread forks makes the fork child inherit the copy's
 * write handle until it execs; the copying thread's own exec then fails with ETXTBSY
 * ("Text file busy"). If the files already exist, {@code GrpcCodeGen.makeExecutableFromPath}
 * returns early and nothing is written while module threads spawn processes.
 *
 * <p>One canonical copy is made per distinct source artifact (so per version), then hard linked
 * (or copied when linking fails) at each module's expected path.
 *
 * <p>Not covered: the third executable, the Quarkus plugin wrapper script, is written by
 * {@code GrpcCodeGen} to a random temp file name with a per-run content, so it cannot be
 * prepared upfront.
 */
public final class CodegenToolPreparer {

    /** A tool to place at {@code target}, copied from {@code source}. */
    public record Tool(Path source, Path target) {}

    private CodegenToolPreparer() {}

    /**
     * Collects the tools needed by the given modules. Only modules that run gRPC code generation
     * (a code generation goal, protoc and plugin versions known, a proto directory present) are
     * considered, so other modules cost a few field reads.
     */
    public static List<Tool> collect(Collection<? extends ModuleBuild> modules) {
        String classifier = QuarkusBuildHelper.osClassifier();
        if (classifier == null) return List.of();
        Path m2 = Path.of(System.getProperty("user.home"), ".m2", "repository");
        List<Tool> tools = new ArrayList<>();
        for (ModuleBuild m : modules) {
            String protoc = m.protocVersion();
            String grpc = m.grpcVersion();
            if (protoc == null || grpc == null || !m.hasCodeGenProviders()) continue;
            boolean main = m.hasGenerateCodeGoal() && Files.isDirectory(m.protoSourceDir());
            boolean test = m.hasGenerateCodeTestsGoal() && Files.isDirectory(m.testProtoSourceDir());
            if (!main && !test) continue;
            Path target = m.targetDir();
            tools.add(new Tool(
                    m2.resolve("com/google/protobuf/protoc/" + protoc + "/protoc-" + protoc + "-" + classifier + ".exe"),
                    target.resolve("com.google.protobuf-protoc-" + classifier + "-exe")));
            tools.add(new Tool(
                    m2.resolve("io/grpc/protoc-gen-grpc-java/" + grpc + "/protoc-gen-grpc-java-" + grpc + "-" + classifier + ".exe"),
                    target.resolve("io.grpc-protoc-gen-grpc-java-" + classifier + "-exe")));
        }
        return tools;
    }

    /**
     * Makes every target exist and be executable. Must run before any thread spawns a process.
     * Targets that already exist are left alone (as Quarkus does); sources that do not exist are
     * skipped, leaving the error reporting to Quarkus. Best effort: failures are not fatal, the
     * module's own code generation then falls back to its usual copy.
     *
     * @return number of targets created
     */
    public static int prepare(Collection<Tool> tools, Path canonicalDir) {
        Map<Path, Path> canonicalBySource = new LinkedHashMap<>();
        int created = 0;
        for (Tool tool : tools) {
            try {
                if (Files.exists(tool.target()) || !Files.isRegularFile(tool.source())) continue;
                Path canonical = canonicalBySource.get(tool.source());
                if (canonical == null) {
                    canonical = canonicalDir.resolve(canonicalBySource.size() + "-" + tool.source().getFileName());
                    Files.createDirectories(canonicalDir);
                    Files.copy(tool.source(), canonical, StandardCopyOption.REPLACE_EXISTING);
                    if (!canonical.toFile().setExecutable(true)) continue;
                    canonicalBySource.put(tool.source(), canonical);
                }
                Files.createDirectories(tool.target().getParent());
                try {
                    Files.createLink(tool.target(), canonical);
                } catch (IOException | UnsupportedOperationException | SecurityException e) {
                    Files.copy(canonical, tool.target(), StandardCopyOption.REPLACE_EXISTING);
                    tool.target().toFile().setExecutable(true);
                }
                created++;
            } catch (IOException | RuntimeException e) {
                // best effort: GrpcCodeGen copies it itself if it is missing
            }
        }
        return created;
    }
}
