package ir;

import java.util.*;
import static ir.IrInstruction.Op.*;

// 把独立的等差累加合并成一次运算。条件和步长都能证明循环终止时才做。
class CountedLoops {
    private final IrTransforms ir;

    CountedLoops(IrTransforms ir) { this.ir = ir; }

    boolean run(IrFunction f) {
        ControlFlow flow = new ControlFlow(f);
        boolean changed = false;
        for (IrBasicBlock header : flow.loops.keySet()) {
            Set<IrBasicBlock> loop = flow.loops.get(header);
            IrInstruction branch = IrTransforms.end(header);
            if (loop.size() != 2 || branch.getTargets().size() != 2) continue;
            IrBasicBlock body = branch.getTargets().get(0);
            IrBasicBlock exit = branch.getTargets().get(1);
            if (body == header || !loop.contains(body) || loop.contains(exit)
                    || !IrTransforms.end(body).getTargets().equals(List.of(header))
                    || flow.predecessors.get(exit).size() != 1
                    || exit.getInstructions().get(0).getOp() == PHI) continue;
            IrBasicBlock before = flow.preheader(header);
            if (before != null && fold(header, body, exit, before, f)) changed = true;
        }
        return changed;
    }

    private boolean fold(IrBasicBlock header, IrBasicBlock body, IrBasicBlock exit,
                         IrBasicBlock before, IrFunction f) {
        IrInstruction branch = IrTransforms.end(header);
        if (!(branch.getOperands().get(0) instanceof IrInstruction)) return false;
        IrInstruction cmp = (IrInstruction) branch.getOperands().get(0);
        if (!header.getInstructions().contains(cmp) || cmp.getOp() != ICMP) return false;
        boolean less = cmp.getPredicate() == IrInstruction.Predicate.SLT;
        if (!less && cmp.getPredicate() != IrInstruction.Predicate.SGT) return false;

        Map<IrValue, IrValue> initial = new LinkedHashMap<>();
        Map<IrValue, IrValue> delta = new HashMap<>();
        Map<IrValue, IrInstruction> updates = new HashMap<>();
        for (IrInstruction phi : header.getInstructions()) {
            if (phi == cmp || phi == branch) continue;
            if (phi.getOp() != PHI || !phi.getType().equals(IrType.I32)) return false;
            IrValue back = phi.getOperands().get(phi.getTargets().indexOf(body));
            if (!(back instanceof IrInstruction) || !body.getInstructions().contains(back)) return false;
            IrInstruction update = (IrInstruction) back;
            if (update.getOp() != ADD && update.getOp() != SUB) return false;
            int side = update.getOperands().indexOf(phi);
            if (side < 0 || (side == 1 && update.getOp() == SUB)) return false;
            IrValue step = update.getOperands().get(1 - side);
            delta.put(phi, step);
            updates.put(phi, update);
            initial.put(phi, phi.getOperands().get(phi.getTargets().indexOf(before)));
        }
        // 循环体只允许上面识别到的更新和回边，保留所有有访存、调用或其他计算的循环。
        if (body.getInstructions().size() != new HashSet<>(updates.values()).size() + 1) return false;
        int side = initial.containsKey(cmp.getOperands().get(0)) ? 0 : 1;
        IrValue index = cmp.getOperands().get(side);
        IrValue bound = cmp.getOperands().get(1 - side);
        if (!(delta.get(index) instanceof IrConstant) || initial.containsKey(bound)) return false;
        boolean ascending = (side == 0) == less;
        long stride = ((IrConstant) delta.get(index)).getValue();
        if (updates.get(index).getOp() == SUB) stride = -stride;
        if (stride != (ascending ? 1 : -1)) return false;
        // 累加项可以是循环不变量或计数器本身；相互依赖的其他递推仍逐轮执行。
        for (IrValue step : delta.values()) {
            if (step != index && (header.getInstructions().contains(step)
                    || body.getInstructions().contains(step))) return false;
        }

        // i < bound 且每次 +1（或对称的递减）一定恰好停在 bound。
        // 保留原入口判断：零次迭代取初值；非零路径的差和积按原 i32 算术取低 32 位。
        body.getInstructions().clear();
        IrValue start = initial.get(index);
        IrValue count = binary(body, SUB, ascending ? bound : start, ascending ? start : bound);
        Map<IrValue, IrValue> results = new HashMap<>();
        IrValue indexSum = null;
        for (IrValue phi : initial.keySet()) {
            IrValue last = bound;
            if (phi != index) {
                IrValue change;
                if (delta.get(phi) == index) {
                    if (indexSum == null) indexSum = sumIndices(body, start, count, ascending);
                    change = indexSum;
                } else {
                    change = binary(body, MUL, count, delta.get(phi));
                }
                last = binary(body, updates.get(phi).getOp(), initial.get(phi), change);
            }
            IrInstruction merge = new IrInstruction(IrType.I32, ir.name(), PHI,
                    List.of(initial.get(phi), last), List.of(header, body), null, null);
            exit.getInstructions().add(0, merge);
            results.put(phi, merge);
        }
        body.addInstruction(IrTransforms.jump(exit));
        header.getInstructions().removeAll(initial.keySet());
        IrOptimizer.replaceOperands(cmp, initial);
        // 原循环退出时条件必为假；入口的比较仍用于决定是否执行上面的计算。
        results.put(cmp, new IrConstant(IrType.I1, 0));
        for (IrBasicBlock block : f.getBlocks()) {
            if (block != header && block != body) {
                for (IrInstruction inst : block.getInstructions()) IrOptimizer.replaceOperands(inst, results);
            }
        }
        return true;
    }

    private IrValue sumIndices(IrBasicBlock body, IrValue start, IrValue count, boolean ascending) {
        // n 个连续整数之和是 n * start ± n * (n - 1) / 2。不能先乘再除，
        // 因为乘积可能溢出。先将偶因子减半，剩下的奇因子在 n 和 n-1 中选。
        // 次数最多为 2^32-1，所以 n/2 使用逻辑右移，即使符号位为 1 也正确。
        IrValue one = new IrConstant(IrType.I32, 1);
        IrValue half = binary(body, LSHR, count, one);
        IrValue odd = binary(body, ADD, binary(body, SUB, count, one), binary(body, AND, count, one));
        IrValue triangle = binary(body, MUL, half, odd);
        return binary(body, ascending ? ADD : SUB, binary(body, MUL, count, start), triangle);
    }

    private IrValue binary(IrBasicBlock block, IrInstruction.Op op, IrValue left, IrValue right) {
        IrInstruction inst = new IrInstruction(IrType.I32, ir.name(), op, List.of(left, right),
                List.of(), null, null);
        IrValue simple = IrOptimizer.fold(inst);
        if (simple != null) return simple;
        block.addInstruction(inst);
        return inst;
    }
}
