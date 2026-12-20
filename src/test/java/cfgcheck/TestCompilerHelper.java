package cfgcheck;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

/**
 * 测试用内存/临时目录字节码编译与 Tai-e World 构建辅助器。
 * 自动注入轻量级 Spring 核心注解与 API 桩，保证在无外部网络条件下对真实字节码运行完整静态分析。
 */
final class TestCompilerHelper {

    private TestCompilerHelper() {
    }

    static Path compileWithSpringStubs(Path workDir, Map<String, String> javaSources) throws Exception {
        Path srcDir = workDir.resolve("src");
        Path classesDir = workDir.resolve("classes");
        Files.createDirectories(srcDir);
        Files.createDirectories(classesDir);

        writeSpringStubs(srcDir);
        List<String> files = new ArrayList<>();
        try (var stream = Files.walk(srcDir)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".java"))
                    .forEach(p -> files.add(p.toString()));
        }

        for (Map.Entry<String, String> entry : javaSources.entrySet()) {
            Path target = srcDir.resolve(entry.getKey());
            Files.createDirectories(target.getParent());
            Files.writeString(target, entry.getValue(), StandardCharsets.UTF_8);
            files.add(target.toString());
        }

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        List<String> args = new ArrayList<>();
        args.add("-g");
        args.add("-encoding");
        args.add("UTF-8");
        args.add("-d");
        args.add(classesDir.toString());
        args.addAll(files);

        int code = compiler.run(null, null, null, args.toArray(new String[0]));
        assertTrue(code == 0, "测试源码 javac 编译必须成功");
        return classesDir;
    }

    static List<KeyRead> compileAndExtract(Path workDir,
                                           Map<String, String> javaSources,
                                           String mainClass,
                                           List<String> customApis) throws Exception {
        Path classesDir = compileWithSpringStubs(workDir, javaSources);
        Path worldOut = workDir.resolve("taie-out");
        Files.createDirectories(worldOut);
        Main.buildTaiEWorld(List.of(classesDir.toString()), mainClass, worldOut);
        return new KeyExtractor(customApis).extract();
    }

    private static void writeSpringStubs(Path srcDir) throws IOException {
        write(srcDir, "org/springframework/beans/factory/annotation/Value.java", """
                package org.springframework.beans.factory.annotation;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.RUNTIME)
                public @interface Value { String value(); }
                """);
        write(srcDir, "org/springframework/boot/context/properties/ConfigurationProperties.java", """
                package org.springframework.boot.context.properties;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.RUNTIME)
                public @interface ConfigurationProperties {
                    String value() default "";
                    String prefix() default "";
                }
                """);
        write(srcDir, "org/springframework/boot/context/properties/EnableConfigurationProperties.java", """
                package org.springframework.boot.context.properties;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.RUNTIME)
                public @interface EnableConfigurationProperties { Class<?>[] value() default {}; }
                """);
        write(srcDir, "org/springframework/boot/autoconfigure/condition/ConditionalOnProperty.java", """
                package org.springframework.boot.autoconfigure.condition;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.RUNTIME)
                public @interface ConditionalOnProperty {
                    String prefix() default "";
                    String[] value() default {};
                    String[] name() default {};
                    boolean matchIfMissing() default false;
                }
                """);
        write(srcDir, "org/springframework/core/env/Environment.java", """
                package org.springframework.core.env;
                public interface Environment {
                    String getProperty(String key);
                    String getProperty(String key, String defaultValue);
                    <T> T getProperty(String key, Class<T> targetType);
                    <T> T getProperty(String key, Class<T> targetType, T defaultValue);
                    String getRequiredProperty(String key);
                    boolean containsProperty(String key);
                }
                """);
        write(srcDir, "org/springframework/boot/context/properties/bind/Bindable.java", """
                package org.springframework.boot.context.properties.bind;
                public final class Bindable<T> {
                    public static <T> Bindable<T> of(Class<T> type) { return new Bindable<>(); }
                }
                """);
        write(srcDir, "org/springframework/boot/context/properties/bind/Binder.java", """
                package org.springframework.boot.context.properties.bind;
                import org.springframework.core.env.Environment;
                public final class Binder {
                    public static Binder get(Environment env) { return new Binder(); }
                    public <T> Object bind(String name, Bindable<T> target) { return null; }
                    public <T> T bindOrCreate(String name, Class<T> target) { return null; }
                }
                """);
    }

    private static void write(Path root, String rel, String content) throws IOException {
        Path p = root.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content, StandardCharsets.UTF_8);
    }
}
