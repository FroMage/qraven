package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.ModuleInfo;

import org.apache.maven.model.Model;
import org.apache.maven.model.io.xpp3.MavenXpp3Writer;

import java.io.StringWriter;
import java.lang.reflect.Field;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;

/**
 * Test helpers for the state codec: modules filled by reflection (so that a field added to ModuleInfo or to one of
 * its records is filled too), and a deep comparison that does not rely on equals() (ModuleInfo has none, Model's
 * is identity).
 */
final class StateCodecSupport {

    private StateCodecSupport() {
    }

    private static final String[] POOL = { "", "a", "jar", "com.example:lib:1.0", "/home/u/.m2/repository/x/y/1.0/y-1.0.jar",
            "café über", "日本語", "emoji 😀", "quote\"back\\slash", "line\nbreak\ttab", "${project.basedir}/target" };

    /** Every record type reachable from ModuleInfo through its fields, ModuleInfo itself excluded. */
    static Set<Class<?>> recordTypes() {
        Set<Class<?>> out = new LinkedHashSet<>();
        for (Field f : ModuleInfoFixtures.declaredFields()) {
            collect(f.getGenericType(), out);
        }
        return out;
    }

    private static void collect(Type type, Set<Class<?>> out) {
        if (type instanceof ParameterizedType p) {
            for (Type a : p.getActualTypeArguments()) {
                collect(a, out);
            }
        } else if (type instanceof Class<?> c && c.isRecord() && out.add(c)) {
            for (RecordComponent rc : c.getRecordComponents()) {
                collect(rc.getGenericType(), out);
            }
        }
    }

    /**
     * A module whose every field holds a distinctive value. With {@code nulls} false nothing is null or empty and
     * every string is unique, so that two components swapped in the codec cannot go unnoticed; with it true values
     * are random, including nulls, empty collections, repeated strings and null elements.
     */
    static ModuleInfo module(Random random, boolean nulls, String artifactId) throws Exception {
        Filler filler = new Filler(random, nulls);
        ModuleInfo module = new ModuleInfo();
        for (Field f : ModuleInfoFixtures.declaredFields()) {
            f.setAccessible(true);
            f.set(module, filler.value(f.getGenericType(), f.getName()));
        }
        if (artifactId != null) {
            module.setGroupId("com.test");
            module.setArtifactId(artifactId);
        }
        return module;
    }

    private static final class Filler {
        private final Random random;
        private final boolean nulls;
        private int counter;

        Filler(Random random, boolean nulls) {
            this.random = random;
            this.nulls = nulls;
        }

        private boolean chance(int percent) {
            return nulls && random.nextInt(100) < percent;
        }

        private String string(String name) {
            if (nulls && random.nextInt(3) == 0) {
                return POOL[random.nextInt(POOL.length)];
            }
            return name + "-" + (++counter) + "-" + Integer.toHexString(random.nextInt());
        }

        private int size() {
            return nulls ? random.nextInt(5) : 2 + random.nextInt(3);
        }

        Object value(Type type, String name) throws Exception {
            Class<?> raw = type instanceof ParameterizedType p ? (Class<?>) p.getRawType() : (Class<?>) type;
            if (raw == boolean.class) {
                return random.nextBoolean();
            }
            if (chance(15)) {
                return null;
            }
            if (raw == String.class) {
                return string(name);
            }
            if (Path.class.isAssignableFrom(raw)) {
                return Path.of("/tmp/" + string(name).replace('\n', '_').replace('\t', '_'));
            }
            if (raw == Model.class) {
                Model model = new Model();
                model.setGroupId("g-" + string(name));
                model.setArtifactId("a-" + string(name));
                model.setVersion("1." + random.nextInt(9));
                return model;
            }
            Type[] args = type instanceof ParameterizedType p ? p.getActualTypeArguments() : new Type[0];
            if (List.class.isAssignableFrom(raw)) {
                List<Object> list = new ArrayList<>();
                for (int i = 0, n = size(); i < n; i++) {
                    list.add(value(args[0], name));
                }
                return list;
            }
            if (Set.class.isAssignableFrom(raw)) {
                Set<Object> set = new LinkedHashSet<>();
                for (int i = 0, n = size(); i < n; i++) {
                    set.add(value(args[0], name));
                }
                return set;
            }
            if (Map.class.isAssignableFrom(raw)) {
                Map<Object, Object> map = new LinkedHashMap<>();
                for (int i = 0, n = size(); i < n; i++) {
                    // keys in no particular order, so that the iteration order is not the sorted one
                    map.put("k" + random.nextInt(1000) + "-" + string(name), value(args[1], name));
                }
                return map;
            }
            if (raw.isRecord()) {
                RecordComponent[] components = raw.getRecordComponents();
                Object[] values = new Object[components.length];
                Class<?>[] types = new Class<?>[components.length];
                for (int i = 0; i < components.length; i++) {
                    values[i] = value(components[i].getGenericType(), components[i].getName());
                    types[i] = components[i].getType();
                }
                return raw.getDeclaredConstructor(types).newInstance(values);
            }
            throw new AssertionError("this test does not know how to populate " + type);
        }
    }

    // ---------------------------------------------------------------- comparison

    /**
     * Where two values differ, or null when they are the same: nulls, strings, booleans, Paths (as text), Models (as
     * XML), collections and maps in iteration order, records and ModuleInfos component by component. With
     * {@code sameTypes} the collections must also be of the same classes.
     */
    static String difference(Object a, Object b, String where, boolean sameTypes) throws Exception {
        if (a == null || b == null) {
            return a == b ? null : where + ": " + a + " != " + b;
        }
        if (sameTypes && a.getClass() != b.getClass()) {
            return where + ": " + a.getClass() + " != " + b.getClass();
        }
        if (a instanceof Model ma && b instanceof Model mb) {
            return xml(ma).equals(xml(mb)) ? null : where + ": models differ";
        }
        if (a instanceof Path || b instanceof Path) {
            return a instanceof Path && b instanceof Path && a.toString().equals(b.toString()) ? null
                    : where + ": " + a + " != " + b;
        }
        if (a instanceof Collection<?> ca && b instanceof Collection<?> cb) {
            if (ca.size() != cb.size()) {
                return where + ": size " + ca.size() + " != " + cb.size();
            }
            Iterator<?> ib = cb.iterator();
            int i = 0;
            for (Object x : ca) {
                String d = difference(x, ib.next(), where + "[" + i++ + "]", sameTypes);
                if (d != null) {
                    return d;
                }
            }
            return null;
        }
        if (a instanceof Map<?, ?> ma && b instanceof Map<?, ?> mb) {
            if (ma.size() != mb.size()) {
                return where + ": size " + ma.size() + " != " + mb.size();
            }
            Iterator<? extends Map.Entry<?, ?>> ib = mb.entrySet().iterator();
            for (Map.Entry<?, ?> e : ma.entrySet()) {
                Map.Entry<?, ?> other = ib.next();
                String d = difference(e.getKey(), other.getKey(), where + ".key", sameTypes);
                if (d == null) {
                    d = difference(e.getValue(), other.getValue(), where + "{" + e.getKey() + "}", sameTypes);
                }
                if (d != null) {
                    return d;
                }
            }
            return null;
        }
        if (a.getClass().isRecord()) {
            for (RecordComponent c : a.getClass().getRecordComponents()) {
                c.getAccessor().setAccessible(true);
                String d = difference(c.getAccessor().invoke(a), c.getAccessor().invoke(b),
                        where + "." + c.getName(), sameTypes);
                if (d != null) {
                    return d;
                }
            }
            return null;
        }
        if (a instanceof ModuleInfo) {
            for (Field f : ModuleInfoFixtures.declaredFields()) {
                f.setAccessible(true);
                String d = difference(f.get(a), f.get(b), where + "." + f.getName(), sameTypes);
                if (d != null) {
                    return d;
                }
            }
            return null;
        }
        return a.equals(b) ? null : where + ": " + a + " != " + b;
    }

    private static String xml(Model model) throws Exception {
        StringWriter w = new StringWriter();
        new MavenXpp3Writer().write(w, model);
        return w.toString();
    }

    /** The record types found in a value, to check that a fixture reaches all of them. */
    static void recordTypesIn(Object value, Set<String> out) throws Exception {
        if (value instanceof Collection<?> c) {
            for (Object o : c) {
                recordTypesIn(o, out);
            }
        } else if (value instanceof Map<?, ?> m) {
            for (Object o : m.values()) {
                recordTypesIn(o, out);
            }
        } else if (value != null && value.getClass().isRecord()) {
            out.add(value.getClass().getName());
            for (RecordComponent c : value.getClass().getRecordComponents()) {
                c.getAccessor().setAccessible(true);
                recordTypesIn(c.getAccessor().invoke(value), out);
            }
        } else if (value instanceof ModuleInfo) {
            for (Field f : ModuleInfoFixtures.declaredFields()) {
                f.setAccessible(true);
                recordTypesIn(f.get(value), out);
            }
        }
    }

    static Set<String> names(Set<Class<?>> types) {
        Set<String> out = new TreeSet<>();
        for (Class<?> c : types) {
            out.add(c.getName());
        }
        return out;
    }
}
