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
        compile(17, src, out, classpath);
    }

    /** Compiled for a fixed release, so that the class file version does not depend on the JDK running the test. */
    private static void compile(int release, Path src, Path out, String... classpath) throws IOException {
        Files.createDirectories(out);
        List<String> args = new ArrayList<>(List.of("-d", out.toString(), "-proc:none", "--release",
                String.valueOf(release), "-cp",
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

        MavenPluginDescriptorGenerator.generate(classes, "acme", "acme-maven-plugin", "1.0", null, null, null,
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
        // in the layout of a local repository, as the jars of the classpath are
        Path baseJar = tmp.resolve("repository/acme/fx-base/1.0/fx-base-1.0.jar");
        Files.createDirectories(baseJar.getParent());
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(baseJar))) {
            jar.putNextEntry(new JarEntry("base/OutsideBase.class"));
            Files.copy(baseOut.resolve("base/OutsideBase.class"), (OutputStream) jar);
            jar.closeEntry();
        }
        Path classes = tmp.resolve("classes");
        compile(res.resolve("plug"), classes, stubsOut.toString(), baseJar.toString());

        // the provided maven-plugin-api of the project, where maven-plugin-plugin takes the required Maven version
        String api = tmp.resolve("repository/org/apache/maven/maven-plugin-api/3.9.6/maven-plugin-api-3.9.6.jar").toString();
        MavenPluginDescriptorGenerator.generate(classes, "acme", "fx-maven-plugin", "1.0", null, null, null,
                List.of(stubsOut.toString(), api, baseJar.toString()));

        Set<String> expected = flatten(res.resolve("expected-plugin.xml"));
        Set<String> actual = flatten(classes.resolve("META-INF/maven/plugin.xml"));
        assertThat(actual).isEqualTo(expected);
        // the order of the mojos, of their parameters, configuration and requirements is the one of the plugin
        assertThat(order(classes.resolve("META-INF/maven/plugin.xml"))).isEqualTo(order(res.resolve("expected-plugin.xml")));
    }

    /** requiredJavaVersion is the one of the classes of the plugin, requiredMavenVersion the prerequisite or the API. */
    @Test
    void requiredVersions(@TempDir Path tmp) throws Exception {
        Path res = Path.of(getClass().getResource("/plugin-descriptor").toURI());
        Path stubsOut = tmp.resolve("stubs-out");
        compile(res.resolve("stubs"), stubsOut);
        write(tmp.resolve("src/acme/M.java"), """
                package acme;
                @org.apache.maven.plugins.annotations.Mojo(name = "m")
                public class M extends org.apache.maven.plugin.AbstractMojo { public void execute() {} }
                """);
        String api = tmp.resolve("repository/org/apache/maven/maven-plugin-api/3.8.8/maven-plugin-api-3.8.8.jar").toString();
        String api4 = tmp.resolve("repository/org/apache/maven/maven-api-core/4.0.0-rc-3/maven-api-core-4.0.0-rc-3.jar").toString();
        String other = tmp.resolve("repository/org/acme/maven-plugin-api/9/maven-plugin-api-9.jar").toString();

        for (int[] release : new int[][] { { 8 }, { 11 }, { 17 } }) {
            Path classes = tmp.resolve("classes" + release[0]);
            compile(release[0], tmp.resolve("src"), classes, stubsOut.toString());
            MavenPluginDescriptorGenerator.generate(classes, "acme", "acme-maven-plugin", "1.0", null, null, null,
                    List.of(stubsOut.toString(), other, api));
            String xml = Files.readString(classes.resolve("META-INF/maven/plugin.xml"));
            assertThat(xml).contains("<requiredJavaVersion>" + (release[0] == 8 ? "1.8" : String.valueOf(release[0]))
                    + "</requiredJavaVersion>\n  <requiredMavenVersion>3.8.8</requiredMavenVersion>");
        }

        Path classes = tmp.resolve("classes17");
        MavenPluginDescriptorGenerator.generate(classes, "acme", "acme-maven-plugin", "1.0", null, null, "3.6.3",
                List.of(api));
        assertThat(Files.readString(classes.resolve("META-INF/maven/plugin.xml")))
                .contains("<requiredMavenVersion>3.6.3</requiredMavenVersion>");
        MavenPluginDescriptorGenerator.generate(classes, "acme", "acme-maven-plugin", "1.0", null, null, null,
                List.of(other, api4));
        assertThat(Files.readString(classes.resolve("META-INF/maven/plugin.xml")))
                .contains("<requiredMavenVersion>4.0.0-rc-3</requiredMavenVersion>");
        MavenPluginDescriptorGenerator.generate(classes, "acme", "acme-maven-plugin", "1.0", null, null, null,
                List.of(other));
        assertThat(Files.readString(classes.resolve("META-INF/maven/plugin.xml"))).doesNotContain("requiredMavenVersion");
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
     * Differences with maven-plugin-plugin that are dropped: the provided dependencies, which are not in its
     * dependencies and cannot be told from the classpath.
     */
    private static Set<String> flatten(Path file) throws Exception {
        Set<String> out = new TreeSet<>();
        Document doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file.toFile());
        flatten(doc.getDocumentElement(), "", out);
        // the provided dependencies are not in the dependencies of maven-plugin-plugin, and the classpath does not
        // tell which ones they are
        out.removeIf(s -> s.startsWith("/plugin/dependencies/dependency[maven-plugin-api]"));
        return out;
    }

    private static void flatten(Element e, String path, Set<String> out) {
        String p = path + "/" + e.getTagName();
        if (e.getTagName().equals("mojo")) {
            p += "[" + e.getElementsByTagName("goal").item(0).getTextContent() + "]";
        } else if (e.getTagName().equals("dependency")) {
            p += "[" + e.getElementsByTagName("artifactId").item(0).getTextContent() + "]";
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
