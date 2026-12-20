package cfgcheck;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cfgcheck.eval.DynamicOracle;
import cfgcheck.eval.RegexBaseline;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 动态 Oracle 对照验证与朴素正则基线（RegexBaseline）定量消融评测。
 */
class EvaluationBenchmarkTest {

    @Test
    void dynamicOracleRecallIs100PercentAndOutperformsRegexBaseline(@TempDir Path dir) throws Exception {
        Map<String, String> benchmarkSources = Map.of(
                "bench/OrderProps.java", """
                        package bench;
                        import org.springframework.boot.context.properties.ConfigurationProperties;
                        @ConfigurationProperties(prefix = "order")
                        public class OrderProps {
                            private int batchSize;
                            private RetryPolicy retry;
                            public static class RetryPolicy {
                                private int maxAttempts;
                                private long backoffMs;
                            }
                        }
                        """,
                "bench/OrderService.java", """
                        package bench;
                        import org.springframework.beans.factory.annotation.Value;
                        import org.springframework.core.env.Environment;
                        public class OrderService {
                            public static final String NS = "order.gateway";

                            @Value("${order.currency:CNY}")
                            String currency;

                            @Value("${order.missing-secret}")
                            String missingSecret;

                            interface GatewayClient {
                                String endpoint(Environment env, String channel);
                            }
                            static class HttpGatewayClient implements GatewayClient {
                                @Override
                                public String endpoint(Environment env, String channel) {
                                    return env.getProperty(NS + "." + channel + ".url");
                                }
                            }

                            public static void executeWorkload(Environment env, String tenant) {
                                GatewayClient client = new HttpGatewayClient();
                                client.endpoint(env, "alipay");
                                env.getProperty(String.format("tenant.%s.limit", tenant));
                                StringBuilder sb = new StringBuilder("order.");
                                sb.append("notify").append(".enabled");
                                env.getProperty(sb.toString(), "true");
                            }
                        }
                        """);

        Path classesDir = TestCompilerHelper.compileWithSpringStubs(dir, benchmarkSources);
        Path srcDir = dir.resolve("src/bench");
        Path configDir = dir.resolve("config");
        Files.createDirectories(configDir);
        Files.writeString(configDir.resolve("application.yml"), """
                order:
                  batch-size: 50
                  currency: CNY
                  notify:
                    enabled: true
                  retry:
                    max-attempts: 3
                    backoff-ms: 200
                  gateway:
                    alipay:
                      url: https://openapi.alipay.com
                tenant:
                  acme:
                    limit: 1000
                obsolete:
                  unused-switch: false
                """);

        // 1) 运行 cfgcheck 字节码静态分析
        Path worldOut = dir.resolve("taie-out");
        Files.createDirectories(worldOut);
        Main.buildTaiEWorld(List.of(classesDir.toString()), "bench.OrderService", worldOut);
        List<KeyRead> staticReads = new KeyExtractor(List.of()).extract();
        ConfigLoader.Loaded loadedConfig = ConfigLoader.load(List.of(configDir), List.of(), List.of());

        // 2) 在隔离类加载器中真实运行基准程序并通过 DynamicOracle 拦截全部运行时配置访问 K_dyn
        DynamicOracle oracle = new DynamicOracle(loadedConfig.byProfile().get("default"));
        runBenchmarkDynamically(classesDir, oracle);

        DynamicOracle.Metrics cfgMetrics = oracle.evaluate(staticReads);
        assertEquals(1.0, cfgMetrics.recall(), 1e-9,
                "cfgcheck 对真实动态运行键 K_dyn 必须达到 100% 召回率，遗漏集=" + cfgMetrics.missedDynamic());
        assertTrue(cfgMetrics.missedDynamic().isEmpty());

        // 3) 对比朴素正则基线 RegexBaseline
        List<KeyRead> regexReads = RegexBaseline.scanDirectory(srcDir);
        DynamicOracle.Metrics regexMetrics = oracle.evaluate(regexReads);

        // 正则基线只能抓到 2 个 @Value 字面量，漏掉 @ConfigurationProperties、CHA 包装器、StringBuilder 与 String.format
        assertTrue(cfgMetrics.recall() > regexMetrics.recall(),
                "cfgcheck 召回率 (" + cfgMetrics.recall() + ") 必须显著高于正则基线 (" + regexMetrics.recall() + ")");
        assertTrue(regexMetrics.recall() < 0.35, "正则基线在复杂工程惯用法下召回率应低于 35%");

        // 4) 比较死键误报数：真实死键只有 obsolete.unused-switch 1 个
        List<Checker.Finding> cfgDead = Checker.check(staticReads, loadedConfig).stream()
                .filter(f -> f.category().equals(Checker.DEAD)).toList();
        List<Checker.Finding> regexDead = Checker.check(regexReads, loadedConfig).stream()
                .filter(f -> f.category().equals(Checker.DEAD)).toList();

        assertEquals(1, cfgDead.size(), "cfgcheck 必须零误报地精确识别唯一真实死键: " + cfgDead);
        assertEquals("obsolete.unused-switch", cfgDead.get(0).key());
        assertTrue(regexDead.size() >= 7,
                "正则基线会将 @ConfigurationProperties 与动态拼接覆盖的有效配置大量误报为死键: " + regexDead.size());
    }

    private static void runBenchmarkDynamically(Path classesDir, DynamicOracle oracle)
            throws IOException, ReflectiveOperationException {
        try (URLClassLoader loader = new URLClassLoader(
                new URL[]{classesDir.toUri().toURL()},
                ClassLoader.getPlatformClassLoader())) {
            Class<?> envClass = loader.loadClass("org.springframework.core.env.Environment");
            Class<?> propsClass = loader.loadClass("bench.OrderProps");
            Class<?> serviceClass = loader.loadClass("bench.OrderService");

            oracle.simulateSpringBinding(propsClass, serviceClass);
            Object envProxy = oracle.createEnvironmentProxy(envClass);
            serviceClass.getMethod("executeWorkload", envClass, String.class)
                    .invoke(null, envProxy, "acme");
        }
    }
}
