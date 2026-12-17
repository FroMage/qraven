package acme;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.*;
// the @Execute is on a superclass that is in a jar
@Mojo(name = "gamma")
public class GammaMojo extends base.OutsideBase {
    public void execute() throws MojoExecutionException {}
}
