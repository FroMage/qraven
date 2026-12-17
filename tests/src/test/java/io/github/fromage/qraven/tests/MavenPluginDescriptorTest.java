package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.runtime.MavenPluginDescriptorGenerator;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.NodeList;

import javax.tools.ToolProvider;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** plugin.xml generation: parameters inherited from superclasses on the classpath, and alias. */
class MavenPluginDescriptorTest {

    private static void compile(Path src, Path out, String... classpath) throws IOException {
        Files.createDirectories(out);
        List<String> args = new ArrayList<>(List.of("-d", out.toString(), "-proc:none", "-cp",
                String.join(java.io.File.pathSeparator, classpath)));
        try (Stream<Path> s = Files.walk(src)) {
            s.filter(p -> p.toString().endsWith(".java")).forEach(p -> args.add(p.toString()));
        }
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new))).isZero();
    }

    private static void write(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    @Test
    void inheritedParametersAndAlias(@TempDir Path tmp) throws Exception {
        // stand-ins for the maven-plugin-annotations (class retention, as the real ones)
        Path annSrc = tmp.resolve("ann-src");
        String pkg = "org/apache/maven/plugins/annotations/";
        write(annSrc.resolve(pkg + "Mojo.java"), """
                package org.apache.maven.plugins.annotations;
                @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.CLASS)
                public @interface Mojo { String name(); }
                """);
        write(annSrc.resolve(pkg + "Parameter.java"), """
                package org.apache.maven.plugins.annotations;
                @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.CLASS)
                public @interface Parameter {
                    String name() default ""; String alias() default ""; String property() default "";
                    String defaultValue() default ""; boolean required() default false; boolean readonly() default false;
                }
                """);
        Path annOut = tmp.resolve("ann-out");
        compile(annSrc, annOut);

        // the base mojo class lives in a jar outside the module's own classes
        Path baseSrc = tmp.resolve("base-src");
        write(baseSrc.resolve("base/BaseMojo.java"), """
                package base;
                import org.apache.maven.plugins.annotations.Parameter;
                public abstract class BaseMojo {
                    @Parameter(property = "base.flag", defaultValue = "true") protected boolean flag;
                }
                """);
        Path baseOut = tmp.resolve("base-out");
        compile(baseSrc, baseOut, annOut.toString());
        Path baseJar = tmp.resolve("base.jar");
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(baseJar))) {
            jar.putNextEntry(new JarEntry("base/BaseMojo.class"));
            Files.copy(baseOut.resolve("base/BaseMojo.class"), (OutputStream) jar);
            jar.closeEntry();
        }

        Path src = tmp.resolve("src");
        write(src.resolve("acme/MyMojo.java"), """
                package acme;
                import org.apache.maven.plugins.annotations.*;
                @Mojo(name = "go")
                public class MyMojo extends base.BaseMojo {
                    @Parameter(property = "acme.skip", alias = "acme.old-skip") boolean skip;
                }
                """);
        Path classes = tmp.resolve("classes");
        compile(src, classes, annOut.toString(), baseJar.toString());

        MavenPluginDescriptorGenerator.generate(classes, "acme", "acme-maven-plugin", "1.0", null, null,
                List.of(annOut.toString(), baseJar.toString()));

        String xml = Files.readString(classes.resolve("META-INF/maven/plugin.xml"));
        assertThat(xml).contains("<name>flag</name>", "${base.flag}", "default-value=\"true\"");
        assertThat(xml).contains("<name>skip</name>\n          <alias>acme.old-skip</alias>");
    }

    /**
     * The descriptor for the fixture in test resources (parameters with alias/defaultValue/property/required/
     * readonly/name, inherited from a superclass in the module and from one in a jar, components, @Execute)
     * is compared with expected-plugin.xml, which was produced by maven-plugin-plugin 3.8.1 for the same sources.
     */
    @Test
    void matchesMavenPluginPlugin(@TempDir Path tmp) throws Exception {
        Path res = Path.of(getClass().getResource("/plugin-descriptor").toURI());
        Path stubsOut = tmp.resolve("stubs-out");
        compile(res.resolve("stubs"), stubsOut);
        Path baseOut = tmp.resolve("base-out");
        compile(res.resolve("base"), baseOut, stubsOut.toString());
        Path baseJar = tmp.resolve("fx-base.jar");
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(baseJar))) {
            jar.putNextEntry(new JarEntry("base/OutsideBase.class"));
            Files.copy(baseOut.resolve("base/OutsideBase.class"), (OutputStream) jar);
            jar.closeEntry();
        }
        Path classes = tmp.resolve("classes");
        compile(res.resolve("plug"), classes, stubsOut.toString(), baseJar.toString());

        MavenPluginDescriptorGenerator.generate(classes, "acme", "fx-maven-plugin", "1.0", null, null,
                List.of(stubsOut.toString(), baseJar.toString()));

        Set<String> expected = flatten(res.resolve("expected-plugin.xml"));
        Set<String> actual = flatten(classes.resolve("META-INF/maven/plugin.xml"));
        assertThat(actual).isEqualTo(expected);
        // the order of the mojos, of their parameters, configuration and requirements is the one of the plugin
        assertThat(order(classes.resolve("META-INF/maven/plugin.xml"))).isEqualTo(order(res.resolve("expected-plugin.xml")));
    }

    private static List<String> order(Path file) throws Exception {
        List<String> out = new ArrayList<>();
        Document doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file.toFile());
        NodeList mojos = doc.getElementsByTagName("mojo");
        for (int i = 0; i < mojos.getLength(); i++) {
            Element mojo = (Element) mojos.item(i);
            out.add("mojo " + mojo.getElementsByTagName("goal").item(0).getTextContent());
            for (Element e : children(mojo, "parameters", "parameter")) {
                out.add("  parameter " + children(e, "name").get(0).getTextContent());
            }
            for (Element e : children(mojo, "configuration", null)) {
                out.add("  configuration " + e.getTagName());
            }
            for (Element e : children(mojo, "requirements", "requirement")) {
                out.add("  requirement " + children(e, "field-name").get(0).getTextContent());
            }
        }
        return out;
    }

    /** The child elements named {@code name} of the child element {@code parent} (or of {@code e}, when null). */
    private static List<Element> children(Element e, String parent, String name) {
        List<Element> out = new ArrayList<>();
        for (Element p : children(e, parent)) {
            out.addAll(children(p, name));
        }
        return out;
    }

    private static List<Element> children(Element e, String name) {
        List<Element> out = new ArrayList<>();
        NodeList nodes = e.getChildNodes();
        for (int i = 0; i < nodes.getLength(); i++) {
            if (nodes.item(i) instanceof Element c && (name == null || c.getTagName().equals(name))) {
                out.add(c);
            }
        }
        return out;
    }

    /**
     * Known differences with maven-plugin-plugin are dropped: executePhase, required*Version, the dependency list
     * (derived from the m2 paths of the classpath, which cannot tell the provided ones) and the descriptions
     * (they come from the javadoc, which is not read; the fixture has none).
     */
    private static Set<String> flatten(Path file) throws Exception {
        Set<String> out = new TreeSet<>();
        Document doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file.toFile());
        flatten(doc.getDocumentElement(), "", out);
        out.removeIf(s -> s.startsWith("/plugin/dependencies") || s.startsWith("/plugin/required")
                || s.contains("/executePhase"));
        return out;
    }

    private static void flatten(Element e, String path, Set<String> out) {
        String p = path + "/" + e.getTagName();
        if (e.getTagName().equals("mojo")) {
            p += "[" + e.getElementsByTagName("goal").item(0).getTextContent() + "]";
        } else if (e.getTagName().equals("parameter") || e.getTagName().equals("requirement")) {
            String key = e.getElementsByTagName("name").getLength() > 0
                    ? e.getElementsByTagName("name").item(0).getTextContent()
                    : e.getElementsByTagName("field-name").item(0).getTextContent();
            p += "[" + key + "]";
        }
        NodeList children = e.getChildNodes();
        boolean leaf = true;
        for (int i = 0; i < children.getLength(); i++) {
            if (children.item(i) instanceof Element c) {
                leaf = false;
                flatten(c, p, out);
            }
        }
        if (leaf) {
            StringBuilder attrs = new StringBuilder();
            NamedNodeMap map = e.getAttributes();
            for (int i = 0; i < map.getLength(); i++) {
                attrs.append(' ').append(map.item(i).getNodeName()).append('=').append(map.item(i).getNodeValue());
            }
            out.add(p + attrs + "=" + e.getTextContent().trim());
        }
    }
}
