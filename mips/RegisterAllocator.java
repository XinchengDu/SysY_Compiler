package mips;

import ir.*;
import java.util.*;

import static ir.IrInstruction.Op.*;

class RegisterAllocator {
    // $t0～$t2 留给指令选择；其余临时寄存器优先，不够时再使用被调用者保存寄存器。
    private static final List<String> TEMP = List.of("$t3", "$t4", "$t5", "$t6", "$t7", "$t8", "$t9");
    private static final List<String> SAVED = List.of("$s0", "$s1", "$s2", "$s3", "$s4", "$s5", "$s6", "$s7");

    private final Set<IrValue> locals = new HashSet<>();
    private final Set<IrValue> parameters = new HashSet<>();
    private final Map<IrValue, Set<IrValue>> conflicts = new LinkedHashMap<>();
    private final Set<IrValue> acrossCall = new HashSet<>();
    private final Map<IrValue, Long> references = new HashMap<>();
    private final Map<IrValue, Map<IrValue, Long>> copies = new LinkedHashMap<>();
    private final Map<IrValue, String> registers = new HashMap<>();

    RegisterAllocator(IrFunction function) {
        parameters.addAll(function.getParameters());
        findLocalScalars(function);
        Map<IrBasicBlock, Set<IrValue>> liveIn = new HashMap<>();
        Map<IrBasicBlock, Set<IrValue>> uses = new HashMap<>();
        Map<IrBasicBlock, Set<IrValue>> defs = new HashMap<>();
        List<IrBasicBlock> blocks = function.getBlocks();
        Map<IrBasicBlock, Integer> depth = ControlFlow.loopDepths(function);
        for (IrBasicBlock block : blocks) {
            long weight = 1L << (3 * Math.min(depth.get(block), 5));
            Set<IrValue> use = new LinkedHashSet<>();
            Set<IrValue> def = new LinkedHashSet<>();
            for (IrInstruction inst : block.getInstructions()) {
                // phi 消除后形如“写入边上的槽，再读取快照”。为这些复制关系记录首选颜色。
                List<IrValue> args = inst.getOperands();
                if (inst.getOp() == STORE && locals.contains(args.get(1))) {
                    prefer(args.get(0), args.get(1), weight);
                } else if (inst.getOp() == LOAD && locals.contains(args.get(0))) {
                    prefer(inst, args.get(0), weight);
                }
                for (IrValue value : inputs(inst)) {
                    references.merge(value, weight, Long::sum);
                    if (!def.contains(value)) {
                        use.add(value);
                    }
                }
                IrValue result = definition(inst);
                if (result != null) {
                    references.merge(result, weight, Long::sum);
                    def.add(result);
                    conflicts.putIfAbsent(result, new HashSet<>());
                }
            }
            uses.put(block, use);
            defs.put(block, def);
            liveIn.put(block, new HashSet<>());
        }

        // IN = USE ∪ (OUT - DEF)。循环的回边可能把值带回前面的块，须迭代至稳定。
        boolean changed;
        do {
            changed = false;
            for (int i = blocks.size() - 1; i >= 0; i--) {
                IrBasicBlock block = blocks.get(i);
                Set<IrValue> in = liveOut(block, liveIn);
                in.removeAll(defs.get(block));
                in.addAll(uses.get(block));
                changed |= liveIn.get(block).addAll(in);
            }
        } while (changed);

        for (IrBasicBlock block : blocks) {
            // 从块尾向前走。写入新值时，后面仍要用的其它值不能占同一寄存器。
            Set<IrValue> live = liveOut(block, liveIn);
            List<IrInstruction> instructions = block.getInstructions();
            for (int i = instructions.size() - 1; i >= 0; i--) {
                IrInstruction inst = instructions.get(i);
                IrValue result = definition(inst);
                if (result != null) {
                    live.remove(result);
                    // 标量槽读写在寄存器中就是复制，此刻源和目标的值相同。
                    // 以后若其中一个被改写，另一个还活跃，那次定义仍会建立冲突。
                    IrValue source = null;
                    if (inst.getOp() == STORE || inst.getOp() == LOAD && locals.contains(inst.getOperands().get(0))) {
                        source = inst.getOperands().get(0);
                    }
                    for (IrValue other : live) {
                        if (other == source) continue;
                        conflicts.get(result).add(other);
                        conflicts.computeIfAbsent(other, key -> new HashSet<>()).add(result);
                    }
                }
                if (inst.getOp() == CALL && !inst.getCallee().isDeclaration()) {
                    // 已移除调用返回值，此时 live 中的值需要从调用前一直保留到返回后。
                    acrossCall.addAll(live);
                }
                live.addAll(inputs(inst));
            }
        }
        // 形参的定义在入口之前，同时活跃的形参之间也要连边，否则入口搬运会覆盖实参。
        Set<IrValue> entry = liveIn.get(blocks.get(0));
        for (IrValue parameter : function.getParameters()) {
            if (!entry.contains(parameter)) continue;
            Set<IrValue> neighbors = conflicts.computeIfAbsent(parameter, k -> new HashSet<>());
            for (IrValue other : function.getParameters()) {
                if (parameter != other && entry.contains(other)) neighbors.add(other);
            }
        }
        color(function);
        coalesceLoopCopies();
    }

    private void findLocalScalars(IrFunction function) {
        // 地址一旦传递出去，数组或别名就可能访问这个对象，必须保留内存位置。
        Set<IrValue> escaped = new HashSet<>();
        for (IrBasicBlock block : function.getBlocks()) {
            for (IrInstruction inst : block.getInstructions()) {
                if (inst.getOp() == ALLOCA && inst.getType().getElementType().getKind() != IrType.Kind.ARRAY) {
                    locals.add(inst);
                }
                for (int i = 0; i < inst.getOperands().size(); i++) {
                    if (inst.getOp() != LOAD && !(inst.getOp() == STORE && i == 1)) {
                        escaped.add(inst.getOperands().get(i));
                    }
                }
            }
        }
        locals.removeAll(escaped);
    }

    private IrValue definition(IrInstruction inst) {
        if (inst.getOp() == STORE && locals.contains(inst.getOperands().get(1))) {
            return inst.getOperands().get(1);
        }
        return inst.hasResult() && inst.getOp() != ALLOCA ? inst : null;
    }

    private List<IrValue> inputs(IrInstruction inst) {
        List<IrValue> values = new ArrayList<>();
        for (int i = 0; i < inst.getOperands().size(); i++) {
            IrValue value = inst.getOperands().get(i);
            if (!(value instanceof IrInstruction)) {
                if (parameters.contains(value)) values.add(value);
                continue;
            }
            if (((IrInstruction) value).getOp() != ALLOCA || (inst.getOp() == LOAD && locals.contains(value))) {
                values.add(value);
            }
        }
        return values;
    }

    private Set<IrValue> liveOut(IrBasicBlock block, Map<IrBasicBlock, Set<IrValue>> liveIn) {
        Set<IrValue> out = new HashSet<>();
        List<IrInstruction> instructions = block.getInstructions();
        if (!instructions.isEmpty()) {
            for (IrBasicBlock target : instructions.get(instructions.size() - 1).getTargets()) {
                out.addAll(liveIn.get(target));
            }
        }
        return out;
    }

    private void color(IrFunction function) {
        List<String> temporary = new ArrayList<>(TEMP);
        boolean leaf = true, usesA1 = false;
        for (IrBasicBlock block : function.getBlocks()) {
            for (IrInstruction inst : block.getInstructions()) {
                if (inst.getOp() != CALL) continue;
                if (!inst.getCallee().isDeclaration()) leaf = false;
                if (inst.getCallee().getName().equals("get_string")) usesA1 = true;
            }
        }
        // 叶函数不会用 jal 覆盖传参寄存器。保留系统调用使用的 $a0（读串还要 $a1），
        // 其余形参可直接在入参寄存器中使用，活跃期结束后由冲突图决定谁能复用它。
        if (leaf) {
            for (int i = usesA1 ? 2 : 1; i < 4; i++) {
                String reg = "$a" + i;
                temporary.add(reg);
                if (i < function.getParameters().size() && isUsed(function.getParameters().get(i))) {
                    registers.put(function.getParameters().get(i), reg);
                }
            }
        }
        List<IrValue> order = new ArrayList<>(conflicts.keySet());
        // 内层循环读写一次的权重更高，优先保留热点值；同权时先处理冲突多的顶点。
        order.sort(Comparator.comparingLong((IrValue v) -> references.getOrDefault(v, 0L))
                .thenComparingInt(v -> conflicts.get(v).size()).reversed());
        for (IrValue value : order) {
            if (registers.containsKey(value)) continue;
            Set<String> used = new HashSet<>();
            for (IrValue other : conflicts.get(value)) {
                used.add(registers.get(other));
            }
            if (!acrossCall.contains(value) && assign(value, temporary, used)) {
                continue;
            }
            // 所有颜色都冲突时不分配，后端沿用原来的栈槽读写。
            assign(value, SAVED, used);
        }
    }

    private void prefer(IrValue a, IrValue b, long weight) {
        copies.computeIfAbsent(a, k -> new LinkedHashMap<>()).merge(b, weight, Long::sum);
        copies.computeIfAbsent(b, k -> new LinkedHashMap<>()).merge(a, weight, Long::sum);
    }

    private void coalesceLoopCopies() {
        // 初次着色时，复制的另一端可能还没有颜色。着色后再处理热边，
        // 在冲突图上交换两种颜色，只有预计净减少复制时才采用。
        for (int round = 0; round < 2; round++) {
            boolean changed = false;
            for (IrValue a : copies.keySet()) {
                for (Map.Entry<IrValue,Long> edge : copies.get(a).entrySet()) {
                    if (edge.getValue() < 8) continue;
                    IrValue b = edge.getKey();
                    String from = registers.get(a), to = registers.get(b);
                    if (from != null && to != null && !from.equals(to) && !conflicts.get(a).contains(b)) {
                        if (swapColors(a, b, from, to)) changed = true;
                    }
                }
            }
            if (!changed) break;
        }
    }

    private boolean swapColors(IrValue a, IrValue b, String from, String to) {
        Set<IrValue> group = new HashSet<>();
        Deque<IrValue> pending = new ArrayDeque<>();
        group.add(a);
        pending.push(a);
        while (!pending.isEmpty()) {
            IrValue v = pending.pop();
            String next = from.equals(registers.get(v)) ? to : from;
            if (v == b || parameters.contains(v) || acrossCall.contains(v) && !SAVED.contains(next)) return false;
            for (IrValue other : conflicts.get(v)) {
                if (next.equals(registers.get(other)) && group.add(other)) {
                    if (group.size() > 32) return false;
                    pending.push(other);
                }
            }
        }
        // 连通分量内部的冲突和同色关系都不变，只需统计穿过边界的复制。
        long gain = 0;
        for (IrValue v : group) {
            String old = registers.get(v), next = from.equals(old) ? to : from;
            for (Map.Entry<IrValue,Long> edge : copies.getOrDefault(v, Collections.emptyMap()).entrySet()) {
                if (group.contains(edge.getKey())) continue;
                String reg = registers.get(edge.getKey());
                if (old.equals(reg)) gain -= edge.getValue();
                if (next.equals(reg)) gain += edge.getValue();
            }
        }
        if (gain <= 0) return false;
        for (IrValue v : group) registers.put(v, from.equals(registers.get(v)) ? to : from);
        return true;
    }

    private boolean assign(IrValue value, List<String> pool, Set<String> used) {
        // 优先同色仍须满足活跃冲突与调用约束，回边上同时存活的交换值必须分开。
        for (IrValue other : copies.getOrDefault(value, Collections.emptyMap()).keySet()) {
            String reg = registers.get(other);
            if (reg != null && pool.contains(reg) && !used.contains(reg)) {
                registers.put(value, reg);
                return true;
            }
        }
        for (String register : pool) {
            if (!used.contains(register)) {
                registers.put(value, register);
                return true;
            }
        }
        return false;
    }

    String registerOf(IrValue value) {
        return registers.get(value);
    }

    List<String> unusedTemporaries() {
        List<String> free = new ArrayList<>(TEMP);
        free.removeAll(registers.values());
        return free;
    }

    boolean isUsed(IrValue parameter) { return references.containsKey(parameter); }

    List<String> savedRegisters() {
        List<String> used = new ArrayList<>(SAVED);
        used.retainAll(new HashSet<>(registers.values()));
        return used;
    }
}
