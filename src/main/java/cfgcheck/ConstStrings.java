package cfgcheck;

import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import pascal.taie.ir.IR;
import pascal.taie.ir.exp.InvokeDynamic;
import pascal.taie.ir.exp.InvokeExp;
import pascal.taie.ir.exp.Literal;
import pascal.taie.ir.exp.StringLiteral;
import pascal.taie.ir.exp.Var;
import pascal.taie.ir.proginfo.MethodRef;
import pascal.taie.ir.stmt.AssignLiteral;
import pascal.taie.ir.stmt.AssignStmt;
import pascal.taie.ir.stmt.Copy;
import pascal.taie.ir.stmt.If;
import pascal.taie.ir.stmt.Invoke;
import pascal.taie.ir.stmt.JumpStmt;
import pascal.taie.ir.stmt.LoadField;
import pascal.taie.ir.stmt.Return;
import pascal.taie.ir.stmt.Stmt;
import pascal.taie.ir.stmt.Throw;
import pascal.taie.language.classes.JField;

/**
 * 过程内字符串常量传播（前向 may 数据流）。
 *
 * <p>状态是 {@code Var -> StrVal}，在 IR 的语句序列上做 worklist 迭代。
 * 只关心字符串：字面量、拷贝、静态常量域、{@code String.valueOf}、
 * {@code String.format}（全常量时），以及 Java 9+ 的 {@code invokedynamic}
 * 字符串拼接（{@code StringConcatFactory}）。
 *
 * <p>格的高度有限（{@link StrVal} 最多一个通配段），所以一定收敛。
 */
public final class ConstStrings {

    private final IR ir;

    /** 每条语句入口处的抽象状态（stmt index -> Var -> StrVal）。 */
    private final Map<Integer, Map<Var, StrVal>> in = new HashMap<>();

    public ConstStrings(IR ir) {
        this.ir = ir;
        run();
    }

    /** 语句执行前，变量 var 的抽象值；不知道时返回 BOTTOM。 */
    public StrVal valueAt(int stmtIndex, Var var) {
        if (var == null) {
            return StrVal.top();
        }
        if (var.isConst() && var.getConstValue() instanceof StringLiteral sl) {
            return StrVal.of(sl.getString());
        }
        Map<Var, StrVal> state = in.get(stmtIndex);
        if (state == null) {
            return StrVal.top();
        }
        StrVal v = state.get(var);
        return v == null ? StrVal.top() : v;
    }

    // ------------------------------------------------------------------

    private void run() {
        List<Stmt> stmts = ir.getStmts();
        if (stmts.isEmpty()) {
            return;
        }
        Deque<Integer> work = new ArrayDeque<>();
        in.put(0, new HashMap<>());
        work.add(0);
        int guard = 0;
        while (!work.isEmpty() && guard++ < 200_000) {
            int index = work.poll();
            Stmt stmt = stmts.get(index);
            Map<Var, StrVal> out = transfer(stmt, in.get(index));
            for (int succ : successors(stmt, index)) {
                if (succ < 0 || succ >= stmts.size()) {
                    continue;
                }
                Map<Var, StrVal> target = in.get(succ);
                if (target == null) {
                    in.put(succ, new HashMap<>(out));
                    work.add(succ);
                } else if (merge(target, out)) {
                    work.add(succ);
                }
            }
        }
    }

    private List<Integer> successors(Stmt stmt, int index) {
        List<Integer> result = new ArrayList<>();
        int next = index + 1;
        if (stmt instanceof If ifStmt) {
            result.add(ifStmt.getTarget().getIndex());
            if (stmt.canFallThrough() && next < ir.getStmts().size()) {
                result.add(next);
            }
            return result;
        }
        if (stmt instanceof JumpStmt jump) {
            for (Stmt target : jump.getTargets()) {
                result.add(target.getIndex());
            }
            if (stmt.canFallThrough() && next < ir.getStmts().size()) {
                result.add(next);
            }
            return result;
        }
        if (stmt instanceof Return || stmt instanceof Throw) {
            return result;
        }
        if (next < ir.getStmts().size()) {
            result.add(next);
        }
        return result;
    }

    /**
     * 状态里"缺席"表示 TOP（不知道）。所以合并时：
     * 只在两边的状态里都出现过的变量才可能保留，否则升到 TOP（删掉）。
     */
    private static boolean merge(Map<Var, StrVal> target, Map<Var, StrVal> out) {
        boolean changed = false;
        for (var it = target.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Var, StrVal> e = it.next();
            if (!out.containsKey(e.getKey())) {
                it.remove();
                changed = true;
            }
        }
        for (Map.Entry<Var, StrVal> e : out.entrySet()) {
            StrVal cur = target.get(e.getKey());
            if (cur == null) {
                continue;
            }
            StrVal merged = cur.join(e.getValue());
            if (!merged.equals(cur)) {
                target.put(e.getKey(), merged);
                changed = true;
            }
        }
        return changed;
    }

    private Map<Var, StrVal> transfer(Stmt stmt, Map<Var, StrVal> in) {
        Map<Var, StrVal> out = new HashMap<>(in);
        if (stmt instanceof AssignLiteral assign) {
            if (assign.getRValue() instanceof StringLiteral sl) {
                out.put(assign.getLValue(), StrVal.of(sl.getString()));
            } else if (assign.getLValue() != null) {
                out.remove(assign.getLValue());
            }
        } else if (stmt instanceof Copy copy) {
            StrVal v = valueIn(in, copy.getRValue());
            if (v != null && !v.isTop() && !v.isBottom()) {
                out.put(copy.getLValue(), v);
            } else {
                out.remove(copy.getLValue());
            }
        } else if (stmt instanceof LoadField loadField) {
            JField field = loadField.getFieldAccess().getFieldRef().resolveNullable();
            if (field != null && field.getConstantValue() instanceof StringLiteral sl) {
                out.put(loadField.getLValue(), StrVal.of(sl.getString()));
            } else {
                out.remove(loadField.getLValue());
            }
        } else if (stmt instanceof Invoke invoke) {
            StrVal v = evalInvoke(invoke, in);
            Var result = invoke.getResult();
            if (result != null) {
                if (v != null && !v.isTop() && !v.isBottom()) {
                    out.put(result, v);
                } else {
                    out.remove(result);
                }
            }
        } else if (stmt instanceof AssignStmt<?, ?> assign && assign.getLValue() instanceof Var lhs) {
            out.remove(lhs);
        }
        return out;
    }

    private StrVal evalInvoke(Invoke invoke, Map<Var, StrVal> in) {
        InvokeExp exp = invoke.getInvokeExp();
        if (exp instanceof InvokeDynamic indy) {
            return evalIndy(indy, in);
        }
        MethodRef ref = exp.getMethodRef();
        if (ref == null) {
            return StrVal.top();
        }
        String owner = ref.getDeclaringClass().getName();
        String name = ref.getName();
        List<Var> args = exp.getArgs();
        if (owner.equals("java.lang.String")) {
            if (name.equals("valueOf") && args.size() == 1) {
                return valueIn(in, args.get(0));
            }
            if (name.equals("format") && !args.isEmpty()) {
                StrVal fmt = valueIn(in, args.get(0));
                if (fmt != null && fmt.isConst()) {
                    Object[] rest = new Object[args.size() - 1];
                    for (int i = 1; i < args.size(); i++) {
                        StrVal a = valueIn(in, args.get(i));
                        if (a == null || !a.isConst()) {
                            return StrVal.top();
                        }
                        rest[i - 1] = a.value();
                    }
                    try {
                        return StrVal.of(String.format(fmt.value(), rest));
                    } catch (RuntimeException e) {
                        return StrVal.top();
                    }
                }
            }
        }
        return StrVal.top();
    }

    /** Java 9+ 的字符串拼接：StringConcatFactory.makeConcatWithConstants。 */
    private StrVal evalIndy(InvokeDynamic indy, Map<Var, StrVal> in) {
        String name = indy.getMethodName();
        List<Var> args = indy.getArgs();
        List<Literal> bootArgs = indy.getBootstrapArgs();
        if (name.equals("makeConcat")) {
            StrVal acc = StrVal.of("");
            for (Var arg : args) {
                acc = StrVal.concat(acc, valueIn(in, arg));
            }
            return acc;
        }
        if (!name.equals("makeConcatWithConstants") || bootArgs.isEmpty()
                || !(bootArgs.get(0) instanceof StringLiteral recipe)) {
            return StrVal.top();
        }
        List<String> constants = new ArrayList<>();
        for (int i = 1; i < bootArgs.size(); i++) {
            if (bootArgs.get(i) instanceof StringLiteral sl) {
                constants.add(sl.getString());
            } else {
                constants.add(bootArgs.get(i).toString());
            }
        }
        String text = recipe.getString();
        StrVal acc = StrVal.of("");
        StringBuilder literal = new StringBuilder();
        int argIndex = 0;
        int constIndex = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\u0001') {
                acc = StrVal.concat(acc, StrVal.of(literal.toString()));
                literal.setLength(0);
                if (argIndex >= args.size()) {
                    return StrVal.top();
                }
                acc = StrVal.concat(acc, valueIn(in, args.get(argIndex++)));
            } else if (c == '\u0002') {
                acc = StrVal.concat(acc, StrVal.of(literal.toString()));
                literal.setLength(0);
                String k = constIndex < constants.size() ? constants.get(constIndex++) : "";
                acc = StrVal.concat(acc, StrVal.of(k));
            } else {
                literal.append(c);
            }
        }
        acc = StrVal.concat(acc, StrVal.of(literal.toString()));
        return acc;
    }

    private static StrVal valueIn(Map<Var, StrVal> in, Var var) {
        if (var == null) {
            return StrVal.top();
        }
        if (var.isConst() && var.getConstValue() instanceof StringLiteral sl) {
            return StrVal.of(sl.getString());
        }
        StrVal v = in.get(var);
        return v == null ? StrVal.top() : v;
    }
}
