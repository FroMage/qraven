package acme;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.*;
// the field "inside" of InsideBase is hidden by a parameter of the same field name and another property
@Deprecated
@Mojo(name = "beta", defaultPhase = LifecyclePhase.COMPILE)
public class BetaMojo extends InsideBase {
    @Parameter(name = "other", property = "fx.beta.inside", defaultValue = "x")
    java.io.File inside;
    // neither a property nor a default value: no configuration element
    @Parameter
    java.util.Map<String, String> bare;
    public void execute() throws MojoExecutionException {}
}
