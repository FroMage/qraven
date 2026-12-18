package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.BuildFileGenerator;
import io.github.fromage.qraven.hardcoded.DependencyResolver;
import io.github.fromage.qraven.hardcoded.ModuleInfo;
import io.github.fromage.qraven.hardcoded.PomParser;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarFile;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** An incremental build must not keep the classes of sources that were deleted since the last build. */
class DeletedSourceBuildTest {

    static final Path PROJECTS = Path.of(System.getProperty("user.dir")).getParent().resolve("test-projects");

    private static Path copyFixture(Path into, String name) throws IOException {
        Path fixture = PROJECTS.resolve(name);
        Path project = into.resolve(name);
        try (Stream<Path> paths = Files.walk(fixture)) {
            for (Path source : paths.filter(p -> !p.toString().contains("/target")).toList()) {
                Path target = project.resolve(fixture.relativize(source).toString());
                if (Files.isDirectory(source)) {
                    Files.createDirectories(target);
                } else {
                    Files.copy(source, target);
                }
            }
        }
        return project;
    }

    private static String run(Path buildJar, Path project, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(ProcessHandle.current().info().command().orElse("java"), TestEnv.HOME_ARG,
                "-jar", buildJar.toString(), "-Dno-progress"));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(project.toFile());
        pb.redirectErrorStream(true);
        Process process = pb.start();
        String output;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            output = reader.lines().collect(Collectors.joining("\n"));
        }
        assertThat(process.waitFor()).as(output).isEqualTo(0);
        return output;
    }

    @Test
    void deletedSourceLeavesNoClassBehind(@TempDir Path tmp) throws Exception {
        Path project = copyFixture(tmp, "simple-jar");
        Path extra = project.resolve("src/main/java/com/test/Extra.java");
        Files.writeString(extra, "package com.test;\npublic class Extra {}\n");

        DependencyResolver resolver = new DependencyResolver();
        List<ModuleInfo> modules = new PomParser(project, resolver).parseProject();
        Path outputDir = tmp.resolve("out");
        BuildFileGenerator generator = new BuildFileGenerator(project, outputDir, 1, resolver);
        generator.generate(modules);
        generator.compileAndPackage();
        Path buildJar = outputDir.resolve("build.jar");

        run(buildJar, project);
        Path extraClass = project.resolve("target/classes/com/test/Extra.class");
        assertThat(extraClass).exists();

        Files.delete(extra);
        // make sure the change is seen whatever the timestamp granularity
        Files.setLastModifiedTime(project.resolve("src/main/java/com/test"),
                FileTime.fromMillis(System.currentTimeMillis() + 5000));
        run(buildJar, project, "-i");

        assertThat(extraClass).doesNotExist();
        try (JarFile jar = new JarFile(project.resolve("target/simple-jar-1.0.0.jar").toFile())) {
            assertThat(jar.getEntry("com/test/Extra.class")).isNull();
            assertThat(jar.getEntry("com/test/Hello.class")).isNotNull();
        }
    }

    @Test
    void deletedGrammarLeavesNoGeneratedSourceOrClassBehind(@TempDir Path tmp) throws Exception {
        Path project = copyFixture(tmp, "antlr-project");
        Path grammar = project.resolve("src/main/antlr4/com/test/Other.g4");
        Files.writeString(grammar, "grammar Other;\nr : 'a' ;\n");
        // the fixture is only parsed by other tests: the generated parsers need the runtime to compile
        Path pom = project.resolve("pom.xml");
        Files.writeString(pom, Files.readString(pom).replace("    <build>",
                "    <dependencies><dependency><groupId>org.antlr</groupId><artifactId>antlr4-runtime</artifactId>"
                        + "<version>4.13.1</version></dependency></dependencies>\n    <build>"));

        DependencyResolver resolver = new DependencyResolver();
        List<ModuleInfo> modules = new PomParser(project, resolver).parseProject();
        Path outputDir = tmp.resolve("out");
        BuildFileGenerator generator = new BuildFileGenerator(project, outputDir, 1, resolver);
        generator.generate(modules);
        generator.compileAndPackage();
        Path buildJar = outputDir.resolve("build.jar");

        run(buildJar, project);
        Path generated = project.resolve("target/generated-sources/antlr4/com/test/OtherParser.java");
        Path compiled = project.resolve("target/classes/com/test/OtherParser.class");
        assertThat(generated).exists();
        assertThat(compiled).exists();

        Files.delete(grammar);
        Files.setLastModifiedTime(grammar.getParent(), FileTime.fromMillis(System.currentTimeMillis() + 5000));
        String output = run(buildJar, project, "-i");

        assertThat(output).as("rebuilt").doesNotContain("0 to rebuild");
        assertThat(generated).doesNotExist();
        assertThat(compiled).doesNotExist();
        assertThat(project.resolve("target/classes/com/test/CalcParser.class")).exists();
    }

    @Test
    void deletedSourceLeavesNoAnnotationProcessorOutputBehind(@TempDir Path tmp) throws Exception {
        Path project = copyFixture(tmp, "with-annotation-processor");
        // a processor that generates a class for each annotated one
        Files.writeString(project.resolve("processor/src/main/java/com/test/processor/MyProcessor.java"), """
                package com.test.processor;

                import java.io.Writer;
                import java.util.Set;
                import javax.annotation.processing.AbstractProcessor;
                import javax.annotation.processing.RoundEnvironment;
                import javax.annotation.processing.SupportedAnnotationTypes;
                import javax.annotation.processing.SupportedSourceVersion;
                import javax.lang.model.SourceVersion;
                import javax.lang.model.element.Element;
                import javax.lang.model.element.TypeElement;

                @SupportedAnnotationTypes("com.test.processor.Generate")
                @SupportedSourceVersion(SourceVersion.RELEASE_17)
                public class MyProcessor extends AbstractProcessor {
                    @Override
                    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
                        for (Element e : roundEnv.getElementsAnnotatedWith(Generate.class)) {
                            String name = e.getSimpleName() + "Generated";
                            try (Writer w = processingEnv.getFiler().createSourceFile("com.test." + name).openWriter()) {
                                w.write("package com.test; public class " + name + " {}");
                            } catch (java.io.IOException ex) {
                                throw new RuntimeException(ex);
                            }
                        }
                        return false;
                    }
                }
                """);
        Path annotated = project.resolve("app/src/main/java/com/test/Another.java");
        Files.writeString(annotated, "package com.test;\n@com.test.processor.Generate\npublic class Another {}\n");

        DependencyResolver resolver = new DependencyResolver();
        List<ModuleInfo> modules = new PomParser(project, resolver).parseProject();
        Path outputDir = tmp.resolve("out");
        BuildFileGenerator generator = new BuildFileGenerator(project, outputDir, 1, resolver);
        generator.generate(modules);
        generator.compileAndPackage();
        Path buildJar = outputDir.resolve("build.jar");

        run(buildJar, project);
        // like Maven: the generated source is under generated-sources/annotations, not next to the classes
        assertThat(project.resolve("app/target/generated-sources/annotations/com/test/AnotherGenerated.java")).exists();
        assertThat(project.resolve("app/target/classes/com/test/AnotherGenerated.class")).exists();
        assertThat(project.resolve("app/target/classes/com/test/AnotherGenerated.java")).doesNotExist();

        Files.delete(annotated);
        Files.setLastModifiedTime(annotated.getParent(), FileTime.fromMillis(System.currentTimeMillis() + 5000));
        run(buildJar, project, "-i");

        try (Stream<Path> files = Files.walk(project.resolve("app/target"))) {
            assertThat(files.filter(f -> f.getFileName().toString().startsWith("AnotherGenerated"))
                    .map(f -> project.relativize(f).toString()).toList()).isEmpty();
        }
    }
}
