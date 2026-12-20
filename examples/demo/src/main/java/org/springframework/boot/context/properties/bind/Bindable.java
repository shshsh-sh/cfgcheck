package org.springframework.boot.context.properties.bind;

public final class Bindable<T> {
    public static <T> Bindable<T> of(Class<T> type) {
        return new Bindable<>();
    }
}
