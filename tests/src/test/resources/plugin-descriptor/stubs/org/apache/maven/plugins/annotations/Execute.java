package org.apache.maven.plugins.annotations;
@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.CLASS)
public @interface Execute {
    LifecyclePhase phase() default LifecyclePhase.NONE;
    String customPhase() default "";
    String goal() default "";
    String lifecycle() default "";
}
