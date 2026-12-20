package cfgcheck;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import pascal.taie.World;
import pascal.taie.ir.IR;
import pascal.taie.ir.exp.ClassLiteral;
import pascal.taie.ir.exp.InvokeDynamic;
import pascal.taie.ir.exp.InvokeExp;
import pascal.taie.ir.exp.InvokeSpecial;
import pascal.taie.ir.exp.InvokeStatic;
import pascal.taie.ir.exp.Var;
import pascal.taie.ir.proginfo.MethodRef;
import pascal.taie.ir.stmt.AssignLiteral;
import pascal.taie.ir.stmt.Copy;
import pascal.taie.ir.stmt.Invoke;
import pascal.taie.ir.stmt.Stmt;
import pascal.taie.language.classes.ClassHierarchy;
import pascal.taie.language.classes.JClass;
import pascal.taie.language.classes.JField;
import pascal.taie.language.classes.JMethod;
import pascal.taie.language.type.ClassType;
import pascal.taie.language.type.Type;

/**
 * 基于 CHA（Class Hierarchy Analysis）调用图与 Tarjan 强连通分量（SCC）分解的过程间多态摘要引擎。
 *
 * <p>核心流程：
 * <ol>
 *   <li>遍历所有应用方法构建 CHA 调用图，支持接口与虚方法多态目标分发；</li>
 *   <li>使用 Tarjan 算法分解调用图 SCC，天然按逆拓扑序（被调函数先于调用方）排列各强连通分量；</li>
 *   <li>在每个 SCC 上执行不动点迭代，联合求解：
 *     <ul>
 *       <li><b>返回值摘要（Return Summary）</b>：如 {@code keyOf(x) -> "app." + $0}；</li>
 *       <li><b>配置读取摘要（Read Summary）</b>：如 {@code ConfigWrapper.get(x) -> read("pay." + $0)}；</li>
 *     </ul>
 *   </li>
 *   <li>在所有调用点代入实参抽象值实例化读取点，同时支持 {@code Binder.bind(prefix, Bindable.of(Foo.class))} 目标类绑定展开。</li>
 * </ol>
 */
public final class InterSummaryEngine {

    private static final int MAX_SCC_ITERATIONS = 16;

    /**
     * 参数化配置读取摘要：表示方法内部对 {@code keyTemplate}（含 {@code $paramIndex}）发起了配置读取。
     *
     * @param keyTemplate      含形式参数占位符的键模板（{@code prefix + $i + suffix}）
     * @param kind             读取来源类型
     * @param hasFixedDefault  方法内部是否已固定携带默认值
     * @param defaultParamIdx  若默认值由方法入参决定（>=0），当调用点传入非空实参时视为有默认值
     * @param sinkLocation     底层触发读取的位置轨迹
     */
    public record ReadSummary(
            AbstractStr keyTemplate,
            KeyRead.Kind kind,
            boolean hasFixedDefault,
            int defaultParamIdx,
            String sinkLocation) {
    }

    public interface BinderClassConsumer {
        void expandBoundClass(JClass targetClass, String prefix, String location,
                              String primaryClass, int lineNumber);
    }

    private final List<JClass> appClasses;
    private final List<JMethod> appMethods;
    private final Set<String> customApis;
    private final Map<JField, AbstractStr> staticFieldPool;

    // CHA 调用图：每个 Invoke 语句解析出的目标应用方法集合
    private final Map<Invoke, Set<JMethod>> callTargets = new HashMap<>();
    private final Map<JMethod, Set<JMethod>> calleesOf = new LinkedHashMap<>();
    private final Map<JMethod, Integer> inDegree = new HashMap<>();

    // 收敛后的方法摘要与过程内状态
    private final Map<JMethod, AbstractStr> returnSummaries = new HashMap<>();
    private final Map<JMethod, Set<ReadSummary>> readSummaries = new HashMap<>();
    private final Map<JMethod, IntraStringAnalysis> convergedIntra = new HashMap<>();

    public InterSummaryEngine(List<JClass> appClasses, List<String> customApis) {
        this.appClasses = appClasses;
        this.customApis = customApis == null ? Set.of() : new LinkedHashSet<>(customApis);
        this.staticFieldPool = IntraStringAnalysis.collectStaticFields(appClasses);
        this.appMethods = new ArrayList<>();
        for (JClass c : appClasses) {
            for (JMethod m : c.getDeclaredMethods()) {
                if (!m.isAbstract() && !m.isNative() && m.getIR() != null) {
                    appMethods.add(m);
                }
            }
        }
    }

    public List<KeyRead> run(BinderClassConsumer binderConsumer) {
        buildChaCallGraph();
        List<List<JMethod>> sccs = computeTarjanSccs();

        // Tarjan 弹栈顺序天然为逆拓扑序（底层 callee SCC 在前，上层 caller SCC 在后）
        for (List<JMethod> scc : sccs) {
            solveSccFixedPoint(scc);
        }

        return materializeReads(binderConsumer);
    }

    // =====================================================================
    // 1. CHA 调用图构建
    // =====================================================================

    private void buildChaCallGraph() {
        ClassHierarchy hierarchy = World.get().getClassHierarchy();
        Set<JMethod> appMethodSet = new LinkedHashSet<>(appMethods);
        for (JMethod m : appMethods) {
            calleesOf.put(m, new LinkedHashSet<>());
            inDegree.put(m, 0);
        }
        for (JMethod caller : appMethods) {
            for (Stmt stmt : caller.getIR().getStmts()) {
                if (!(stmt instanceof Invoke invoke) || invoke.getInvokeExp() instanceof InvokeDynamic) {
                    continue;
                }
                Set<JMethod> targets = resolveChaTargets(hierarchy, invoke, appMethodSet);
                if (!targets.isEmpty()) {
                    callTargets.put(invoke, targets);
                    for (JMethod callee : targets) {
                        if (calleesOf.get(caller).add(callee) && !callee.equals(caller)) {
                            inDegree.merge(callee, 1, Integer::sum);
                        }
                    }
                }
            }
        }
    }

    private static Set<JMethod> resolveChaTargets(ClassHierarchy hierarchy,
                                                  Invoke invoke,
                                                  Set<JMethod> appMethodSet) {
        InvokeExp exp = invoke.getInvokeExp();
        MethodRef ref = exp.getMethodRef();
        if (ref == null) {
            return Set.of();
        }
        Set<JMethod> result = new LinkedHashSet<>();
        if (exp instanceof InvokeStatic || exp instanceof InvokeSpecial) {
            JMethod target = ref.resolveNullable();
            if (target != null && appMethodSet.contains(target)) {
                result.add(target);
            }
            return result;
        }
        // 虚方法与接口调用：在类层次结构上做完整 BFS 分发
        JClass root = ref.getDeclaringClass();
        if (root == null) {
            return result;
        }
        Deque<JClass> queue = new ArrayDeque<>();
        Set<JClass> visited = new LinkedHashSet<>();
        queue.add(root);
        visited.add(root);
        while (!queue.isEmpty()) {
            JClass cur = queue.poll();
            if (!cur.isInterface() && !cur.isAbstract()) {
                JMethod dispatched = hierarchy.dispatch(cur, ref);
                if (dispatched != null && appMethodSet.contains(dispatched)) {
                    result.add(dispatched);
                }
            }
            Collection<JClass> nextTypes = cur.isInterface()
                    ? concatCollections(hierarchy.getDirectSubinterfacesOf(cur),
                                        hierarchy.getDirectImplementorsOf(cur))
                    : hierarchy.getDirectSubclassesOf(cur);
            for (JClass sub : nextTypes) {
                if (visited.add(sub)) {
                    queue.add(sub);
                }
            }
        }
        if (result.isEmpty()) {
            JMethod fallback = ref.resolveNullable();
            if (fallback != null && appMethodSet.contains(fallback)) {
                result.add(fallback);
            }
        }
        return result;
    }

    private static List<JClass> concatCollections(Collection<JClass> a, Collection<JClass> b) {
        List<JClass> out = new ArrayList<>(a.size() + b.size());
        out.addAll(a);
        out.addAll(b);
        return out;
    }

    // =====================================================================
    // 2. Tarjan 强连通分量分解
    // =====================================================================

    private List<List<JMethod>> computeTarjanSccs() {
        Map<JMethod, Integer> indexMap = new HashMap<>();
        Map<JMethod, Integer> lowlink = new HashMap<>();
        Deque<JMethod> stack = new ArrayDeque<>();
        Set<JMethod> onStack = new LinkedHashSet<>();
        List<List<JMethod>> sccs = new ArrayList<>();
        int[] counter = {0};

        for (JMethod m : appMethods) {
            if (!indexMap.containsKey(m)) {
                strongConnect(m, indexMap, lowlink, stack, onStack, sccs, counter);
            }
        }
        return sccs;
    }

    private void strongConnect(JMethod v,
                               Map<JMethod, Integer> indexMap,
                               Map<JMethod, Integer> lowlink,
                               Deque<JMethod> stack,
                               Set<JMethod> onStack,
                               List<List<JMethod>> sccs,
                               int[] counter) {
        int idx = counter[0]++;
        indexMap.put(v, idx);
        lowlink.put(v, idx);
        stack.push(v);
        onStack.add(v);

        for (JMethod w : calleesOf.getOrDefault(v, Set.of())) {
            if (!indexMap.containsKey(w)) {
                strongConnect(w, indexMap, lowlink, stack, onStack, sccs, counter);
                lowlink.put(v, Math.min(lowlink.get(v), lowlink.get(w)));
            } else if (onStack.contains(w)) {
                lowlink.put(v, Math.min(lowlink.get(v), indexMap.get(w)));
            }
        }

        if (Objects.equals(lowlink.get(v), indexMap.get(v))) {
            List<JMethod> component = new ArrayList<>();
            while (true) {
                JMethod w = stack.pop();
                onStack.remove(w);
                component.add(w);
                if (w.equals(v)) {
                    break;
                }
            }
            sccs.add(component);
        }
    }

    // =====================================================================
    // 3. SCC 内多态摘要不动点求解
    // =====================================================================

    private void solveSccFixedPoint(List<JMethod> scc) {
        boolean isRecursive = scc.size() > 1
                || (scc.size() == 1 && calleesOf.getOrDefault(scc.get(0), Set.of()).contains(scc.get(0)));
        int limit = isRecursive ? MAX_SCC_ITERATIONS : 1;

        for (int iter = 0; iter < limit; iter++) {
            boolean changed = false;
            for (JMethod m : scc) {
                IntraStringAnalysis intra = analyzeMethod(m);
                convergedIntra.put(m, intra);

                AbstractStr newRet = intra.returnSummary();
                AbstractStr oldRet = returnSummaries.getOrDefault(m, AbstractStr.bottom());
                AbstractStr mergedRet = oldRet.join(newRet);
                if (!Objects.equals(oldRet, mergedRet)) {
                    returnSummaries.put(m, mergedRet);
                    changed = true;
                }

                Set<ReadSummary> newReads = extractParamReadSummaries(m, intra);
                Set<ReadSummary> curReads = readSummaries.computeIfAbsent(m, k -> new LinkedHashSet<>());
                if (curReads.addAll(newReads)) {
                    changed = true;
                }
            }
            if (!changed) {
                break;
            }
        }
    }

    private IntraStringAnalysis analyzeMethod(JMethod m) {
        // 利用 holder 引用使闭包可在同一语句上查询当前已推进的入参抽象值
        IntraStringAnalysis[] holder = new IntraStringAnalysis[1];
        IntraStringAnalysis analysis = new IntraStringAnalysis(m.getIR(), staticFieldPool, invoke -> {
            Set<JMethod> targets = callTargets.get(invoke);
            if (targets == null || targets.isEmpty()) {
                return null;
            }
            // 注意：在 IntraStringAnalysis 内部调用此回调时，当前语句的实参已在 in 状态就绪；
            // 为避免递归依赖 holder[0]，直接通过方法摘要表读取无参常量摘要，或由二阶段精确重算。
            AbstractStr joined = AbstractStr.bottom();
            for (JMethod callee : targets) {
                AbstractStr summary = returnSummaries.get(callee);
                if (summary != null && !summary.isBottom() && !summary.isParam()) {
                    joined = joined.join(summary);
                }
            }
            return joined.isBottom() ? null : joined;
        });
        holder[0] = analysis;

        // 若该方法体内调用了带参数模板返回值摘要的辅助函数（如 keyOf("timeout")），用第一遍实参重跑一遍内联
        boolean hasParamReturnCallee = false;
        for (Stmt s : m.getIR().getStmts()) {
            if (s instanceof Invoke inv) {
                Set<JMethod> targets = callTargets.get(inv);
                if (targets != null && targets.stream()
                        .map(returnSummaries::get)
                        .anyMatch(rs -> rs != null && rs.isParam())) {
                    hasParamReturnCallee = true;
                    break;
                }
            }
        }
        if (!hasParamReturnCallee) {
            return analysis;
        }
        IntraStringAnalysis firstPass = analysis;
        return new IntraStringAnalysis(m.getIR(), staticFieldPool, invoke -> {
            Set<JMethod> targets = callTargets.get(invoke);
            if (targets == null || targets.isEmpty()) {
                return null;
            }
            List<AbstractStr> actuals = evalArgs(firstPass, invoke);
            AbstractStr joined = AbstractStr.bottom();
            for (JMethod callee : targets) {
                AbstractStr summary = returnSummaries.get(callee);
                if (summary != null && !summary.isBottom()) {
                    joined = joined.join(summary.instantiate(actuals));
                }
            }
            return joined.isBottom() ? null : joined;
        });
    }

    private Set<ReadSummary> extractParamReadSummaries(JMethod method, IntraStringAnalysis intra) {
        Set<ReadSummary> out = new LinkedHashSet<>();
        for (Stmt s : method.getIR().getStmts()) {
            if (!(s instanceof Invoke invoke)) {
                continue;
            }
            String loc = formatLocation(method, s);
            SinkCall sink = classifySink(invoke);
            if (sink != null) {
                AbstractStr keyVal = intra.valueAt(s.getIndex(), invoke.getInvokeExp().getArg(sink.keyArgIdx()));
                if (keyVal.isParam()) {
                    int defParam = -1;
                    if (!sink.hasDefault() && sink.defaultArgIdx() >= 0
                            && sink.defaultArgIdx() < invoke.getInvokeExp().getArgCount()) {
                        AbstractStr defVal = intra.valueAt(
                                s.getIndex(), invoke.getInvokeExp().getArg(sink.defaultArgIdx()));
                        if (defVal.isParam()) {
                            defParam = defVal.paramIndex();
                        }
                    }
                    out.add(new ReadSummary(keyVal, sink.kind(), sink.hasDefault(), defParam, loc));
                }
                continue;
            }

            Set<JMethod> targets = callTargets.get(invoke);
            if (targets == null) {
                continue;
            }
            List<AbstractStr> actuals = evalArgs(intra, invoke);
            for (JMethod callee : targets) {
                Set<ReadSummary> calleeSummaries = readSummaries.get(callee);
                if (calleeSummaries == null) {
                    continue;
                }
                for (ReadSummary cs : calleeSummaries) {
                    AbstractStr inst = cs.keyTemplate().instantiate(actuals);
                    if (inst.isParam()) {
                        boolean fixedDef = cs.hasFixedDefault();
                        int nextDefParam = -1;
                        if (!fixedDef && cs.defaultParamIdx() >= 0 && cs.defaultParamIdx() < actuals.size()) {
                            AbstractStr dArg = actuals.get(cs.defaultParamIdx());
                            if (dArg.isParam()) {
                                nextDefParam = dArg.paramIndex();
                            } else if (!dArg.isTop() && !dArg.isBottom()) {
                                fixedDef = true;
                            }
                        }
                        out.add(new ReadSummary(inst, cs.kind(), fixedDef, nextDefParam,
                                loc + " -> " + cs.sinkLocation()));
                    }
                }
            }
        }
        return out;
    }

    // =====================================================================
    // 4. 读取点具象化与 Binder 目标类展开
    // =====================================================================

    private List<KeyRead> materializeReads(BinderClassConsumer binderConsumer) {
        List<KeyRead> reads = new ArrayList<>();
        Set<String> dedup = new LinkedHashSet<>();

        for (JMethod method : appMethods) {
            if (method.isStaticInitializer()) {
                continue;
            }
            IntraStringAnalysis intra = convergedIntra.get(method);
            if (intra == null) {
                continue;
            }
            Map<Var, JClass> boundClasses = scanBindableClasses(method.getIR());

            for (Stmt s : method.getIR().getStmts()) {
                if (!(s instanceof Invoke invoke)) {
                    continue;
                }
                String loc = formatLocation(method, s);
                String primaryClass = method.getDeclaringClass().getName();
                int line = Math.max(s.getLineNumber(), 1);

                SinkCall sink = classifySink(invoke);
                if (sink != null) {
                    AbstractStr keyVal = intra.valueAt(
                            s.getIndex(), invoke.getInvokeExp().getArg(sink.keyArgIdx()));
                    if (sink.kind() == KeyRead.Kind.BINDER) {
                        JClass boundTarget = resolveBinderTargetClass(invoke, boundClasses);
                        if (boundTarget != null && keyVal.isConstSet() && binderConsumer != null) {
                            for (String prefix : keyVal.consts()) {
                                binderConsumer.expandBoundClass(
                                        boundTarget, prefix, loc, primaryClass, line);
                            }
                            continue;
                        }
                        // Binder.bind("app.datasource", ...) 未能解析具体 POJO 类时，按前缀命名空间覆盖处理
                        if (!keyVal.isParam()) {
                            for (StrVal sv : keyVal.expandStrVals()) {
                                StrVal binderPat = sv.isConst()
                                        ? StrVal.prefix(sv.value().isEmpty() ? "" : sv.value() + ".")
                                        : sv;
                                emitRead(reads, dedup, binderPat.text(), binderPat,
                                        KeyRead.Kind.BINDER, sink.hasDefault(), loc, primaryClass, line);
                            }
                        }
                        continue;
                    }

                    if (!keyVal.isParam()) {
                        emitExpanded(reads, dedup, keyVal, sink.kind(), sink.hasDefault(),
                                loc, primaryClass, line);
                    } else if (inDegree.getOrDefault(method, 0) == 0) {
                        // 无任何字节码调用方的入口方法（如 Controller 接口参数拼键）：若含有非空前缀或后缀则输出通配模式
                        StrVal projected = keyVal.toStrVal();
                        if (!projected.isTop()) {
                            emitRead(reads, dedup, projected.text(), projected,
                                    sink.kind(), sink.hasDefault(), loc, primaryClass, line);
                        }
                    }
                    continue;
                }

                // 调用了带有 ReadSummary 的包装器方法：代入调用点实参具象化
                Set<JMethod> targets = callTargets.get(invoke);
                if (targets == null) {
                    continue;
                }
                List<AbstractStr> actuals = evalArgs(intra, invoke);
                for (JMethod callee : targets) {
                    Set<ReadSummary> summaries = readSummaries.get(callee);
                    if (summaries == null) {
                        continue;
                    }
                    for (ReadSummary rs : summaries) {
                        AbstractStr inst = rs.keyTemplate().instantiate(actuals);
                        boolean hasDef = rs.hasFixedDefault()
                                || (rs.defaultParamIdx() >= 0 && rs.defaultParamIdx() < actuals.size());
                        String chainLoc = loc + " -> " + rs.sinkLocation();
                        if (!inst.isParam()) {
                            emitExpanded(reads, dedup, inst, rs.kind(), hasDef,
                                    chainLoc, primaryClass, line);
                        } else if (inDegree.getOrDefault(method, 0) == 0) {
                            StrVal projected = inst.toStrVal();
                            if (!projected.isTop()) {
                                emitRead(reads, dedup, projected.text(), projected,
                                        rs.kind(), hasDef, chainLoc, primaryClass, line);
                            }
                        }
                    }
                }
            }
        }
        return reads;
    }

    private static void emitExpanded(List<KeyRead> reads, Set<String> dedup,
                                     AbstractStr val, KeyRead.Kind kind, boolean hasDefault,
                                     String loc, String primaryClass, int line) {
        for (StrVal sv : val.expandStrVals()) {
            String keyText = sv.isConst() ? sv.value() : sv.text();
            emitRead(reads, dedup, keyText, sv, kind, hasDefault, loc, primaryClass, line);
        }
    }

    private static void emitRead(List<KeyRead> reads, Set<String> dedup,
                                 String keyText, StrVal pattern, KeyRead.Kind kind,
                                 boolean hasDefault, String loc, String primaryClass, int line) {
        String sig = kind + "|" + keyText + "|" + pattern + "|" + hasDefault + "|" + loc;
        if (dedup.add(sig)) {
            reads.add(new KeyRead(keyText, pattern, kind, hasDefault, loc, primaryClass, line));
        }
    }

    private static List<AbstractStr> evalArgs(IntraStringAnalysis intra, Invoke invoke) {
        List<Var> args = invoke.getInvokeExp().getArgs();
        List<AbstractStr> out = new ArrayList<>(args.size());
        for (Var arg : args) {
            out.add(intra.valueAt(invoke.getIndex(), arg));
        }
        return out;
    }

    /** 追踪同一方法内 {@code Foo.class} 字面量及 {@code Bindable.of(Foo.class)} 绑定的目标 JClass。 */
    private static Map<Var, JClass> scanBindableClasses(IR ir) {
        Map<Var, JClass> map = new HashMap<>();
        for (Stmt s : ir.getStmts()) {
            if (s instanceof AssignLiteral al && al.getRValue() instanceof ClassLiteral cl) {
                Type t = cl.getTypeValue();
                if (t instanceof ClassType ct && ct.getJClass() != null) {
                    map.put(al.getLValue(), ct.getJClass());
                }
            } else if (s instanceof Copy cp && map.containsKey(cp.getRValue())) {
                map.put(cp.getLValue(), map.get(cp.getRValue()));
            } else if (s instanceof Invoke inv && inv.getResult() != null
                    && !(inv.getInvokeExp() instanceof InvokeDynamic)) {
                MethodRef ref = inv.getInvokeExp().getMethodRef();
                if (ref != null && ref.getDeclaringClass().getName().endsWith("Bindable")
                        && ref.getName().equals("of") && inv.getInvokeExp().getArgCount() == 1) {
                    Var arg = inv.getInvokeExp().getArg(0);
                    JClass cls = resolveClassVar(arg, map);
                    if (cls != null) {
                        map.put(inv.getResult(), cls);
                    }
                }
            }
        }
        return map;
    }

    private static JClass resolveBinderTargetClass(Invoke invoke, Map<Var, JClass> boundClasses) {
        if (invoke.getInvokeExp().getArgCount() < 2) {
            return null;
        }
        Var targetArg = invoke.getInvokeExp().getArg(1);
        return resolveClassVar(targetArg, boundClasses);
    }

    private static JClass resolveClassVar(Var var, Map<Var, JClass> boundClasses) {
        if (var == null) {
            return null;
        }
        if (boundClasses.containsKey(var)) {
            return boundClasses.get(var);
        }
        if (var.isConst() && var.getConstValue() instanceof ClassLiteral cl
                && cl.getTypeValue() instanceof ClassType ct) {
            return ct.getJClass();
        }
        return null;
    }

    // =====================================================================
    // 5. 配置读取 Sink 分类
    // =====================================================================

    private record SinkCall(KeyRead.Kind kind, int keyArgIdx, boolean hasDefault, int defaultArgIdx) {
    }

    private SinkCall classifySink(Invoke invoke) {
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
        int argc = exp.getArgCount();
        List<Type> paramTypes = ref.getParameterTypes();

        if (owner.equals("java.lang.System")) {
            if (name.equals("getProperty")) {
                return new SinkCall(KeyRead.Kind.SYSTEM_PROPERTY, 0, argc >= 2, argc >= 2 ? 1 : -1);
            }
            if (name.equals("getenv") && argc == 1) {
                return new SinkCall(KeyRead.Kind.SYSTEM_ENV, 0, false, -1);
            }
        }
        if (owner.endsWith("Environment") || owner.endsWith("PropertyResolver")) {
            if (name.equals("getRequiredProperty")) {
                return new SinkCall(KeyRead.Kind.ENVIRONMENT, 0, false, -1);
            }
            if (name.equals("containsProperty")) {
                return new SinkCall(KeyRead.Kind.ENVIRONMENT, 0, true, -1);
            }
            if (name.equals("getProperty")) {
                // 区分 getProperty(String, Class) [无默认值] 与 getProperty(String, String) / getProperty(String, Class, T) [有默认值]
                boolean isTwoArgTyped = argc == 2
                        && paramTypes.size() == 2
                        && paramTypes.get(1).getName().equals("java.lang.Class");
                boolean hasDef = argc >= 3 || (argc == 2 && !isTwoArgTyped);
                int defIdx = argc >= 3 ? 2 : (hasDef ? 1 : -1);
                return new SinkCall(KeyRead.Kind.ENVIRONMENT, 0, hasDef, defIdx);
            }
        }
        if (owner.endsWith(".Binder") && (name.equals("bind") || name.equals("bindOrCreate"))) {
            boolean hasDef = name.equals("bindOrCreate");
            return new SinkCall(KeyRead.Kind.BINDER, 0, hasDef, -1);
        }
        if (owner.equals("java.util.Properties") && name.equals("getProperty")) {
            return new SinkCall(KeyRead.Kind.PROPERTIES, 0, argc >= 2, argc >= 2 ? 1 : -1);
        }
        if (customApis.contains(owner + "." + name)) {
            return new SinkCall(KeyRead.Kind.CUSTOM, 0, argc >= 2, argc >= 2 ? 1 : -1);
        }
        return null;
    }

    private static String formatLocation(JMethod method, Stmt stmt) {
        return method.getDeclaringClass().getName() + "#" + method.getName()
                + ":" + Math.max(stmt.getLineNumber(), 1);
    }
}
