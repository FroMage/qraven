package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.ModuleInfo;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The state's schema hash and text dump reflect over ModuleInfo and every record reachable from it (encoding and
 * decoding no longer do), which a native image only allows for registered classes: reflect-config.json must list all
 * of them. The entries keep all their flags: they could not be narrowed without a native image to prove it.
 */
class ReflectConfigTest {

    private static final String CONFIG = "META-INF/native-image/io.github.fromage.qraven/qraven-model/reflect-config.json";

    @Test
    void everyRecordReachableFromTheStateModelIsRegistered() throws IOException {
        Set<String> reachable = new TreeSet<>();
        reachable.add(ModuleInfo.class.getName());
        for (Field f : ModuleInfo.class.getDeclaredFields()) {
            collect(f.getGenericType(), reachable);
        }
        assertThat(registered()).containsAll(reachable);
    }

    private static void collect(Type type, Set<String> out) {
        if (type instanceof ParameterizedType p) {
            for (Type a : p.getActualTypeArguments()) {
                collect(a, out);
            }
        } else if (type instanceof Class<?> c && c.isRecord() && out.add(c.getName())) {
            for (RecordComponent rc : c.getRecordComponents()) {
                collect(rc.getGenericType(), out);
            }
        }
    }

    private static Set<String> registered() throws IOException {
        try (InputStream in = ModuleInfo.class.getClassLoader().getResourceAsStream(CONFIG)) {
            assertThat(in).as(CONFIG).isNotNull();
            Matcher m = Pattern.compile("\"name\"\\s*:\\s*\"([^\"]+)\"").matcher(new String(in.readAllBytes()));
            Set<String> names = new TreeSet<>();
            while (m.find()) {
                names.add(m.group(1));
            }
            return names;
        }
    }
}
