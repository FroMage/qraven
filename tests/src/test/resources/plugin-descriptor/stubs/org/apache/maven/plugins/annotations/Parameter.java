package org.apache.maven.plugins.annotations;
@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.CLASS)
public @interface Parameter {
    String name() default "";
    String alias() default "";
    String property() default "";
    String defaultValue() default "";
    boolean required() default false;
    boolean readonly() default false;
}
