package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.runtime.MavenPluginDescriptorGenerator;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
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
}
