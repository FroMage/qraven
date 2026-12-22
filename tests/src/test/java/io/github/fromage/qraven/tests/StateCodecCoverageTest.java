package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.ModuleInfo;
import io.github.fromage.qraven.hardcoded.StateStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.lang.reflect.RecordComponent;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The state codec is written out by hand, so a field added to ModuleInfo, or a component added to one of its records,
 * has to be added to it too. These tests fail until it is: they fill every field and component of every type
 * reachable from ModuleInfo (found by reflection, so the new one is included) with distinctive values and require
 * the state to come back identical. A stale codec either does not compile (a record constructor changed) or
 * loses the value (a field it does not know), or reads the wrong field (an order it does not match).
 */
class StateCodecCoverageTest {

    private static final String VERSION = "1.2.3";
    private static final Path ROOT = Path.of("/projects/demo");
    private static final String KEY = "environment-1";

    @Test
    void theFixtureReachesEveryRecordTypeAndFillsEveryComponent() throws Exception {
        Set<Class<?>> reachable = StateCodecSupport.recordTypes();
        assertThat(reachable).as("record types reachable from ModuleInfo").hasSizeGreaterThanOrEqualTo(7);

        Set<String> filled = new TreeSet<>();
        ModuleInfo module = StateCodecSupport.module(new Random(7), false, "full");
        StateCodecSupport.recordTypesIn(module, filled);
        assertThat(filled).isEqualTo(StateCodecSupport.names(reachable));

        // nothing in the fixture is null or empty, so a value that is dropped or left at its default is seen
        ModuleInfo defaults = new ModuleInfo();
        for (Field f : ModuleInfoFixtures.declaredFields()) {
            f.setAccessible(true);
            if (f.getType() != boolean.class) {
                assertThat(StateCodecSupport.difference(f.get(module), f.get(defaults), f.getName(), false))
                        .as("fixture leaves %s at its default", f.getName()).isNotNull();
            }
            assertNoNullOrEmpty(f.get(module), f.getName());
        }
    }

    private static void assertNoNullOrEmpty(Object value, String where) throws Exception {
        assertThat(value).as(where).isNotNull();
        if (value instanceof Collection<?> c) {
            assertThat(c).as(where).isNotEmpty();
            int i = 0;
            for (Object o : c) {
                assertNoNullOrEmpty(o, where + "[" + i++ + "]");
            }
        } else if (value instanceof Map<?, ?> m) {
            assertThat(m).as(where).isNotEmpty();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                assertNoNullOrEmpty(e.getValue(), where + "{" + e.getKey() + "}");
            }
        } else if (value.getClass().isRecord()) {
            for (RecordComponent c : value.getClass().getRecordComponents()) {
                c.getAccessor().setAccessible(true);
                assertNoNullOrEmpty(c.getAccessor().invoke(value), where + "." + c.getName());
            }
        }
    }

    @Test
    void everyFieldAndComponentSurvivesTheCodec(@TempDir Path dir) throws Exception {
        // many modules, so that two booleans (the only values that are not unique) swapped by a mistake are seen
        List<ModuleInfo> modules = new java.util.ArrayList<>();
        for (int i = 0; i < 40; i++) {
            modules.add(StateCodecSupport.module(new Random(i), false, "full" + i));
        }
        Path file = dir.resolve("state.cbor");
        StateStore.write(file, VERSION, ROOT, KEY, modules);

        StateStore.State state = StateStore.read(file, VERSION, ROOT, KEY).orElseThrow();

        assertThat(state.size()).isEqualTo(modules.size());
        for (int i = 0; i < modules.size(); i++) {
            assertThat(StateCodecSupport.difference(modules.get(i), state.module(i), "module " + i, false)).isNull();
        }
    }

    @Test
    void everyFieldAndComponentSurvivesTheCodecWhenSomeAreNullOrEmpty(@TempDir Path dir) throws Exception {
        List<ModuleInfo> modules = new java.util.ArrayList<>();
        for (int i = 0; i < 200; i++) {
            modules.add(StateCodecSupport.module(new Random(5000 + i), true, "random" + i));
        }
        Path file = dir.resolve("state.cbor");
        StateStore.write(file, VERSION, ROOT, KEY, modules);

        StateStore.State state = StateStore.read(file, VERSION, ROOT, KEY).orElseThrow();

        for (int i = 0; i < modules.size(); i++) {
            assertThat(StateCodecSupport.difference(modules.get(i), state.module(i), "module " + i, false)).isNull();
        }
    }

    @Test
    void theSchemaHashIsTheOneDerivedFromTheStructureOfTheRecords(@TempDir Path dir) throws Exception {
        // the hash stored in a file is the reflective one (so it changes whenever a field or a component is added)
        Path file = dir.resolve("state.cbor");
        StateStore.write(file, VERSION, ROOT, KEY, List.of(new ModuleInfo()));
        byte[] written = java.nio.file.Files.readAllBytes(file);
        String hash = ReflectiveStateOracle.schemaHash();
        assertThat(new String(written, java.nio.charset.StandardCharsets.ISO_8859_1)).contains(hash);
        // and it describes every reachable record type, so adding a component to any of them changes it
        String description = ReflectiveStateOracle.describe(ModuleInfo.class);
        for (Class<?> record : StateCodecSupport.recordTypes()) {
            for (RecordComponent c : record.getRecordComponents()) {
                assertThat(description).as("%s.%s", record.getSimpleName(), c.getName()).contains(c.getName() + ":");
            }
        }
        for (Field f : ModuleInfoFixtures.declaredFields()) {
            assertThat(description).as(f.getName()).contains(f.getName() + ":");
        }
    }
}
