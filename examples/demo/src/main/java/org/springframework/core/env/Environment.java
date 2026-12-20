package org.springframework.core.env;

/** 示例替身。 */
public interface Environment {
    String getProperty(String key);
    String getProperty(String key, String defaultValue);
    String getRequiredProperty(String key);
}
