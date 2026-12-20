package org.springframework.boot.autoconfigure.condition;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

@Retention(RetentionPolicy.RUNTIME)
public @interface ConditionalOnProperty {
    String prefix() default "";
    String[] value() default {};
    String[] name() default {};
    String havingValue() default "";
    boolean matchIfMissing() default false;
}
