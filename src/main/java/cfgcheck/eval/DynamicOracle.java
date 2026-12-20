package cfgcheck.eval;

import cfgcheck.Checker;
import cfgcheck.KeyRead;
import cfgcheck.RelaxedNames;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 动态属性访问拦截 Oracle：
 *
 * <p>通过 JDK 动态代理包装 {@code Environment}（或任意属性读取接口）并结合反射模拟 Spring 容器启动期的
 * {@code @Value} 与 {@code @ConfigurationProperties} 绑定过程，精确记录应用在真实运行期间发生的所有配置键查询
 * {@code K_dyn}，用于计算静态分析结果 {@code K_code} 的召回率（Recall）与精确率（Precision）。
 */
public final class DynamicOracle {

    /**
     * 静态分析相对于动态真实访问集 {@code K_dyn} 的定量评估指标。
     *
     * @param dynamicKeys      动态运行期间真实触发的规范化配置键集合 K_dyn
     * @param coveredDynamic   K_dyn 中被静态分析 K_code（字面量或抽象模式）成功覆盖的键集合
     * @param missedDynamic    K_dyn 中被静态分析遗漏的键集合（False Negatives）
     * @param staticLiterals   静态分析提取出的全部规范化字面量键集合
     * @param recall           动态键召回率 = |coveredDynamic| / |dynamicKeys|
     * @param literalPrecision 静态字面量精确率（相对于已执行路径 K_dyn）
     */
    public record Metrics(
            Set<String> dynamicKeys,
            Set<String> coveredDynamic,
            Set<String> missedDynamic,
            Set<String> staticLiterals,
            double recall,
            double literalPrecision) {
    }

    private final Map<String, String> backingProps = new LinkedHashMap<>();
    private final Set<String> recordedRawKeys = new LinkedHashSet<>();

    public DynamicOracle(Map<String, String> properties) {
        if (properties != null) {
            properties.forEach((k, v) -> backingProps.put(RelaxedNames.canonical(k), v));
        }
    }

    /** 手工或由插桩钩子记录一次动态属性读取。 */
    public String getProperty(String key) {
        return getProperty(key, null);
    }

    public String getProperty(String key, String defaultValue) {
        if (key != null) {
            recordedRawKeys.add(key);
            String val = backingProps.get(RelaxedNames.canonical(key));
            return val != null ? val : defaultValue;
        }
        return defaultValue;
    }

    /**
     * 为任意 {@code Environment} 接口（如 {@code org.springframework.core.env.Environment}）生成动态拦截代理。
     */
    public <T> T createEnvironmentProxy(Class<T> envInterface) {
        InvocationHandler handler = (Object proxy, Method method, Object[] args) -> {
            String mName = method.getName();
            if ((mName.equals("getProperty") || mName.equals("getRequiredProperty")
                    || mName.equals("containsProperty")) && args != null && args.length >= 1
                    && args[0] instanceof String key) {
                String def = (args.length >= 2 && args[1] instanceof String s) ? s : null;
                String val = getProperty(key, def);
                if (mName.equals("containsProperty")) {
                    return backingProps.containsKey(RelaxedNames.canonical(key));
                }
                if (mName.equals("getRequiredProperty") && val == null) {
                    return "";
                }
                if (method.getReturnType() == String.class) {
                    return val;
                }
            }
            return defaultReturnValue(method.getReturnType());
        };
        return envInterface.cast(Proxy.newProxyInstance(
                envInterface.getClassLoader(), new Class<?>[]{envInterface}, handler));
    }

    /**
     * 模拟 Spring 容器启动时对 Bean 类上 {@code @Value} 与 {@code @ConfigurationProperties} 的属性绑定读取。
     */
    public void simulateSpringBinding(Class<?>... componentClasses) {
        for (Class<?> clazz : componentClasses) {
            simulateClassPropsBinding(clazz);
            for (Field field : clazz.getDeclaredFields()) {
                for (var ann : field.getAnnotations()) {
                    if (ann.annotationType().getSimpleName().equals("Value")) {
                        String expr = invokeStringAttr(ann, "value");
                        recordValueExpr(expr);
                    }
                }
            }
        }
    }

    private void simulateClassPropsBinding(Class<?> clazz) {
        for (var ann : clazz.getAnnotations()) {
            if (ann.annotationType().getSimpleName().equals("ConfigurationProperties")) {
                String prefix = invokeStringAttr(ann, "prefix");
                if (prefix == null || prefix.isEmpty()) {
                    prefix = invokeStringAttr(ann, "value");
                }
                bindPojoFields(clazz, prefix == null ? "" : prefix, 0);
            }
        }
    }

    private void bindPojoFields(Class<?> clazz, String prefix, int depth) {
        if (clazz == null || depth > 4) {
            return;
        }
        for (Field f : clazz.getDeclaredFields()) {
            if (java.lang.reflect.Modifier.isStatic(f.getModifiers()) || f.isSynthetic()) {
                continue;
            }
            String key = prefix.isEmpty()
                    ? RelaxedNames.toKebab(f.getName())
                    : prefix + "." + RelaxedNames.toKebab(f.getName());
            Class<?> ft = f.getType();
            if (ft.isPrimitive() || ft.getName().startsWith("java.")) {
                getProperty(key);
            } else {
                bindPojoFields(ft, key, depth + 1);
            }
        }
    }

    private void recordValueExpr(String expr) {
        if (expr == null) {
            return;
        }
        int idx = 0;
        while ((idx = expr.indexOf("${", idx)) >= 0) {
            int end = expr.indexOf('}', idx + 2);
            if (end < 0) {
                break;
            }
            String body = expr.substring(idx + 2, end);
            if (!body.contains("${")) {
                int colon = body.indexOf(':');
                String key = (colon >= 0 ? body.substring(0, colon) : body).trim();
                if (!key.isEmpty()) {
                    getProperty(key);
                }
            }
            idx = end + 1;
        }
    }

    private static String invokeStringAttr(Object ann, String method) {
        try {
            Object v = ann.getClass().getMethod(method).invoke(ann);
            return v instanceof String s ? s : null;
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private static Object defaultReturnValue(Class<?> rt) {
        if (!rt.isPrimitive() || rt == void.class) {
            return null;
        }
        if (rt == boolean.class) {
            return false;
        }
        if (rt == int.class) {
            return 0;
        }
        if (rt == long.class) {
            return 0L;
        }
        if (rt == double.class) {
            return 0.0d;
        }
        return 0;
    }

    public Set<String> recordedRawKeys() {
        return Collections.unmodifiableSet(recordedRawKeys);
    }

    public Set<String> recordedCanonicalKeys() {
        Set<String> out = new LinkedHashSet<>();
        recordedRawKeys.forEach(k -> out.add(RelaxedNames.canonical(k)));
        return out;
    }

    /** 将动态真实记录集 {@code K_dyn} 与静态分析结果 {@code staticReads} 对照，计算召回率与精确率。 */
    public Metrics evaluate(List<KeyRead> staticReads) {
        Set<String> dynCanon = recordedCanonicalKeys();
        Set<String> covered = new LinkedHashSet<>();
        Set<String> missed = new LinkedHashSet<>();

        List<KeyRead> contract = staticReads.stream().filter(KeyRead::isSpringContract).toList();
        for (String dk : dynCanon) {
            boolean hit = contract.stream().anyMatch(r -> Checker.covers(r, dk));
            if (hit) {
                covered.add(dk);
            } else {
                missed.add(dk);
            }
        }

        Set<String> staticLiterals = new LinkedHashSet<>();
        for (KeyRead r : contract) {
            if (r.isLiteral() && r.kind() != KeyRead.Kind.UNKNOWN) {
                staticLiterals.add(RelaxedNames.canonical(r.key()));
            }
        }
        long truePosLiterals = staticLiterals.stream().filter(dynCanon::contains).count();
        double recall = dynCanon.isEmpty() ? 1.0 : (double) covered.size() / dynCanon.size();
        double precision = staticLiterals.isEmpty() ? 1.0 : (double) truePosLiterals / staticLiterals.size();

        return new Metrics(dynCanon, covered, missed, staticLiterals, recall, precision);
    }
}
