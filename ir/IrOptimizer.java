package ir;

import java.util.*;

import static ir.IrInstruction.Op.*;

public class IrOptimizer {

    public void optimize(IrModule module) {
        ModulePasses extra = new ModulePasses();
        extra.localize(module);
        for (IrFunction function : module.getFunctions()) {
            if (!function.isDeclaration()) {
                simplify(function);
            }
        }
        extra.inline(module);
        extra.discardUnusedFunctions(module);
        extra.localize(module);
        // 内联引入了返回值栈槽和基本块，重新传播形参和返回值。
        for (IrFunction function : module.getFunctions()) {
            if (function.isDeclaration()) {
                continue;
            }
            simplify(function);
            if (function.getBlocks().size() > 1) {
                new GlobalOptimizer(function).run();
                // 移动后，原来分属不同块的读写和计算可能再次相邻。
                simplify(function);
            }
        }
        extra.finish(module);
    }

    private void simplify(IrFunction function) {
        Map<IrValue, IrValue> replacements = new HashMap<>();
        for (IrBasicBlock block : function.getBlocks()) {
            Map<IrValue, IrValue> memory = new HashMap<>();
            Map<String, IrValue> expressions = new HashMap<>();
            ListIterator<IrInstruction> iter = block.getInstructions().listIterator();

            while (iter.hasNext()) {
                IrInstruction inst = iter.next();
                replaceOperands(inst, replacements);
                List<IrValue> args = inst.getOperands();
                IrValue result = null;
                switch (inst.getOp()) {
                    case STORE:
                        // 两个数组形参可能指向同一元素，写入时要丢弃可能重叠的旧值。
                        IrValue address = args.get(1);
                        if (isStackObject(address)) {
                            // 两个不同 alloca 分配独立空间，给形参赋值时可保留其它形参的缓存。
                            memory.keySet().removeIf(key -> !isStackObject(key));
                        } else {
                            memory.clear();
                        }
                        memory.put(address, args.get(0));
                        break;
                    case CALL:
                        memory.clear();
                        break;
                    case LOAD:
                        result = memory.putIfAbsent(args.get(0), inst);
                        break;
                    case ALLOCA:
                    case RET:
                        break;
                    case BR:
                        if (!args.isEmpty() && args.get(0) instanceof IrConstant) {
                            int choice = ((IrConstant) args.get(0)).getValue() == 0 ? 1 : 0;
                            iter.set(new IrInstruction(IrType.VOID, null, BR, List.of(),
                                    List.of(inst.getTargets().get(choice)), null, null));
                        }
                        break;
                    default:
                        result = fold(inst);
                        if (result == null) {
                            // 操作数已替换为代表值。同一块内，相同表达式共享一个 DAG 结点。
                            result = expressions.putIfAbsent(expressionKey(inst), inst);
                        }
                }
                if (result != null) {
                    replacements.put(inst, result);
                    iter.remove();
                }
            }
        }

        // 基本块在列表里的顺序不一定是支配顺序，最后统一修正跨块引用。
        for (IrBasicBlock block : function.getBlocks()) {
            for (IrInstruction inst : block.getInstructions()) {
                replaceOperands(inst, replacements);
            }
        }
        removeUnreachable(function);
        removeDeadCode(function.getBlocks());
    }

    private boolean isStackObject(IrValue value) {
        return value instanceof IrInstruction && ((IrInstruction) value).getOp() == ALLOCA;
    }

    static void replaceOperands(IrInstruction inst, Map<IrValue, IrValue> replacements) {
        for (int i = 0; i < inst.getOperands().size(); i++) {
            IrValue value = inst.getOperands().get(i);
            while (replacements.containsKey(value)) {
                value = replacements.get(value);
            }
            inst.setOperand(i, value);
        }
    }

    static String expressionKey(IrInstruction inst) {
        List<String> inputs = new ArrayList<>();
        for (IrValue value : inst.getOperands()) {
            inputs.add(value.getType() + " " + value.asOperand());
        }
        if (inst.getOp() == ADD || inst.getOp() == MUL) {
            Collections.sort(inputs);
        }
        return inst.getOp() + "/" + inst.getPredicate() + "/" + inst.getType() + "/" + inputs;
    }

    private static boolean isConstant(IrValue value, int number) {
        return value instanceof IrConstant && ((IrConstant) value).getValue() == number;
    }

    static IrValue fold(IrInstruction inst) {
        List<IrValue> args = inst.getOperands();
        IrValue left = args.get(0);
        if (inst.getOp() == SELECT) {
            if (left instanceof IrConstant) return args.get(((IrConstant)left).getValue() != 0 ? 1 : 2);
            return args.get(1) == args.get(2) ? args.get(1) : null;
        }
        if (inst.getOp() == ZEXT || inst.getOp() == TRUNC) {
            if (left instanceof IrConstant) {
                return new IrConstant(inst.getType(), ((IrConstant) left).getValue());
            }
            return null;
        }
        if (inst.getOp() == GEP) {
            // 对标量指针偏移 0，地址和类型都没变。数组首元素指针的类型则不同。
            if (left.getType().equals(inst.getType()) && isConstant(args.get(args.size() - 1), 0)) {
                return left;
            }
            return null;
        }

        IrValue right = args.get(1);
        if (inst.getOp() == ICMP && left == right) {
            return new IrConstant(IrType.I1, compare(inst.getPredicate(), 0, 0) ? 1 : 0);
        }
        if (inst.getOp() == SUB && left instanceof IrInstruction) {
            IrInstruction sum = (IrInstruction) left;
            if (sum.getOp() == ADD) {
                if (sum.getOperands().get(0) == right) return sum.getOperands().get(1);
                if (sum.getOperands().get(1) == right) return sum.getOperands().get(0);
            }
        }
        if (isConstant(right, 0)) {
            if (inst.getOp() == ADD || inst.getOp() == SUB) {
                return left;
            }
            // 条件翻译常产生 (zext i1 到 i32) != 0，直接使用原来的布尔值即可。
            if (inst.getPredicate() == IrInstruction.Predicate.NE && left instanceof IrInstruction) {
                IrInstruction extend = (IrInstruction) left;
                if (extend.getOp() == ZEXT && IrType.I1.equals(extend.getOperands().get(0).getType())) {
                    return extend.getOperands().get(0);
                }
            }
        }
        if (isConstant(right, 1) && (inst.getOp() == MUL || inst.getOp() == SDIV || inst.getOp() == UDIV)) {
            return left;
        }
        if (inst.getOp() == MUL && (isConstant(left, 0) || isConstant(right, 0))
                || inst.getOp() == SUB && left == right
                || inst.getOp() == SREM && (isConstant(right, 1) || isConstant(right, -1))) {
            return new IrConstant(inst.getType(), 0);
        }
        if (inst.getOp() == ADD && isConstant(left, 0) || inst.getOp() == MUL && isConstant(left, 1)) {
            return right;
        }
        if (!(right instanceof IrConstant) || !(left instanceof IrConstant)) {
            return null;
        }
        int a = ((IrConstant) left).getValue();
        int b = ((IrConstant) right).getValue();
        Integer result = calculateInteger(inst, a, b, 0);
        return result == null ? null : new IrConstant(inst.getType(), result);
    }

    // 常量折叠与循环试算使用同一套整数语义。返回 null 表示本次不能提前求值。
    static Integer calculateInteger(IrInstruction inst, int a, int b, int c) {
        switch (inst.getOp()) {
            case ADD: return a + b;
            case SUB: return a - b;
            case MUL: return a * b;
            case AND: return a & b;
            case SHL: return a << b;
            case ASHR: return a >> b;
            case LSHR: return a >>> b;
            case SDIV: return b == 0 ? null : a / b;
            case SREM: return b == 0 ? null : a % b;
            case UDIV: return b == 0 ? null : Integer.divideUnsigned(a, b);
            case UREM: return b == 0 ? null : Integer.remainderUnsigned(a, b);
            case ICMP: return compare(inst.getPredicate(), a, b) ? 1 : 0;
            case ZEXT: case TRUNC: return a;
            case SELECT: return a != 0 ? b : c;
            default: return null;
        }
    }

    private static boolean compare(IrInstruction.Predicate predicate, int a, int b) {
        switch (predicate) {
            case EQ: return a == b;
            case NE: return a != b;
            case SLT: return a < b;
            case SLE: return a <= b;
            case SGT: return a > b;
            case SGE: return a >= b;
            case ULT: return Integer.compareUnsigned(a, b) < 0;
            case ULE: return Integer.compareUnsigned(a, b) <= 0;
            case UGT: return Integer.compareUnsigned(a, b) > 0;
            case UGE: return Integer.compareUnsigned(a, b) >= 0;
            default: throw new IllegalStateException("未知比较条件");
        }
    }

    private void removeUnreachable(IrFunction function) {
        Set<IrBasicBlock> reachable = new HashSet<>();
        Deque<IrBasicBlock> pending = new ArrayDeque<>();
        pending.add(function.getBlocks().get(0));
        while (!pending.isEmpty()) {
            IrBasicBlock block = pending.remove();
            if (reachable.add(block)) {
                for (IrInstruction inst : block.getInstructions()) {
                    pending.addAll(inst.getTargets());
                }
            }
        }
        function.getBlocks().removeIf(block -> !reachable.contains(block));
    }

    static void removeDeadCode(List<IrBasicBlock> blocks) {
        // 地址只作为 store 的目的地出现时，局部对象既没有被读取，也没有逃逸。
        Set<IrValue> observed = new HashSet<>();
        for (IrBasicBlock block : blocks) {
            for (IrInstruction inst : block.getInstructions()) {
                if (inst.getOp() == STORE) {
                    observed.add(inst.getOperands().get(0));
                } else {
                    observed.addAll(inst.getOperands());
                }
            }
        }
        Set<IrInstruction> live = new HashSet<>();
        Deque<IrInstruction> pending = new ArrayDeque<>();
        for (IrBasicBlock block : blocks) {
            for (IrInstruction inst : block.getInstructions()) {
                if (inst.getOp() == STORE) {
                    IrValue address = inst.getOperands().get(1);
                    if (address instanceof IrInstruction && ((IrInstruction) address).getOp() == ALLOCA
                            && !observed.contains(address)) {
                        continue;
                    }
                }
                if (inst.isTerminator() || inst.getOp() == CALL || inst.getOp() == STORE) {
                    pending.add(inst);
                }
            }
        }
        // 从有副作用的指令沿使用关系向前标记，一次就能删去整条无用计算链。
        while (!pending.isEmpty()) {
            IrInstruction inst = pending.remove();
            if (live.add(inst)) {
                for (IrValue operand : inst.getOperands()) {
                    if (operand instanceof IrInstruction) {
                        pending.add((IrInstruction) operand);
                    }
                }
            }
        }
        for (IrBasicBlock block : blocks) {
            block.getInstructions().removeIf(inst -> !live.contains(inst));
        }
    }

}
