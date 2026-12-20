package cfgcheck;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import pascal.taie.World;
import pascal.taie.ir.IR;
import pascal.taie.ir.exp.InvokeDynamic;
import pascal.taie.ir.exp.InvokeExp;
import pascal.taie.ir.exp.Var;
import pascal.taie.ir.proginfo.MethodRef;
import pascal.taie.ir.stmt.Copy;
import pascal.taie.ir.stmt.Invoke;
import pascal.taie.ir.stmt.Stmt;
import pascal.taie.language.annotation.Annotation;
import pascal.taie.language.annotation.Element;
import pascal.taie.language.annotation.StringElement;
import pascal.taie.language.classes.JClass;
import pascal.taie.language.classes.JField;
import pascal.taie.language.classes.JMethod;
import pascal.taie.language.type.ClassType;

/**
 * 从 Tai-e 的 World 里抽取所有"读取配置键"的位置：
 *
 * <ol>
 *   <li>注解：{@code @Value("${k:default}")}、{@code @ConfigurationProperties(prefix=...)}；</li>
 *   <li>API：{@code Environment.getProperty} / {@code System.getProperty} /
 *       {@code System.getenv} / {@code Properties.getProperty}；</li>
 *   <li>自定义读取器（{@code --api Class.method} 白名单），用过程间摘要处理包装器。</li>
 * </ol>
 */
public final class KeyExtractor {

    private static final String VALUE = "org.springframework.beans.factory.annotation.Value";
    private static final String CONFIG_PROPS =
            "org.springframework.boot.context.properties.ConfigurationProperties";

    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{");

    private final List<KeyRead> reads = new ArrayList<>();
    private final List<String> customApis;
    private final Map<JMethod, ConstStrings> constCache = new HashMap<>();

    public KeyExtractor(List<String> customApis) {
        this.customApis = customApis == null ? List.of() : List.copyOf(customApis);
    }

    public List<KeyRead> extract() {
        List<JMethod> methods = new ArrayList<>();
        for (JClass clazz : World.get().getClassHierarchy().applicationClasses().toList()) {
            extractAnnotations(clazz);
            for (JMethod m : clazz.getDeclaredMethods()) {
                if (m.isAbstract() || m.isNative()) {
                    continue;
                }
                if (m.getIR() == null) {
                    continue;
                }
                methods.add(m);
            }
        }
        extractCalls(methods);
        return reads;
    }

    // =====================================================================
    // 注解
    // =====================================================================

    private void extractAnnotations(JClass clazz) {
        Annotation cp = clazz.getAnnotation(CONFIG_PROPS);
        if (cp != null) {
            String prefix = stringElement(cp, "prefix");
            if (prefix == null) {
                prefix = stringElement(cp, "value");
            }
            if (prefix != null) {
                expandConfigProperties(clazz, prefix, clazz.getName());
            }
        }
        for (JField field : clazz.getDeclaredFields()) {
            Annotation value = field.getAnnotation(VALUE);
            if (value != null) {
                parseValueAnnotation(value, clazz.getName() + "#" + field.getName());
            }
        }
        for (JMethod method : clazz.getDeclaredMethods()) {
            Annotation value = method.getAnnotation(VALUE);
            if (value != null) {
                parseValueAnnotation(value,
                        clazz.getName() + "#" + method.getName());
            }
            Annotation methodCp = method.getAnnotation(CONFIG_PROPS);
            if (methodCp != null && method.getReturnType() instanceof ClassType ct) {
                String prefix = stringElement(methodCp, "prefix");
                if (prefix == null) {
                    prefix = stringElement(methodCp, "value");
                }
                JClass target = ct.getJClass();
                if (prefix != null && target != null) {
                    expandConfigProperties(target, prefix,
                            clazz.getName() + "#" + method.getName());
                }
            }
            for (int i = 0; i < method.getParamCount(); i++) {
                Annotation paramValue = method.getParamAnnotation(i, VALUE);
                if (paramValue != null) {
                    parseValueAnnotation(paramValue,
                            clazz.getName() + "#" + method.getName() + "#param" + i);
                }
            }
        }
    }

    /** {@code @ConfigurationProperties(prefix="app.db")} + 类的字段 → 一组键。 */
    private void expandConfigProperties(JClass clazz, String prefix, String location) {
        for (JField field : clazz.getDeclaredFields()) {
            if (field.isStatic()) {
                continue;
            }
            String name = field.getName();
            if (name.startsWith("$") || name.startsWith("this$")) {
                continue;
            }
            String key = prefix.isEmpty()
                    ? RelaxedNames.toKebab(name)
                    : prefix + "." + RelaxedNames.toKebab(name);
            reads.add(new KeyRead(key, StrVal.of(key),
                    KeyRead.Kind.CONFIG_PROPERTIES, false, location));
        }
    }

    private void parseValueAnnotation(Annotation annotation, String location) {
        String text = stringElement(annotation, "value");
        if (text == null) {
            return;
        }
        for (String body : placeholders(text)) {
            if (body.indexOf('{') >= 0 || body.indexOf('$') >= 0) {
                // 嵌套占位符 ${app.${region}.timeout}：静态不可判定
                reads.add(new KeyRead(body, StrVal.top(),
                        KeyRead.Kind.UNKNOWN, false, location));
                continue;
            }
            String key = body;
            boolean hasDefault = false;
            int colon = body.indexOf(':');
            if (colon >= 0) {
                key = body.substring(0, colon);
                hasDefault = true;
            }
            key = key.trim();
            if (key.isEmpty()) {
                continue;
            }
            reads.add(new KeyRead(key, StrVal.of(key),
                    KeyRead.Kind.VALUE, hasDefault, location));
        }
    }

    /** 取出字符串里的 ${...} 内容（支持嵌套括号，嵌套的整段返回）。 */
    static List<String> placeholders(String text) {
        List<String> out = new ArrayList<>();
        Matcher m = PLACEHOLDER.matcher(text);
        int from = 0;
        while (m.find(from)) {
            int start = m.end();
            int depth = 0;
            StringBuilder sb = new StringBuilder();
            int j = start;
            for (; j < text.length(); j++) {
                char c = text.charAt(j);
                if (c == '{') {
                    depth++;
                    sb.append(c);
                } else if (c == '}') {
                    if (depth == 0) {
                        break;
                    }
                    depth--;
                    sb.append(c);
                } else {
                    sb.append(c);
                }
            }
            out.add(sb.toString());
            from = Math.min(j + 1, text.length());
        }
        return out;
    }

    private static String stringElement(Annotation annotation, String name) {
        Element e = annotation.getElement(name);
        if (e instanceof StringElement se) {
            return se.value();
        }
        return null;
    }

    // =====================================================================
    // API 调用 + 过程间摘要
    // =====================================================================

    private record Summary(int param, KeyRead.Kind kind, boolean hasDefault, String location) {
    }

    private void extractCalls(List<JMethod> methods) {
        Map<JMethod, List<Summary>> summaries = new HashMap<>();

        // 第 1 遍：方法内部直接读配置（参数依赖的记为摘要）
        for (JMethod m : methods) {
            IR ir = m.getIR();
            ConstStrings cs = constStrings(m);
            Map<Var, Var> aliases = copyAliases(ir);
            for (Stmt s : ir.getStmts()) {
                if (!(s instanceof Invoke invoke)) {
                    continue;
                }
                KeyRead.Kind kind = classify(invoke);
                if (kind == null) {
                    continue;
                }
                Var arg = invoke.getInvokeExp().getArg(0);
                StrVal value = cs.valueAt(s.getIndex(), arg);
                String loc = location(m, s);
                boolean hasDefault = hasDefaultArg(invoke, kind);
                if (value.isConst()) {
                    reads.add(new KeyRead(value.value(), value, kind, hasDefault, loc));
                } else {
                    int p = paramIndex(m, arg, aliases);
                    if (p >= 0) {
                        summaries.computeIfAbsent(m, k -> new ArrayList<>())
                                .add(new Summary(p, kind, hasDefault, loc));
                    } else {
                        reads.add(new KeyRead(value.text(), value, kind, hasDefault, loc));
                    }
                }
            }
        }

        // 第 2 遍：把包装器摘要代进调用点，支持嵌套包装器（最多 4 轮）
        for (int round = 0; round < 4 && !summaries.isEmpty(); round++) {
            Map<JMethod, List<Summary>> next = new HashMap<>();
            boolean produced = false;
            for (JMethod m : methods) {
                IR ir = m.getIR();
                ConstStrings cs = constStrings(m);
                Map<Var, Var> aliases = copyAliases(ir);
                for (Stmt s : ir.getStmts()) {
                    if (!(s instanceof Invoke invoke)) {
                        continue;
                    }
                    if (invoke.getInvokeExp() instanceof InvokeDynamic) {
                        continue;
                    }
                    JMethod target = invoke.getMethodRef().resolveNullable();
                    if (target == null) {
                        continue;
                    }
                    List<Summary> list = summaries.get(target);
                    if (list == null) {
                        continue;
                    }
                    for (Summary summary : list) {
                        if (summary.param() >= invoke.getInvokeExp().getArgCount()) {
                            continue;
                        }
                        Var arg = invoke.getInvokeExp().getArg(summary.param());
                        StrVal value = cs.valueAt(s.getIndex(), arg);
                        String loc = location(m, s) + " -> " + summary.location();
                        if (value.isConst()) {
                            reads.add(new KeyRead(value.value(), value, summary.kind(),
                                    summary.hasDefault(), loc));
                            produced = true;
                        } else {
                            int p = paramIndex(m, arg, aliases);
                            if (p >= 0) {
                                next.computeIfAbsent(m, k -> new ArrayList<>())
                                        .add(new Summary(p, summary.kind(),
                                                summary.hasDefault(), loc));
                                produced = true;
                            } else {
                                reads.add(new KeyRead(value.text(), value, summary.kind(),
                                        summary.hasDefault(), loc));
                                produced = true;
                            }
                        }
                    }
                }
            }
            if (!produced) {
                break;
            }
            summaries = next;
        }
    }

    private KeyRead.Kind classify(Invoke invoke) {
        InvokeExp exp = invoke.getInvokeExp();
        if (exp instanceof InvokeDynamic || exp.getArgCount() < 1) {
            return null;
        }
        MethodRef ref = exp.getMethodRef();
        if (ref == null) {
            return null;
        }
        String owner = ref.getDeclaringClass().getName();
        String name = ref.getName();
        if (owner.equals("java.lang.System")) {
            if (name.equals("getProperty")) {
                return KeyRead.Kind.SYSTEM_PROPERTY;
            }
            if (name.equals("getenv")) {
                return KeyRead.Kind.SYSTEM_ENV;
            }
        }
        if ((name.equals("getProperty") || name.equals("getRequiredProperty"))
                && owner.endsWith("Environment")) {
            return KeyRead.Kind.ENVIRONMENT;
        }
        if (owner.equals("java.util.Properties") && name.equals("getProperty")) {
            return KeyRead.Kind.PROPERTIES;
        }
        if (customApis.contains(owner + "." + name)) {
            return KeyRead.Kind.CUSTOM;
        }
        return null;
    }

    private static boolean hasDefaultArg(Invoke invoke, KeyRead.Kind kind) {
        return kind == KeyRead.Kind.ENVIRONMENT && invoke.getInvokeExp().getArgCount() >= 2;
    }

    private ConstStrings constStrings(JMethod method) {
        return constCache.computeIfAbsent(method, m -> new ConstStrings(m.getIR()));
    }

    private static Map<Var, Var> copyAliases(IR ir) {
        Map<Var, Var> aliases = new HashMap<>();
        for (Stmt s : ir.getStmts()) {
            if (s instanceof Copy copy) {
                aliases.put(copy.getLValue(), copy.getRValue());
            }
        }
        return aliases;
    }

    /** var 是否（经过拷贝链）等于方法的第几个参数；不是则返回 -1。 */
    private static int paramIndex(JMethod method, Var var, Map<Var, Var> aliases) {
        List<Var> params = method.getIR().getParams();
        Var cur = var;
        for (int step = 0; step < 8 && cur != null; step++) {
            int index = params.indexOf(cur);
            if (index >= 0) {
                return index;
            }
            cur = aliases.get(cur);
        }
        return -1;
    }

    private static String location(JMethod method, Stmt stmt) {
        return method.getDeclaringClass().getName() + "#" + method.getName()
                + ":" + stmt.getLineNumber();
    }
}
