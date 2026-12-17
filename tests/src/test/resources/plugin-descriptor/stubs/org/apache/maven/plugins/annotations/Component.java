package org.apache.maven.plugins.annotations;
@java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.CLASS)
public @interface Component {
    Class<?> role() default Object.class;
    String hint() default "";
}
