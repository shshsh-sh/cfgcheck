package cfgcheck;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 在真实 javac 编译的 JVM 字节码 + Tai-e World 上对过程内抽象解释、CHA+Tarjan SCC 过程间摘要与多源注解提取进行端到端验证。
 */
class BytecodeAnalysisIntegrationTest {

    @Test
    void intraproceduralIndyStringBuilderFormatBranchAndLoopWidening(@TempDir Path dir) throws Exception {
        List<KeyRead> reads = TestCompilerHelper.compileAndExtract(dir, Map.of(
                "sample/Consts.java", """
                        package sample;
                        public final class Consts {
                            public static final String ROOT = "db";
                            public static final String COMPUTED;
                            static {
                                COMPUTED = ROOT + ".cluster";
                            }
                        }
                        """,
                "sample/IntraApp.java", """
                        package sample;
                        import org.springframework.core.env.Environment;
                        public class IntraApp {
                            public static void run(Environment env, String region, boolean v2, int n) {
                                // 1) README 核心用例：静态常量 + 动态变量 + 字面量后缀 => db.*.url
                                env.getProperty(Consts.ROOT + "." + region + ".url");

                                // 2) <clinit> 推导出的计算型静态常量 => db.cluster.max-conn
                                env.getProperty(Consts.COMPUTED + ".max-conn");

                                // 3) K-有界析取分支精确保留两个字面量候选
                                String branchKey = v2 ? "pay.v2.endpoint" : "pay.v1.endpoint";
                                env.getProperty(branchKey);

                                // 4) StringBuilder 链式与非链式拼接 => mq.*.topic
                                StringBuilder sb = new StringBuilder("mq.");
                                sb.append(region);
                                sb.append(".topic");
                                env.getProperty(sb.toString());

                                // 5) String.format 字节码 varargs 数组建模（全常量与含动态参数）
                                env.getProperty(String.format("redis.%s.port", "primary"));
                                env.getProperty(String.format("redis.%s.password", region));

                                // 6) 循环累加有限升链自动加宽收敛 => loop.*
                                String loopKey = "loop";
                                for (int i = 0; i < n; i++) {
                                    loopKey = loopKey + ".seg";
                                }
                                env.getProperty(loopKey);

                                // 7) getProperty(String, Class) [无默认] vs getProperty(String, Class, T) [有默认]
                                env.getProperty("server.port", Integer.class);
                                env.getProperty("server.ReadTimeout", Integer.class, 5000);
                            }
                        }
                        """),
                "sample.IntraApp",
                List.of());

        Set<StrVal> patterns = reads.stream().map(KeyRead::pattern).collect(Collectors.toSet());

        assertTrue(patterns.contains(StrVal.pattern("db.", ".url")),
                "PREFIX + region + .url 必须精确推导为 PATTERN(db., .url): " + patterns);
        assertTrue(patterns.contains(StrVal.of("db.cluster.max-conn")));
        assertTrue(patterns.contains(StrVal.of("pay.v1.endpoint")));
        assertTrue(patterns.contains(StrVal.of("pay.v2.endpoint")));
        assertTrue(patterns.contains(StrVal.pattern("mq.", ".topic")));
        assertTrue(patterns.contains(StrVal.of("redis.primary.port")));
        assertTrue(patterns.contains(StrVal.pattern("redis.", ".password")));
        assertTrue(patterns.contains(StrVal.prefix("loop")));

        KeyRead portRead = reads.stream()
                .filter(r -> "server.port".equals(r.key())).findFirst().orElseThrow();
        assertFalse(portRead.hasDefault(), "getProperty(key, Integer.class) 不应被误判为有默认值");

        KeyRead timeoutRead = reads.stream()
                .filter(r -> "server.ReadTimeout".equals(r.key())).findFirst().orElseThrow();
        assertTrue(timeoutRead.hasDefault(), "getProperty(key, Integer.class, 5000) 必须识别为有默认值");
    }

    @Test
    void interproceduralChaPolymorphismReturnSummaryAndRecursiveScc(@TempDir Path dir) throws Exception {
        List<KeyRead> reads = TestCompilerHelper.compileAndExtract(dir, Map.of(
                "sample/InterApp.java", """
                        package sample;
                        import org.springframework.core.env.Environment;
                        public class InterApp {
                            interface ModuleConfig {
                                String get(Environment env, String subKey);
                            }
                            static class BillingConfig implements ModuleConfig {
                                @Override
                                public String get(Environment env, String subKey) {
                                    return env.getProperty("billing." + subKey);
                                }
                            }
                            static class ShippingConfig implements ModuleConfig {
                                @Override
                                public String get(Environment env, String subKey) {
                                    return env.getProperty("shipping." + subKey, "default-carrier");
                                }
                            }

                            static String buildAuthKey(String item) {
                                return "security.jwt." + item;
                            }

                            // 互递归 SCC：验证 Tarjan SCC 不动点收敛且不死循环
                            static String recA(Environment env, String k, int depth) {
                                if (depth <= 0) {
                                    return env.getProperty("rec." + k);
                                }
                                return recB(env, k, depth - 1);
                            }
                            static String recB(Environment env, String k, int depth) {
                                return recA(env, k, depth - 1);
                            }

                            // 自定义白名单 API 包装
                            static class CustomStore {
                                static String fetch(String key) { return null; }
                            }
                            static String wrapCustom(String sub) {
                                return CustomStore.fetch("custom." + sub);
                            }

                            public static void main(String[] args) {
                                Environment env = null;
                                ModuleConfig cfg = args.length > 0 ? new BillingConfig() : new ShippingConfig();
                                cfg.get(env, "currency");

                                env.getRequiredProperty(buildAuthKey("secret"));
                                recB(env, "max-depth", 2);
                                wrapCustom("feature-x");
                            }
                        }
                        """),
                "sample.InterApp",
                List.of("sample.InterApp$CustomStore.fetch"));

        Map<String, KeyRead> byKey = reads.stream()
                .filter(KeyRead::isLiteral)
                .collect(Collectors.toMap(KeyRead::key, r -> r, (a, b) -> a));

        // CHA 多态接口调用同时解析出 BillingConfig 与 ShippingConfig 两个实现类的前缀拼接摘要
        assertTrue(byKey.containsKey("billing.currency"));
        assertFalse(byKey.get("billing.currency").hasDefault());
        assertTrue(byKey.containsKey("shipping.currency"));
        assertTrue(byKey.get("shipping.currency").hasDefault());

        // 返回值摘要内联
        assertTrue(byKey.containsKey("security.jwt.secret"));
        // 互递归 SCC 收敛提取
        assertTrue(byKey.containsKey("rec.max-depth"));
        // 自定义 --api + 包装器摘要
        assertTrue(byKey.containsKey("custom.feature-x"));
        assertEquals(KeyRead.Kind.CUSTOM, byKey.get("custom.feature-x").kind());
    }

    @Test
    void annotationsNestedPojoGenericsConditionalAndBinder(@TempDir Path dir) throws Exception {
        List<KeyRead> reads = TestCompilerHelper.compileAndExtract(dir, Map.of(
                "sample/SpringBeans.java", """
                        package sample;
                        import java.util.List;
                        import java.util.Map;
                        import org.springframework.beans.factory.annotation.Value;
                        import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
                        import org.springframework.boot.context.properties.ConfigurationProperties;
                        import org.springframework.boot.context.properties.EnableConfigurationProperties;
                        import org.springframework.boot.context.properties.bind.Bindable;
                        import org.springframework.boot.context.properties.bind.Binder;
                        import org.springframework.core.env.Environment;

                        @EnableConfigurationProperties({SpringBeans.ClusterProps.class})
                        @ConditionalOnProperty(prefix = "feature.flags", name = {"gray-release", "audit-log"})
                        public class SpringBeans {

                            @Value("http://${gateway.host:localhost}:${gateway.port}/v1")
                            String baseUrl;

                            @Value("${pay.new-timeout:${pay.legacy-timeout:3000}}")
                            int fallbackTimeout;

                            @Value("${tenant.${tenant.active}.quota}")
                            int dynamicQuota;

                            @ConfigurationProperties(prefix = "cluster")
                            public static class ClusterProps {
                                private Pool pool;
                                private List<NodeItem> nodes;
                                private Map<String, RouteSpec> routes;
                                private List<String> allowedIps;
                            }

                            public static class Pool {
                                private int maxSize;
                                private int minIdle;
                            }

                            public static class NodeItem {
                                private String hostName;
                                private int rpcPort;
                            }

                            public static class RouteSpec {
                                private String targetUrl;
                            }

                            public static class ExtraBindProps {
                                private String secretKey;
                            }

                            public static void bindProgrammatically(Environment env) {
                                Binder.get(env).bind("security.oauth", Bindable.of(ExtraBindProps.class));
                            }
                        }
                        """),
                "sample.SpringBeans",
                List.of());

        Set<String> literalKeys = reads.stream()
                .filter(KeyRead::isLiteral)
                .map(KeyRead::key)
                .collect(Collectors.toSet());
        Set<StrVal> allPatterns = reads.stream()
                .map(KeyRead::pattern)
                .collect(Collectors.toSet());

        // 1) @Value 多占位符与嵌套回退拆解
        assertTrue(literalKeys.contains("gateway.host"));
        assertTrue(literalKeys.contains("gateway.port"));
        assertTrue(literalKeys.contains("pay.new-timeout"));
        assertTrue(literalKeys.contains("pay.legacy-timeout"));

        // 2) @Value 动态内嵌占位符既提取出外层模式 tenant.*.quota，也提取出内层键 tenant.active
        assertTrue(literalKeys.contains("tenant.active"));
        assertTrue(allPatterns.contains(StrVal.pattern("tenant.", ".quota")));

        // 3) @ConfigurationProperties 嵌套 POJO + List<NodeItem> + Map<String, RouteSpec> + List<String>
        assertTrue(literalKeys.contains("cluster.pool.max-size"));
        assertTrue(literalKeys.contains("cluster.pool.min-idle"));
        assertTrue(literalKeys.contains("cluster.nodes[*].host-name"));
        assertTrue(literalKeys.contains("cluster.nodes[*].rpc-port"));
        assertTrue(literalKeys.contains("cluster.allowed-ips"));
        assertTrue(allPatterns.contains(StrVal.pattern("cluster.routes.", ".target-url")));

        // 4) @ConditionalOnProperty
        assertTrue(literalKeys.contains("feature.flags.gray-release"));
        assertTrue(literalKeys.contains("feature.flags.audit-log"));

        // 5) Binder.get(env).bind("security.oauth", Bindable.of(ExtraBindProps.class))
        assertTrue(literalKeys.contains("security.oauth.secret-key"));
    }
}
