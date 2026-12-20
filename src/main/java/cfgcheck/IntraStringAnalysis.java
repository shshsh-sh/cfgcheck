package cfgcheck;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import pascal.taie.ir.IR;
import pascal.taie.ir.exp.ArrayAccess;
import pascal.taie.ir.exp.IntLiteral;
import pascal.taie.ir.exp.InvokeDynamic;
import pascal.taie.ir.exp.InvokeExp;
import pascal.taie.ir.exp.InvokeInstanceExp;
import pascal.taie.ir.exp.Literal;
import pascal.taie.ir.exp.NewArray;
import pascal.taie.ir.exp.NewInstance;
import pascal.taie.ir.exp.NumberLiteral;
import pascal.taie.ir.exp.StringLiteral;
import pascal.taie.ir.exp.Var;
import pascal.taie.ir.proginfo.MethodRef;
import pascal.taie.ir.stmt.AssignLiteral;
import pascal.taie.ir.stmt.AssignStmt;
import pascal.taie.ir.stmt.Copy;
import pascal.taie.ir.stmt.If;
import pascal.taie.ir.stmt.Invoke;
import pascal.taie.ir.stmt.JumpStmt;
import pascal.taie.ir.stmt.LoadArray;
import pascal.taie.ir.stmt.LoadField;
import pascal.taie.ir.stmt.New;
import pascal.taie.ir.stmt.Return;
import pascal.taie.ir.stmt.Stmt;
import pascal.taie.ir.stmt.StoreArray;
import pascal.taie.ir.stmt.StoreField;
import pascal.taie.ir.stmt.Throw;
import pascal.taie.language.classes.JClass;
import pascal.taie.language.classes.JField;
import pascal.taie.language.classes.JMethod;

/**
 * 过程内字符串前向数据流分析引擎（Forward Abstract Interpretation over Tai-e IR）。
 *
 * <p>关键设计：
 * <ul>
 *   <li>未到达程序点以 {@link AbstractStr#bottom()} 为单位元（避免循环回边被未初始化 TOP 污染）；</li>
 *   <li>方法形式参数初始化为符号模板 {@code $i}（{@link AbstractStr#param(int)}），同时支撑常量传播与多态摘要合成；</li>
 *   <li>完整建模跨类静态常量（{@code ConstantValue} + {@code <clinit>} 推导）、Java 9+ {@code invokedynamic}
 *       字符串拼接、{@code StringBuilder}/{@code StringBuffer} 状态演化、{@code String.concat/valueOf}，
 *       以及通过字节码 varargs 数组传递参数的 {@code String.format}/{@code formatted}；</li>
 *   <li>支持注入过程间返回值摘要回调 {@code calleeReturnResolver}，无缝内联辅助拼键函数。</li>
 * </ul>
 */
public final class IntraStringAnalysis {

    private static final int MAX_ARRAY_TRACK_INDEX = 8;

    /** 程序点处的抽象状态：变量表 + 定长数组元素表 + StringBuilder 分配点指针集与堆抽象缓冲。 */
    static final class State {
        final Map<Var, AbstractStr> vars = new HashMap<>();
        final Map<Var, Map<Integer, AbstractStr>> arrays = new HashMap<>();
        final Map<Var, Set<Integer>> sbPts = new HashMap<>();
        final Map<Integer, AbstractStr> sbHeap = new HashMap<>();

        State copy() {
            State c = new State();
            c.vars.putAll(this.vars);
            for (Map.Entry<Var, Map<Integer, AbstractStr>> e : this.arrays.entrySet()) {
                c.arrays.put(e.getKey(), new HashMap<>(e.getValue()));
            }
            for (Map.Entry<Var, Set<Integer>> e : this.sbPts.entrySet()) {
                c.sbPts.put(e.getKey(), new LinkedHashSet<>(e.getValue()));
            }
            c.sbHeap.putAll(this.sbHeap);
            return c;
        }

        boolean mergeFrom(State incoming) {
            boolean changed = false;
            for (Map.Entry<Var, AbstractStr> e : incoming.vars.entrySet()) {
                AbstractStr prev = this.vars.get(e.getKey());
                AbstractStr merged = (prev == null) ? e.getValue() : prev.join(e.getValue());
                if (!Objects.equals(prev, merged)) {
                    this.vars.put(e.getKey(), merged);
                    changed = true;
                }
            }
            for (Map.Entry<Var, Map<Integer, AbstractStr>> e : incoming.arrays.entrySet()) {
                Map<Integer, AbstractStr> curArr = this.arrays.get(e.getKey());
                if (curArr == null) {
                    this.arrays.put(e.getKey(), new HashMap<>(e.getValue()));
                    changed = true;
                } else {
                    for (Map.Entry<Integer, AbstractStr> slot : e.getValue().entrySet()) {
                        AbstractStr prevSlot = curArr.get(slot.getKey());
                        AbstractStr mergedSlot = (prevSlot == null)
                                ? slot.getValue()
                                : prevSlot.join(slot.getValue());
                        if (!Objects.equals(prevSlot, mergedSlot)) {
                            curArr.put(slot.getKey(), mergedSlot);
                            changed = true;
                        }
                    }
                }
            }
            for (Map.Entry<Var, Set<Integer>> e : incoming.sbPts.entrySet()) {
                Set<Integer> curPts = this.sbPts.computeIfAbsent(e.getKey(), k -> new LinkedHashSet<>());
                if (curPts.addAll(e.getValue())) {
                    changed = true;
                }
            }
            for (Map.Entry<Integer, AbstractStr> e : incoming.sbHeap.entrySet()) {
                AbstractStr prev = this.sbHeap.get(e.getKey());
                AbstractStr merged = (prev == null) ? e.getValue() : prev.join(e.getValue());
                if (!Objects.equals(prev, merged)) {
                    this.sbHeap.put(e.getKey(), merged);
                    changed = true;
                }
            }
            return changed;
        }
    }

    private final IR ir;
    private final Map<JField, AbstractStr> staticFieldPool;
    private final Function<Invoke, AbstractStr> calleeReturnResolver;
    private final Map<Integer, State> inStates = new HashMap<>();
    private AbstractStr returnSummary = AbstractStr.bottom();

    public IntraStringAnalysis(IR ir,
                               Map<JField, AbstractStr> staticFieldPool,
                               Function<Invoke, AbstractStr> calleeReturnResolver) {
        this.ir = ir;
        this.staticFieldPool = staticFieldPool == null ? Map.of() : staticFieldPool;
        this.calleeReturnResolver = calleeReturnResolver == null ? (inv -> null) : calleeReturnResolver;
        solve();
    }

    /** 预扫描所有应用类的 {@code ConstantValue} 与 {@code <clinit>}，收集跨类静态常量字段表。 */
    public static Map<JField, AbstractStr> collectStaticFields(List<JClass> appClasses) {
        Map<JField, AbstractStr> pool = new HashMap<>();
        for (JClass clazz : appClasses) {
            for (JField field : clazz.getDeclaredFields()) {
                if (field.isStatic() && field.getConstantValue() instanceof StringLiteral sl) {
                    pool.put(field, AbstractStr.of(sl.getString()));
                }
            }
        }
        // 第二遍：分析 <clinit> 捕获如 static final String PREFIX = BASE + ".db" 的计算型静态常量
        for (JClass clazz : appClasses) {
            JMethod clinit = clazz.getClinit();
            if (clinit == null || clinit.getIR() == null) {
                continue;
            }
            IR clinitIr = clinit.getIR();
            IntraStringAnalysis analysis = new IntraStringAnalysis(clinitIr, pool, null);
            Map<JField, AbstractStr> writes = new HashMap<>();
            Map<JField, Integer> writeCount = new HashMap<>();
            for (Stmt s : clinitIr.getStmts()) {
                if (s instanceof StoreField sf && sf.isStatic()) {
                    JField target = sf.getFieldRef().resolveNullable();
                    if (target != null
                            && pascal.taie.language.classes.Modifier.hasFinal(target.getModifiers())
                            && !pool.containsKey(target)) {
                        AbstractStr val = analysis.valueAt(s.getIndex(), sf.getRValue());
                        writes.merge(target, val, AbstractStr::join);
                        writeCount.merge(target, 1, Integer::sum);
                    }
                }
            }
            for (Map.Entry<JField, AbstractStr> e : writes.entrySet()) {
                if (writeCount.getOrDefault(e.getKey(), 0) >= 1 && !e.getValue().isBottom()) {
                    pool.put(e.getKey(), e.getValue());
                }
            }
        }
        return pool;
    }

    /** 查询语句 {@code stmtIndex} 执行前变量 {@code var} 的抽象字符串值。 */
    public AbstractStr valueAt(int stmtIndex, Var var) {
        return evalVar(inStates.get(stmtIndex), var);
    }

    /** 获取当前方法所有返回路径汇合后的返回值抽象摘要。 */
    public AbstractStr returnSummary() {
        return returnSummary;
    }

    private void solve() {
        List<Stmt> stmts = ir.getStmts();
        if (stmts.isEmpty()) {
            return;
        }
        State entry = new State();
        List<Var> params = ir.getParams();
        for (int i = 0; i < params.size(); i++) {
            Var p = params.get(i);
            if (p != null) {
                entry.vars.put(p, AbstractStr.param(i));
            }
        }
        if (ir.getThis() != null) {
            entry.vars.put(ir.getThis(), AbstractStr.top());
        }

        inStates.put(0, entry);
        Deque<Integer> worklist = new ArrayDeque<>();
        Set<Integer> inQueue = new LinkedHashSet<>();
        worklist.add(0);
        inQueue.add(0);

        AbstractStr retAcc = AbstractStr.bottom();
        boolean sawReturnValue = false;

        while (!worklist.isEmpty()) {
            int idx = worklist.poll();
            inQueue.remove(idx);
            Stmt stmt = stmts.get(idx);
            State in = inStates.get(idx);
            State out = transfer(stmt, in);

            if (stmt instanceof Return ret && ret.getValue() != null) {
                sawReturnValue = true;
                retAcc = retAcc.join(evalVar(in, ret.getValue()));
            }

            for (int succ : successors(stmt, idx, stmts.size())) {
                State target = inStates.get(succ);
                if (target == null) {
                    inStates.put(succ, out.copy());
                    if (inQueue.add(succ)) {
                        worklist.add(succ);
                    }
                } else if (target.mergeFrom(out)) {
                    if (inQueue.add(succ)) {
                        worklist.add(succ);
                    }
                }
            }
        }
        this.returnSummary = sawReturnValue ? retAcc : AbstractStr.bottom();
    }

    private static List<Integer> successors(Stmt stmt, int index, int total) {
        List<Integer> succs = new ArrayList<>(2);
        int next = index + 1;
        if (stmt instanceof If ifStmt) {
            addValid(succs, ifStmt.getTarget().getIndex(), total);
            if (stmt.canFallThrough()) {
                addValid(succs, next, total);
            }
            return succs;
        }
        if (stmt instanceof JumpStmt jump) {
            for (Stmt target : jump.getTargets()) {
                addValid(succs, target.getIndex(), total);
            }
            if (stmt.canFallThrough()) {
                addValid(succs, next, total);
            }
            return succs;
        }
        if (stmt instanceof Return || stmt instanceof Throw) {
            return succs;
        }
        addValid(succs, next, total);
        return succs;
    }

    private static void addValid(List<Integer> list, int idx, int total) {
        if (idx >= 0 && idx < total) {
            list.add(idx);
        }
    }

    private State transfer(Stmt stmt, State in) {
        State out = in.copy();
        if (stmt instanceof AssignLiteral assign) {
            Var lhs = assign.getLValue();
            if (lhs != null) {
                out.vars.put(lhs, evalLiteral(assign.getRValue(), lhs));
            }
        } else if (stmt instanceof Copy copy) {
            out.vars.put(copy.getLValue(), evalVar(in, copy.getRValue()));
            Map<Integer, AbstractStr> arr = in.arrays.get(copy.getRValue());
            if (arr != null) {
                out.arrays.put(copy.getLValue(), new HashMap<>(arr));
            }
            Set<Integer> pts = in.sbPts.get(copy.getRValue());
            if (pts != null) {
                out.sbPts.put(copy.getLValue(), new LinkedHashSet<>(pts));
            }
        } else if (stmt instanceof New newStmt) {
            Var lhs = newStmt.getLValue();
            if (newStmt.getRValue() instanceof NewInstance ni && isStringBuilderType(ni.getType().getName())) {
                int allocId = newStmt.getIndex();
                out.sbPts.put(lhs, new LinkedHashSet<>(Set.of(allocId)));
                out.sbHeap.put(allocId, AbstractStr.of(""));
                out.vars.put(lhs, AbstractStr.of(""));
            } else if (newStmt.getRValue() instanceof NewArray) {
                out.arrays.put(lhs, new HashMap<>());
                out.vars.put(lhs, AbstractStr.top());
            } else {
                out.vars.put(lhs, AbstractStr.top());
            }
        } else if (stmt instanceof StoreArray storeArr) {
            ArrayAccess access = storeArr.getArrayAccess();
            Integer constIdx = constInt(in, access.getIndex());
            if (constIdx != null && constIdx >= 0 && constIdx < MAX_ARRAY_TRACK_INDEX) {
                out.arrays.computeIfAbsent(access.getBase(), k -> new HashMap<>())
                        .put(constIdx, evalVar(in, storeArr.getRValue()));
            }
        } else if (stmt instanceof LoadArray loadArr) {
            ArrayAccess access = loadArr.getArrayAccess();
            Integer constIdx = constInt(in, access.getIndex());
            Map<Integer, AbstractStr> slots = in.arrays.get(access.getBase());
            if (constIdx != null && slots != null && slots.containsKey(constIdx)) {
                out.vars.put(loadArr.getLValue(), slots.get(constIdx));
            } else {
                out.vars.put(loadArr.getLValue(), AbstractStr.top());
            }
        } else if (stmt instanceof LoadField loadField) {
            JField field = loadField.getFieldAccess().getFieldRef().resolveNullable();
            AbstractStr known = field != null ? staticFieldPool.get(field) : null;
            if (known != null) {
                out.vars.put(loadField.getLValue(), known);
            } else if (field != null && field.getConstantValue() instanceof StringLiteral sl) {
                out.vars.put(loadField.getLValue(), AbstractStr.of(sl.getString()));
            } else {
                out.vars.put(loadField.getLValue(), AbstractStr.top());
            }
        } else if (stmt instanceof Invoke invoke) {
            transferInvoke(invoke, in, out);
        } else if (stmt instanceof AssignStmt<?, ?> assign && assign.getLValue() instanceof Var lhs) {
            out.vars.put(lhs, AbstractStr.top());
        }
        return out;
    }

    private void transferInvoke(Invoke invoke, State in, State out) {
        InvokeExp exp = invoke.getInvokeExp();
        if (exp instanceof InvokeDynamic indy) {
            if (invoke.getResult() != null) {
                out.vars.put(invoke.getResult(), evalIndy(indy, in));
            }
            return;
        }
        MethodRef ref = exp.getMethodRef();
        if (ref == null) {
            if (invoke.getResult() != null) {
                out.vars.put(invoke.getResult(), AbstractStr.top());
            }
            return;
        }
        String owner = ref.getDeclaringClass().getName();
        String name = ref.getName();
        List<Var> args = exp.getArgs();

        // StringBuilder / StringBuffer 状态演化建模（基于分配点别名集同步更新所有指向同一缓冲对象的引用）
        if (isStringBuilderType(owner) && exp instanceof InvokeInstanceExp inst) {
            Var base = inst.getBase();
            Set<Integer> pts = in.sbPts.get(base);
            if (name.equals("<init>")) {
                AbstractStr init = args.isEmpty() ? AbstractStr.of("") : evalVar(in, args.get(0));
                if (pts != null && !pts.isEmpty()) {
                    for (int id : pts) {
                        out.sbHeap.put(id, pts.size() == 1
                                ? init
                                : out.sbHeap.getOrDefault(id, AbstractStr.bottom()).join(init));
                    }
                }
                out.vars.put(base, init);
                return;
            }
            if (name.equals("append") && args.size() == 1) {
                AbstractStr argVal = evalVar(in, args.get(0));
                if (pts != null && !pts.isEmpty()) {
                    AbstractStr joinedUpdated = AbstractStr.bottom();
                    for (int id : pts) {
                        AbstractStr cur = in.sbHeap.getOrDefault(id, AbstractStr.top());
                        AbstractStr next = AbstractStr.concat(cur, argVal);
                        out.sbHeap.put(id, pts.size() == 1 ? next : cur.join(next));
                        joinedUpdated = joinedUpdated.join(out.sbHeap.get(id));
                    }
                    out.vars.put(base, joinedUpdated);
                    if (invoke.getResult() != null) {
                        out.sbPts.put(invoke.getResult(), new LinkedHashSet<>(pts));
                        out.vars.put(invoke.getResult(), joinedUpdated);
                    }
                } else {
                    AbstractStr updated = AbstractStr.concat(evalVar(in, base), argVal);
                    out.vars.put(base, updated);
                    if (invoke.getResult() != null) {
                        out.vars.put(invoke.getResult(), updated);
                    }
                }
                return;
            }
            if (name.equals("toString")) {
                if (invoke.getResult() != null) {
                    if (pts != null && !pts.isEmpty()) {
                        AbstractStr res = AbstractStr.bottom();
                        for (int id : pts) {
                            res = res.join(in.sbHeap.getOrDefault(id, AbstractStr.top()));
                        }
                        out.vars.put(invoke.getResult(), res);
                    } else {
                        out.vars.put(invoke.getResult(), evalVar(in, base));
                    }
                }
                return;
            }
        }

        AbstractStr result = evalStandardOrCustomCall(invoke, owner, name, args, exp, in);
        if (invoke.getResult() != null) {
            out.vars.put(invoke.getResult(), result);
        }
    }

    private AbstractStr evalStandardOrCustomCall(Invoke invoke, String owner, String name,
                                                 List<Var> args, InvokeExp exp, State in) {
        if (owner.equals("java.lang.String")) {
            if (name.equals("valueOf") && args.size() == 1) {
                return evalVar(in, args.get(0));
            }
            if (name.equals("concat") && exp instanceof InvokeInstanceExp inst && args.size() == 1) {
                return AbstractStr.concat(evalVar(in, inst.getBase()), evalVar(in, args.get(0)));
            }
            if ((name.equals("trim") || name.equals("strip"))
                    && exp instanceof InvokeInstanceExp inst && args.isEmpty()) {
                AbstractStr base = evalVar(in, inst.getBase());
                if (base.isConstSet()) {
                    Set<String> trimmed = new LinkedHashSet<>();
                    base.consts().forEach(s -> trimmed.add(s.strip()));
                    return AbstractStr.ofSet(trimmed);
                }
            }
            if (name.equals("toLowerCase") && exp instanceof InvokeInstanceExp inst && args.isEmpty()) {
                AbstractStr base = evalVar(in, inst.getBase());
                if (base.isConstSet()) {
                    Set<String> lowered = new LinkedHashSet<>();
                    base.consts().forEach(s -> lowered.add(s.toLowerCase()));
                    return AbstractStr.ofSet(lowered);
                }
            }
            if (name.equals("format") && args.size() >= 2) {
                // String.format(fmt, Object[]) 或 String.format(Locale, fmt, Object[])
                int fmtPos = args.size() == 3 ? 1 : 0;
                return evalFormat(evalVar(in, args.get(fmtPos)), args.get(fmtPos + 1), in);
            }
            if (name.equals("formatted") && exp instanceof InvokeInstanceExp inst && args.size() == 1) {
                return evalFormat(evalVar(in, inst.getBase()), args.get(0), in);
            }
        }
        if (owner.equals("java.util.Objects") && name.equals("toString") && args.size() == 1) {
            return evalVar(in, args.get(0));
        }

        // 查询过程间返回值摘要（例如辅助拼键方法 keyOf("timeout") -> "app.timeout"）
        AbstractStr resolved = calleeReturnResolver.apply(invoke);
        if (resolved != null && !resolved.isBottom()) {
            return resolved;
        }
        return AbstractStr.top();
    }

    /**
     * 解析字节码中的 {@code String.format(fmt, varargsArray)}：
     * 若所有占位符参数已知，精确计算字符串；若部分参数未知，按占位符切分并拼接为精确通配模式（如 {@code db.*.url}）。
     */
    private AbstractStr evalFormat(AbstractStr fmtVal, Var arrayVar, State in) {
        if (!fmtVal.isConstSet() || fmtVal.consts().size() != 1) {
            return AbstractStr.top();
        }
        String fmt = fmtVal.consts().iterator().next();
        Map<Integer, AbstractStr> slots = in.arrays.get(arrayVar);
        AbstractStr acc = AbstractStr.of("");
        StringBuilder lit = new StringBuilder();
        int slotIdx = 0;
        for (int i = 0; i < fmt.length(); i++) {
            char c = fmt.charAt(i);
            if (c == '%' && i + 1 < fmt.length()) {
                char spec = fmt.charAt(i + 1);
                if (spec == '%') {
                    lit.append('%');
                    i++;
                    continue;
                }
                if (spec == 's' || spec == 'd') {
                    acc = AbstractStr.concat(acc, AbstractStr.of(lit.toString()));
                    lit.setLength(0);
                    AbstractStr arg = (slots != null && slots.containsKey(slotIdx))
                            ? slots.get(slotIdx)
                            : AbstractStr.top();
                    slotIdx++;
                    acc = AbstractStr.concat(acc, arg);
                    i++;
                    continue;
                }
                return AbstractStr.top();
            }
            lit.append(c);
        }
        return AbstractStr.concat(acc, AbstractStr.of(lit.toString()));
    }

    private AbstractStr evalIndy(InvokeDynamic indy, State in) {
        String name = indy.getMethodName();
        List<Var> args = indy.getArgs();
        List<Literal> bootArgs = indy.getBootstrapArgs();
        if (name.equals("makeConcat")) {
            AbstractStr acc = AbstractStr.of("");
            for (Var arg : args) {
                acc = AbstractStr.concat(acc, evalVar(in, arg));
            }
            return acc;
        }
        if (!name.equals("makeConcatWithConstants") || bootArgs.isEmpty()
                || !(bootArgs.get(0) instanceof StringLiteral recipe)) {
            return AbstractStr.top();
        }
        List<String> constants = new ArrayList<>(bootArgs.size());
        for (int i = 1; i < bootArgs.size(); i++) {
            if (bootArgs.get(i) instanceof StringLiteral sl) {
                constants.add(sl.getString());
            } else {
                constants.add(bootArgs.get(i).toString());
            }
        }
        String text = recipe.getString();
        AbstractStr acc = AbstractStr.of("");
        StringBuilder literal = new StringBuilder();
        int argIndex = 0;
        int constIndex = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\u0001') {
                acc = AbstractStr.concat(acc, AbstractStr.of(literal.toString()));
                literal.setLength(0);
                if (argIndex >= args.size()) {
                    return AbstractStr.top();
                }
                acc = AbstractStr.concat(acc, evalVar(in, args.get(argIndex++)));
            } else if (c == '\u0002') {
                acc = AbstractStr.concat(acc, AbstractStr.of(literal.toString()));
                literal.setLength(0);
                String k = constIndex < constants.size() ? constants.get(constIndex++) : "";
                acc = AbstractStr.concat(acc, AbstractStr.of(k));
            } else {
                literal.append(c);
            }
        }
        return AbstractStr.concat(acc, AbstractStr.of(literal.toString()));
    }

    private static AbstractStr evalLiteral(Literal lit, Var lhs) {
        if (lit instanceof StringLiteral sl) {
            return AbstractStr.of(sl.getString());
        }
        if (lit instanceof IntLiteral il && lhs.getType() != null) {
            String tn = lhs.getType().getName();
            if (tn.equals("boolean")) {
                return AbstractStr.of(il.getValue() != 0 ? "true" : "false");
            }
            if (tn.equals("char")) {
                return AbstractStr.of(String.valueOf((char) il.getValue()));
            }
            return AbstractStr.of(String.valueOf(il.getValue()));
        }
        if (lit instanceof NumberLiteral nl) {
            return AbstractStr.of(nl.toString());
        }
        return AbstractStr.top();
    }

    private static Integer constInt(State in, Var v) {
        if (v == null) {
            return null;
        }
        if (v.isConst() && v.getConstValue() instanceof IntLiteral il) {
            return il.getValue();
        }
        if (in != null) {
            AbstractStr s = in.vars.get(v);
            if (s != null && s.isConstSet() && s.consts().size() == 1) {
                try {
                    return Integer.parseInt(s.consts().iterator().next());
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
        }
        return null;
    }

    private static AbstractStr evalVar(State state, Var var) {
        if (var == null) {
            return AbstractStr.top();
        }
        if (var.isConst()) {
            Literal c = var.getConstValue();
            if (c instanceof StringLiteral sl) {
                return AbstractStr.of(sl.getString());
            }
            if (c instanceof IntLiteral il) {
                String tn = var.getType() != null ? var.getType().getName() : "";
                if (tn.equals("boolean")) {
                    return AbstractStr.of(il.getValue() != 0 ? "true" : "false");
                }
                return AbstractStr.of(String.valueOf(il.getValue()));
            }
            if (c instanceof NumberLiteral nl) {
                return AbstractStr.of(nl.toString());
            }
        }
        if (state == null) {
            return AbstractStr.bottom();
        }
        AbstractStr v = state.vars.get(var);
        return v == null ? AbstractStr.top() : v;
    }

    private static boolean isStringBuilderType(String className) {
        return "java.lang.StringBuilder".equals(className)
                || "java.lang.StringBuffer".equals(className);
    }
}
