package org.apache.maven.plugins.annotations;
@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.CLASS)
public @interface Mojo {
    String name();
    LifecyclePhase defaultPhase() default LifecyclePhase.NONE;
    ResolutionScope requiresDependencyResolution() default ResolutionScope.NONE;
    boolean threadSafe() default false;
}
