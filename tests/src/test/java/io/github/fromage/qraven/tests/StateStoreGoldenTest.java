package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.Cbor;
import io.github.fromage.qraven.hardcoded.ModuleInfo;
import io.github.fromage.qraven.hardcoded.StateStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The hand-written state codec against the reflective one it replaced ({@link ReflectiveStateOracle}, unchanged): the
 * same input gives the same bytes, and what the old code wrote the new code reads back to the same modules.
 */
class StateStoreGoldenTest {

    private static final String VERSION = "1.2.3";
    private static final Path ROOT = Path.of("/projects/demo");
    private static final String KEY = "environment-1";

    private static List<ModuleInfo> richModules() throws Exception {
        List<ModuleInfo> modules = new ArrayList<>();
        // everything set, nothing null or empty
        for (int i = 0; i < 20; i++) {
            modules.add(StateCodecSupport.module(new Random(1000 + i), false, "full" + i));
        }
        // random: nulls, empties, repeated strings, null elements, unsorted maps
        for (int i = 0; i < 300; i++) {
            modules.add(StateCodecSupport.module(new Random(i), true, "random" + i));
        }
        // the fixture used by the other state tests, a module with nothing set, and one with only defaults
        modules.add(ModuleInfoFixtures.populated("fixture"));
        modules.add(new ModuleInfo());
        ModuleInfo nulls = new ModuleInfo();
        nulls.setGroupId("com.test");
        nulls.setArtifactId("nulls");
        nulls.setPackaging(null);
        nulls.setCompileClasspath(null);
        nulls.setOptionalClasspathEntries(null);
        nulls.setFilterProperties(null);
        nulls.setReactorDependencyExclusions(null);
        nulls.setResourceDirs(null);
        modules.add(nulls);
        // null elements, empty and non-sorted collections, a null record in a list, strings shared between fields
        ModuleInfo edge = new ModuleInfo();
        edge.setGroupId("com.test");
        edge.setArtifactId("edge");
        edge.setCompileClasspath(new ArrayList<>(java.util.Arrays.asList("z.jar", null, "a.jar", "z.jar", "")));
        edge.setOptionalClasspathEntries(new LinkedHashSet<>(java.util.Arrays.asList("z", null, "a")));
        Map<String, String> unsorted = new LinkedHashMap<>();
        unsorted.put("zeta", "1");
        unsorted.put("alpha", null);
        unsorted.put("mid", "z.jar");
        edge.setManifestEntries(unsorted);
        Map<String, Set<String>> exclusions = new LinkedHashMap<>();
        exclusions.put("zz", new LinkedHashSet<>(List.of("b", "a")));
        exclusions.put("aa", null);
        exclusions.put("mm", new LinkedHashSet<>());
        edge.setReactorDependencyExclusions(exclusions);
        edge.setResourceDirs(new ArrayList<>(java.util.Arrays.asList(null,
                new ModuleInfo.ResourceDir(null, true, null, null, List.of("x")),
                new ModuleInfo.ResourceDir("src/main/resources", false, "", List.of(), List.of()))));
        edge.setShadeExecutions(new ArrayList<>(List.of(new ModuleInfo.ShadeExecution(null, true, null, null,
                new ArrayList<>(java.util.Arrays.asList(null, new ModuleInfo.ShadeFilter("a:b", null))), null))));
        edge.setBaseDir(Path.of("/z/café"));
        edge.setPomFile(Path.of("relative/pom.xml"));
        modules.add(edge);
        return modules;
    }

    @Test
    void theNewCodecWritesTheBytesTheReflectiveOneWrote(@TempDir Path dir) throws Exception {
        List<ModuleInfo> modules = richModules();
        byte[] expected = ReflectiveStateOracle.file(VERSION, ROOT, KEY, modules);

        Path file = dir.resolve("state.cbor");
        StateStore.write(file, VERSION, ROOT, KEY, modules);

        assertThat(Files.readAllBytes(file)).hasSameSizeAs(expected).isEqualTo(expected);
        assertThat(expected.length).as("the golden state is not trivial").isGreaterThan(100_000);
    }

    @Test
    void theSameBytesWithNoVersionAndNoKeyAndAnEmptyModuleList(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("state.cbor");
        StateStore.write(file, null, ROOT, null, List.of());
        assertThat(Files.readAllBytes(file)).isEqualTo(ReflectiveStateOracle.file(null, ROOT, null, List.of()));
    }

    @Test
    void aLargeStringTableUsesTheSameReferencesAsBefore(@TempDir Path dir) throws Exception {
        // more than 65536 distinct strings, so that references need 1, 2 and 4 byte heads
        List<ModuleInfo> modules = new ArrayList<>();
        for (int m = 0; m < 5; m++) {
            ModuleInfo module = new ModuleInfo();
            module.setGroupId("com.test");
            module.setArtifactId("big" + m);
            List<String> classpath = new ArrayList<>();
            for (int i = 0; i < 15_000; i++) {
                classpath.add("/repo/lib" + (m * 15_000 + i) + ".jar");
            }
            module.setCompileClasspath(classpath);
            modules.add(module);
        }
        Path file = dir.resolve("state.cbor");
        StateStore.write(file, VERSION, ROOT, KEY, modules);

        assertThat(Files.readAllBytes(file)).isEqualTo(ReflectiveStateOracle.file(VERSION, ROOT, KEY, modules));
    }

    @Test
    void theNewCodecReadsWhatTheReflectiveOneWrote(@TempDir Path dir) throws Exception {
        List<ModuleInfo> modules = richModules();
        Path file = dir.resolve("state.cbor");
        Files.write(file, ReflectiveStateOracle.file(VERSION, ROOT, KEY, modules));

        StateStore.State state = StateStore.read(file, VERSION, ROOT, KEY).orElseThrow();

        assertThat(state.size()).isEqualTo(modules.size());
        for (int i = 0; i < modules.size(); i++) {
            ModuleInfo restored = state.module(i);
            // what was stored, collection order included
            assertThat(StateCodecSupport.difference(modules.get(i), restored, "module " + i, false)).isNull();
            // and exactly what the reflective decoder gives: same values, same collection classes
            ModuleInfo reflective = decodeReflectively(Files.readAllBytes(file), i);
            assertThat(StateCodecSupport.difference(reflective, restored, "module " + i, true)).isNull();
        }
    }

    @Test
    void theNewCodecRoundTripsItsOwnOutput(@TempDir Path dir) throws Exception {
        List<ModuleInfo> modules = richModules();
        Path file = dir.resolve("state.cbor");
        StateStore.write(file, VERSION, ROOT, KEY, modules);

        StateStore.State state = StateStore.read(file, VERSION, ROOT, KEY).orElseThrow();

        for (int i = 0; i < modules.size(); i++) {
            assertThat(StateCodecSupport.difference(modules.get(i), state.module(i), "module " + i, false)).isNull();
        }
    }

    /** Decodes module {@code index} of a state file with the reflective decoder, finding the records as StateStore.read does. */
    private static ModuleInfo decodeReflectively(byte[] data, int index) {
        Cbor.Reader top = new Cbor.Reader(data);
        top.array();
        Cbor.Range body = top.bytes();
        Cbor.Reader r = new Cbor.Reader(data, body.offset(), body.length());
        r.array();
        r.uint();
        r.text();
        r.text();
        r.text();
        r.text();
        String[] strings = new String[r.array()];
        for (int i = 0; i < strings.length; i++) {
            strings[i] = r.text();
        }
        int count = r.array();
        for (int i = 0; i < count; i++) {
            r.text();
        }
        r.array();
        Cbor.Range range = null;
        for (int i = 0; i <= index; i++) {
            range = r.bytes();
        }
        return ReflectiveStateOracle.decode(new Cbor.Reader(data, range.offset(), range.length()), strings);
    }
}
