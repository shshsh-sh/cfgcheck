package org.springframework.boot.context.properties.bind;

import org.springframework.core.env.Environment;

public final class Binder {
    public static Binder get(Environment environment) {
        return new Binder();
    }

    public <T> BindResult<T> bind(String name, Bindable<T> target) {
        return new BindResult<>();
    }

    public <T> T bindOrCreate(String name, Class<T> target) {
        return null;
    }

    public static final class BindResult<T> {
        public T get() {
            return null;
        }
    }
}
