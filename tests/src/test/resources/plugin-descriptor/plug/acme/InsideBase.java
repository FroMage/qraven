package acme;
import org.apache.maven.plugins.annotations.*;
public abstract class InsideBase extends base.OutsideBase {
    @Parameter(property = "fx.inside", defaultValue = "${project.build.directory}")
    protected java.io.File inside;
    @Component
    protected org.apache.maven.project.MavenProjectHelper helper;
}
