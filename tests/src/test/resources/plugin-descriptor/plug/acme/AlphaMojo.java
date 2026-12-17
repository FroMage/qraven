package acme;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.*;
// no parameter at all, and a goal that sorts before "go" only when the case is ignored
@Mojo(name = "Alpha")
@Execute(customPhase = "fx-custom", goal = "go", lifecycle = "fxlife")
public class AlphaMojo extends org.apache.maven.plugin.AbstractMojo {
    public void execute() throws MojoExecutionException {}
}
