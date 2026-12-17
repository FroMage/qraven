package base;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugins.annotations.Parameter;
public abstract class OutsideBase extends AbstractMojo {
    @Parameter(property = "fx.outside", defaultValue = "yes", alias = "fx.out-alias")
    protected String outside;
    @Parameter(required = true)
    protected String outsideRequired;
    @Parameter(property = "fx.names")
    protected String[] names;
}
