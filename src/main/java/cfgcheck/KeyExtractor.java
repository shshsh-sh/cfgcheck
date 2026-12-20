package cfgcheck;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import pascal.taie.World;
import pascal.taie.language.annotation.Annotation;
import pascal.taie.language.annotation.ArrayElement;
import pascal.taie.language.annotation.ClassElement;
import pascal.taie.language.annotation.Element;
import pascal.taie.language.annotation.StringElement;
import pascal.taie.language.classes.ClassHierarchy;
import pascal.taie.language.classes.JClass;
import pascal.taie.language.classes.JField;
import pascal.taie.language.classes.JMethod;
import pascal.taie.language.generics.ClassTypeGSignature;
import pascal.taie.language.generics.ReferenceTypeGSignature;
import pascal.taie.language.generics.TypeArgument;
import pascal.taie.language.type.ArrayType;
import pascal.taie.language.type.ClassType;
import pascal.taie.language.type.PrimitiveType;
import pascal.taie.language.type.Type;

/**
 * 代码侧多源配置键读取点统一抽取器。
 *
 * <p>覆盖范围：
 * <ol>
 *   <li>{@code @Value}：支持单串多占位符、{@code :} 默认值、{@code ${k1:${k2:def}}} 嵌套回退递归提取，
 *       以及 {@code ${app.${region}.timeout}} 动态内嵌占位符精确模式提取（{@code app.*.timeout}）；</li>
 *   <li>{@code @ConfigurationProperties}：覆盖类、Record、{@code @Bean} 方法及
 *       {@code @EnableConfigurationProperties}，递归展开嵌套 POJO、{@code List<T>}/数组（{@code [*]}）
 *       与 {@code Map<String, V>}（{@code .*}）；</li>
 *   <li>{@code @ConditionalOnProperty}：提取 {@code prefix} + {@code name/value} 数组并赋予条件缺省语义；</li>
 *   <li>{@link InterSummaryEngine}：CHA 调用图 + Tarjan SCC 过程间多态摘要提取
 *       （{@code Environment}、{@code Binder}、外部键源与 {@code --api} 白名单）。</li>
 * </ol>
 */
public final class KeyExtractor {

    private static final String VALUE_ANN =
            "org.springframework.beans.factory.annotation.Value";
    private static final String CONFIG_PROPS_ANN =
            "org.springframework.boot.context.properties.ConfigurationProperties";
    private static final String ENABLE_CONFIG_PROPS_ANN =
            "org.springframework.boot.context.properties.EnableConfigurationProperties";
    private static final String CONDITIONAL_ON_PROP_ANN =
            "org.springframework.boot.autoconfigure.condition.ConditionalOnProperty";

    private static final int MAX_NESTED_POJO_DEPTH = 5;

    private static final Set<String> SCALAR_CLASS_TYPES = Set.of(
            "java.lang.String", "java.lang.CharSequence",
            "java.lang.Boolean", "java.lang.Byte", "java.lang.Short",
            "java.lang.Integer", "java.lang.Long", "java.lang.Float",
            "java.lang.Double", "java.lang.Character",
            "java.math.BigDecimal", "java.math.BigInteger",
            "java.time.Duration", "java.time.Period", "java.time.Instant",
            "java.time.LocalDate", "java.time.LocalTime", "java.time.LocalDateTime",
            "java.net.URI", "java.net.URL", "java.io.File", "java.nio.file.Path",
            "java.nio.charset.Charset", "java.util.Locale", "java.util.UUID",
            "java.util.regex.Pattern", "java.lang.Class", "java.lang.Object",
            "org.springframework.util.unit.DataSize",
            "org.springframework.core.io.Resource"
    );

    private final List<String> customApis;
    private final List<KeyRead> reads = new ArrayList<>();
    private final Set<String> dedup = new LinkedHashSet<>();

    public KeyExtractor(List<String> customApis) {
        this.customApis = customApis == null ? List.of() : List.copyOf(customApis);
    }

    public List<KeyRead> extract() {
        List<JClass> appClasses = World.get().getClassHierarchy().applicationClasses().toList();
        Set<JClass> expandedPropsClasses = new LinkedHashSet<>();

        for (JClass clazz : appClasses) {
            extractClassAnnotations(clazz, expandedPropsClasses);
        }

        // 运行 CHA + Tarjan SCC 过程间分析，同时接收 Binder.bind(prefix, FooProps.class) 展开回调
        InterSummaryEngine engine = new InterSummaryEngine(appClasses, customApis);
        List<KeyRead> callReads = engine.run((targetClass, prefix, loc, primaryClass, line) ->
                expandConfigProperties(targetClass, prefix, loc, primaryClass, line,
                        KeyRead.Kind.BINDER, new LinkedHashSet<>(), 0));
        for (KeyRead kr : callReads) {
            addRead(kr);
        }
        return reads;
    }

    // =====================================================================
    // 1. 类、字段、方法与参数级注解提取
    // =====================================================================

    private void extractClassAnnotations(JClass clazz, Set<JClass> expandedPropsClasses) {
        String className = clazz.getName();

        // @ConfigurationProperties on class
        Annotation cp = findAnnotationBySuffix(clazz.getAnnotations(), CONFIG_PROPS_ANN, "ConfigurationProperties");
        if (cp != null && expandedPropsClasses.add(clazz)) {
            String prefix = firstNonNull(stringElement(cp, "prefix"), stringElement(cp, "value"), "");
            expandConfigProperties(clazz, prefix, className, className, 1,
                    KeyRead.Kind.CONFIG_PROPERTIES, new LinkedHashSet<>(), 0);
        }

        // @EnableConfigurationProperties({FooProps.class, ...})
        Annotation enableCp = findAnnotationBySuffix(
                clazz.getAnnotations(), ENABLE_CONFIG_PROPS_ANN, "EnableConfigurationProperties");
        if (enableCp != null) {
            for (JClass target : classListElement(enableCp, "value")) {
                Annotation targetCp = findAnnotationBySuffix(
                        target.getAnnotations(), CONFIG_PROPS_ANN, "ConfigurationProperties");
                if (targetCp != null && expandedPropsClasses.add(target)) {
                    String prefix = firstNonNull(
                            stringElement(targetCp, "prefix"), stringElement(targetCp, "value"), "");
                    expandConfigProperties(target, prefix, target.getName(), target.getName(), 1,
                            KeyRead.Kind.CONFIG_PROPERTIES, new LinkedHashSet<>(), 0);
                }
            }
        }

        // @ConditionalOnProperty on class
        Annotation condClass = findAnnotationBySuffix(
                clazz.getAnnotations(), CONDITIONAL_ON_PROP_ANN, "ConditionalOnProperty");
        if (condClass != null) {
            extractConditionalOnProperty(condClass, className, className, 1);
        }

        // Fields (including inherited application superclass fields)
        for (JField field : collectInstanceAndDeclaredFields(clazz, false)) {
            Annotation val = findAnnotationBySuffix(field.getAnnotations(), VALUE_ANN, "Value");
            if (val != null) {
                parseValueAnnotation(val, className + "#" + field.getName(), className, 1);
            }
        }

        // Methods & constructor/method parameters
        for (JMethod method : clazz.getDeclaredMethods()) {
            String methodLoc = className + "#" + method.getName();
            int methodLine = firstStmtLine(method);

            Annotation mVal = findAnnotationBySuffix(method.getAnnotations(), VALUE_ANN, "Value");
            if (mVal != null) {
                parseValueAnnotation(mVal, methodLoc, className, methodLine);
            }

            Annotation mCond = findAnnotationBySuffix(
                    method.getAnnotations(), CONDITIONAL_ON_PROP_ANN, "ConditionalOnProperty");
            if (mCond != null) {
                extractConditionalOnProperty(mCond, methodLoc, className, methodLine);
            }

            // @Bean @ConfigurationProperties(prefix = "...") TargetType foo()
            Annotation mCp = findAnnotationBySuffix(
                    method.getAnnotations(), CONFIG_PROPS_ANN, "ConfigurationProperties");
            if (mCp != null && method.getReturnType() instanceof ClassType ct && ct.getJClass() != null) {
                String prefix = firstNonNull(stringElement(mCp, "prefix"), stringElement(mCp, "value"), "");
                expandConfigProperties(ct.getJClass(), prefix, methodLoc, className, methodLine,
                        KeyRead.Kind.CONFIG_PROPERTIES, new LinkedHashSet<>(), 0);
            }

            for (int i = 0; i < method.getParamCount(); i++) {
                Annotation pVal = findAnnotationBySuffix(
                        method.getParamAnnotations(i), VALUE_ANN, "Value");
                if (pVal != null) {
                    parseValueAnnotation(pVal, methodLoc + "#param" + i, className, methodLine);
                }
            }
        }
    }

    // =====================================================================
    // 2. @ConfigurationProperties 递归泛型与嵌套 POJO 展开
    // =====================================================================

    private void expandConfigProperties(JClass clazz,
                                        String prefix,
                                        String location,
                                        String primaryClass,
                                        int lineNumber,
                                        KeyRead.Kind kind,
                                        Set<JClass> activeStack,
                                        int depth) {
        if (clazz == null || depth > MAX_NESTED_POJO_DEPTH || !activeStack.add(clazz)) {
            return;
        }
        try {
            String cleanPrefix = stripTrailingDots(prefix == null ? "" : prefix.trim());
            for (JField field : collectInstanceAndDeclaredFields(clazz, true)) {
                String fieldName = field.getName();
                if (fieldName.startsWith("$") || fieldName.startsWith("this$")) {
                    continue;
                }
                String segment = RelaxedNames.toKebab(fieldName);
                String fullKey = cleanPrefix.isEmpty() ? segment : cleanPrefix + "." + segment;
                expandFieldType(field, fullKey, location, primaryClass, lineNumber,
                        kind, activeStack, depth);
            }
        } finally {
            activeStack.remove(clazz);
        }
    }

    private void expandFieldType(JField field,
                                 String fullKey,
                                 String location,
                                 String primaryClass,
                                 int lineNumber,
                                 KeyRead.Kind kind,
                                 Set<JClass> activeStack,
                                 int depth) {
        Type type = field.getType();
        if (isScalarType(type)) {
            addRead(new KeyRead(fullKey, StrVal.of(fullKey), kind, false, location, primaryClass, lineNumber));
            return;
        }

        // 数组类型 E[]
        if (type instanceof ArrayType at) {
            Type elemType = at.baseType();
            if (elemType instanceof ClassType ect && isExpandablePojo(ect.getJClass())) {
                expandConfigProperties(ect.getJClass(), fullKey + "[*]", location, primaryClass,
                        lineNumber, kind, activeStack, depth + 1);
            } else {
                addRead(new KeyRead(fullKey, StrVal.of(fullKey), kind, false, location, primaryClass, lineNumber));
            }
            return;
        }

        if (type instanceof ClassType ct) {
            String rawName = ct.getName();

            // List<E> / Set<E> / Collection<E>
            if (isListOrSetType(rawName)) {
                JClass elemClass = resolveGenericTypeArg(field.getGSignature(), 0);
                if (isExpandablePojo(elemClass)) {
                    expandConfigProperties(elemClass, fullKey + "[*]", location, primaryClass,
                            lineNumber, kind, activeStack, depth + 1);
                } else {
                    addRead(new KeyRead(fullKey, StrVal.of(fullKey), kind, false,
                            location, primaryClass, lineNumber));
                }
                return;
            }

            // Map<K, V> / Properties
            if (isMapType(rawName)) {
                JClass valClass = resolveGenericTypeArg(field.getGSignature(), 1);
                if (isExpandablePojo(valClass)) {
                    // 收集嵌套 POJO 子键后缀（如 .url / .timeout），构造 fullKey.*.subKey 模式
                    List<String> leafSuffixes = collectRelativeLeafKeys(valClass, new LinkedHashSet<>(), 0);
                    if (!leafSuffixes.isEmpty()) {
                        for (String sub : leafSuffixes) {
                            StrVal pat = StrVal.pattern(fullKey + ".", "." + sub);
                            addRead(new KeyRead(pat.text(), pat, kind, false,
                                    location, primaryClass, lineNumber));
                        }
                        return;
                    }
                }
                StrVal mapPrefix = StrVal.prefix(fullKey + ".");
                addRead(new KeyRead(mapPrefix.text(), mapPrefix, kind, false,
                        location, primaryClass, lineNumber));
                return;
            }

            // 嵌套应用 POJO 类（如 DataSourceProps.Pool）
            JClass fieldClass = ct.getJClass();
            if (isExpandablePojo(fieldClass)) {
                expandConfigProperties(fieldClass, fullKey, location, primaryClass,
                        lineNumber, kind, activeStack, depth + 1);
                return;
            }
        }

        addRead(new KeyRead(fullKey, StrVal.of(fullKey), kind, false, location, primaryClass, lineNumber));
    }

    private List<String> collectRelativeLeafKeys(JClass pojo, Set<JClass> seen, int depth) {
        if (pojo == null || depth > 3 || !seen.add(pojo)) {
            return List.of();
        }
        List<String> leaves = new ArrayList<>();
        try {
            for (JField f : collectInstanceAndDeclaredFields(pojo, true)) {
                String fn = f.getName();
                if (fn.startsWith("$") || fn.startsWith("this$")) {
                    continue;
                }
                String seg = RelaxedNames.toKebab(fn);
                if (f.getType() instanceof ClassType ct && isExpandablePojo(ct.getJClass())) {
                    for (String sub : collectRelativeLeafKeys(ct.getJClass(), seen, depth + 1)) {
                        leaves.add(seg + "." + sub);
                    }
                } else {
                    leaves.add(seg);
                }
            }
        } finally {
            seen.remove(pojo);
        }
        return leaves;
    }

    // =====================================================================
    // 3. @Value 与 @ConditionalOnProperty 解析
    // =====================================================================

    private void parseValueAnnotation(Annotation annotation, String location,
                                      String primaryClass, int lineNumber) {
        String text = stringElement(annotation, "value");
        if (text == null || text.isEmpty()) {
            return;
        }
        extractPlaceholdersFromText(text, location, primaryClass, lineNumber);
    }

    private void extractPlaceholdersFromText(String text, String location,
                                             String primaryClass, int lineNumber) {
        for (String body : topLevelPlaceholders(text)) {
            int colon = findTopLevelColon(body);
            String keyExpr = colon >= 0 ? body.substring(0, colon).trim() : body.trim();
            String defaultExpr = colon >= 0 ? body.substring(colon + 1) : null;
            boolean hasDefault = colon >= 0;

            if (!keyExpr.isEmpty()) {
                if (keyExpr.contains("${")) {
                    // 动态内嵌占位符（如 app.${region}.timeout）：精确提取前后缀模式 app.*.timeout，同时递归提取内层键（如 region）
                    StrVal dynPattern = placeholderExprToPattern(keyExpr);
                    addRead(new KeyRead(keyExpr, dynPattern, KeyRead.Kind.UNKNOWN, hasDefault,
                            location, primaryClass, lineNumber));
                    extractPlaceholdersFromText(keyExpr, location, primaryClass, lineNumber);
                } else if (keyExpr.indexOf('{') >= 0 || keyExpr.indexOf('$') >= 0) {
                    addRead(new KeyRead(keyExpr, StrVal.top(), KeyRead.Kind.UNKNOWN, hasDefault,
                            location, primaryClass, lineNumber));
                } else {
                    addRead(new KeyRead(keyExpr, StrVal.of(keyExpr), KeyRead.Kind.VALUE, hasDefault,
                            location, primaryClass, lineNumber));
                }
            }

            // 递归解析默认值中嵌套的回退占位符（例如 ${app.new-key:${app.old-key:100}}）
            if (defaultExpr != null && defaultExpr.contains("${")) {
                extractPlaceholdersFromText(defaultExpr, location, primaryClass, lineNumber);
            }
        }
    }

    /** 将形如 {@code app.${region}.timeout} 的内嵌占位符表达式折叠为单通配抽象值 {@code PATTERN("app.", ".timeout")}。 */
    static StrVal placeholderExprToPattern(String expr) {
        StrVal acc = StrVal.of("");
        int i = 0;
        StringBuilder lit = new StringBuilder();
        while (i < expr.length()) {
            if (i + 1 < expr.length() && expr.charAt(i) == '$' && expr.charAt(i + 1) == '{') {
                acc = StrVal.concat(acc, StrVal.of(lit.toString()));
                lit.setLength(0);
                int depth = 1;
                int j = i + 2;
                while (j < expr.length() && depth > 0) {
                    char c = expr.charAt(j++);
                    if (c == '{') {
                        depth++;
                    } else if (c == '}') {
                        depth--;
                    }
                }
                acc = StrVal.concat(acc, StrVal.top());
                i = j;
            } else {
                lit.append(expr.charAt(i++));
            }
        }
        return StrVal.concat(acc, StrVal.of(lit.toString()));
    }

    /** 查找顶层（不在嵌套 {@code ${...}} 大括号内部）的首个冒号分隔符位置。 */
    static int findTopLevelColon(String body) {
        int depth = 0;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth = Math.max(0, depth - 1);
            } else if (c == ':' && depth == 0) {
                return i;
            }
        }
        return -1;
    }

    /** 提取文本中所有顶层 {@code ${...}} 的内部内容（平衡大括号，完整保留内部嵌套结构）。 */
    static List<String> topLevelPlaceholders(String text) {
        List<String> out = new ArrayList<>();
        int i = 0;
        while (i + 1 < text.length()) {
            int idx = text.indexOf("${", i);
            if (idx < 0) {
                break;
            }
            int start = idx + 2;
            int depth = 0;
            int j = start;
            StringBuilder sb = new StringBuilder();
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
            i = Math.min(j + 1, text.length());
        }
        return out;
    }

    private void extractConditionalOnProperty(Annotation ann, String location,
                                              String primaryClass, int lineNumber) {
        String prefix = stripTrailingDots(firstNonNull(stringElement(ann, "prefix"), ""));
        List<String> names = new ArrayList<>();
        names.addAll(stringArrayElement(ann, "name"));
        names.addAll(stringArrayElement(ann, "value"));
        for (String n : names) {
            String trimmed = n.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String fullKey = prefix.isEmpty() ? trimmed : prefix + "." + trimmed;
            // @ConditionalOnProperty 属于特性开关（缺失时默认不装配或按 matchIfMissing 处理），记为 hasDefault = true
            addRead(new KeyRead(fullKey, StrVal.of(fullKey),
                    KeyRead.Kind.CONDITIONAL_ON_PROPERTY, true, location, primaryClass, lineNumber));
        }
    }

    // =====================================================================
    // 4. 类型与注解元数据辅助方法
    // =====================================================================

    private static List<JField> collectInstanceAndDeclaredFields(JClass clazz, boolean instanceOnly) {
        List<JField> result = new ArrayList<>();
        Set<String> seenNames = new LinkedHashSet<>();
        JClass cur = clazz;
        int guard = 0;
        while (cur != null && cur.isApplication() && guard++ < 8) {
            for (JField f : cur.getDeclaredFields()) {
                if (instanceOnly && f.isStatic()) {
                    continue;
                }
                if (seenNames.add(f.getName())) {
                    result.add(f);
                }
            }
            cur = cur.getSuperClass();
        }
        return result;
    }

    private static boolean isScalarType(Type type) {
        if (type instanceof PrimitiveType) {
            return true;
        }
        if (type instanceof ClassType ct) {
            if (SCALAR_CLASS_TYPES.contains(ct.getName())) {
                return true;
            }
            JClass jc = ct.getJClass();
            if (jc != null && jc.getSuperClass() != null
                    && "java.lang.Enum".equals(jc.getSuperClass().getName())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isListOrSetType(String className) {
        return className.equals("java.util.List")
                || className.equals("java.util.ArrayList")
                || className.equals("java.util.Set")
                || className.equals("java.util.LinkedHashSet")
                || className.equals("java.util.Collection");
    }

    private static boolean isMapType(String className) {
        return className.equals("java.util.Map")
                || className.equals("java.util.LinkedHashMap")
                || className.equals("java.util.HashMap")
                || className.equals("java.util.SortedMap")
                || className.equals("java.util.Properties");
    }

    private static boolean isExpandablePojo(JClass jc) {
        if (jc == null || !jc.isApplication() || jc.isInterface() || jc.isAbstract()) {
            return false;
        }
        if (SCALAR_CLASS_TYPES.contains(jc.getName())) {
            return false;
        }
        if (jc.getSuperClass() != null && "java.lang.Enum".equals(jc.getSuperClass().getName())) {
            return false;
        }
        return jc.getDeclaredFields().stream().anyMatch(f -> !f.isStatic() && !f.getName().startsWith("$"));
    }

    private static JClass resolveGenericTypeArg(ReferenceTypeGSignature gsig, int argIndex) {
        if (!(gsig instanceof ClassTypeGSignature cgs) || cgs.getSignatures().isEmpty()) {
            return null;
        }
        var lastSeg = cgs.getSignatures().get(cgs.getSignatures().size() - 1);
        List<TypeArgument> typeArgs = lastSeg.typeArgs();
        if (argIndex < 0 || argIndex >= typeArgs.size()) {
            return null;
        }
        ReferenceTypeGSignature inner = typeArgs.get(argIndex).getGSignature();
        if (!(inner instanceof ClassTypeGSignature innerCls) || innerCls.getSignatures().isEmpty()) {
            return null;
        }
        String pkg = innerCls.getPackageName();
        StringBuilder fqcn = new StringBuilder();
        if (pkg != null && !pkg.isEmpty()) {
            fqcn.append(pkg).append('.');
        }
        for (int i = 0; i < innerCls.getSignatures().size(); i++) {
            if (i > 0) {
                fqcn.append('$');
            }
            fqcn.append(innerCls.getSignatures().get(i).className());
        }
        ClassHierarchy ch = World.get().getClassHierarchy();
        JClass found = ch.getClass(fqcn.toString());
        if (found == null && fqcn.indexOf("$") >= 0) {
            found = ch.getClass(fqcn.toString().replace('$', '.'));
        }
        return found;
    }

    private static Annotation findAnnotationBySuffix(Collection<Annotation> annotations,
                                                     String exactFqcn,
                                                     String simpleSuffix) {
        for (Annotation a : annotations) {
            String t = a.getType();
            if (t.equals(exactFqcn) || t.endsWith("." + simpleSuffix)) {
                return a;
            }
        }
        return null;
    }

    private static String stringElement(Annotation annotation, String name) {
        Element e = annotation.getElement(name);
        if (e instanceof StringElement se) {
            return se.value();
        }
        return null;
    }

    private static List<String> stringArrayElement(Annotation annotation, String name) {
        Element e = annotation.getElement(name);
        if (e instanceof StringElement se) {
            return List.of(se.value());
        }
        if (e instanceof ArrayElement ae) {
            List<String> out = new ArrayList<>();
            for (Element item : ae.elements()) {
                if (item instanceof StringElement se) {
                    out.add(se.value());
                }
            }
            return out;
        }
        return List.of();
    }

    private static List<JClass> classListElement(Annotation annotation, String name) {
        Element e = annotation.getElement(name);
        List<Element> items = new ArrayList<>();
        if (e instanceof ClassElement) {
            items.add(e);
        } else if (e instanceof ArrayElement ae) {
            items.addAll(ae.elements());
        }
        List<JClass> classes = new ArrayList<>();
        for (Element item : items) {
            if (item instanceof ClassElement ce) {
                String desc = ce.classDescriptor();
                String fqcn = descriptorToClassName(desc);
                JClass jc = World.get().getClassHierarchy().getClass(fqcn);
                if (jc != null) {
                    classes.add(jc);
                }
            }
        }
        return classes;
    }

    private static String descriptorToClassName(String desc) {
        if (desc.startsWith("L") && desc.endsWith(";")) {
            return desc.substring(1, desc.length() - 1).replace('/', '.');
        }
        return desc.replace('/', '.');
    }

    private static int firstStmtLine(JMethod method) {
        if (method.isAbstract() || method.isNative() || method.getIR() == null) {
            return 1;
        }
        for (var s : method.getIR().getStmts()) {
            if (s.getLineNumber() > 0) {
                return s.getLineNumber();
            }
        }
        return 1;
    }

    private static String stripTrailingDots(String s) {
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == '.') {
            end--;
        }
        return s.substring(0, end);
    }

    private static String firstNonNull(String... vals) {
        for (String v : vals) {
            if (v != null) {
                return v;
            }
        }
        return "";
    }

    private void addRead(KeyRead kr) {
        String sig = kr.kind() + "|" + kr.key() + "|" + kr.pattern() + "|" + kr.hasDefault() + "|" + kr.location();
        if (dedup.add(sig)) {
            reads.add(kr);
        }
    }
}
