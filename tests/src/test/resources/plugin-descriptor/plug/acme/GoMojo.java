package acme;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.*;
@Mojo(name = "go", defaultPhase = LifecyclePhase.PROCESS_CLASSES, requiresDependencyResolution = ResolutionScope.COMPILE_PLUS_RUNTIME, threadSafe = true)
@Execute(phase = LifecyclePhase.COMPILE)
public class GoMojo extends InsideBase {
    @Parameter(defaultValue = "false", property = "fx.skip", alias = "fx.old-skip")
    boolean skip;
    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    org.apache.maven.project.MavenProject project;
    @Parameter(name = "renamed", property = "fx.renamed")
    java.util.List<String> things;
    @Deprecated
    @Parameter(property = "fx.old")
    String old;
    @Parameter(property = "fx.grid")
    int[][] grid;
    @Component(role = org.apache.maven.project.MavenProjectHelper.class, hint = "default")
    org.apache.maven.project.MavenProjectHelper helper2;
    public void execute() throws MojoExecutionException {}
}
