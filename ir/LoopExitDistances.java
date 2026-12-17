package ir;

import java.util.*;
import static ir.IrInstruction.Op.*;
import static ir.IrInstruction.Predicate.*;

// while (i<n) { if (i==stop) break; ... } 有两个出口判断。
// 分别求每个判断至少还能通过多少轮，取最小值，剩下的退出判断仍按原顺序执行。
class LoopExitDistances {
    private final IrTransforms ir;
    LoopExitDistances(IrTransforms ir) { this.ir = ir; }

    boolean run(IrFunction f) {
        ControlFlow flow = new ControlFlow(f);
        boolean changed = false;
        for (IrBasicBlock head : flow.loops.keySet()) {
            Set<IrBasicBlock> loop = flow.loops.get(head);
            IrBasicBlock before = flow.preheader(head);
            if (loop.size() < 3 || loop.size() > 8 || before == null || flow.predecessors.get(head).size() != 2) continue;
            if (advance(head, before, loop)) changed = true;
        }
        return changed;
    }

    private boolean advance(IrBasicBlock head, IrBasicBlock before, Set<IrBasicBlock> loop) {
        List<IrInstruction> phis = new ArrayList<>(), ops = new ArrayList<>();
        Map<IrValue,IrValue> state = new HashMap<>();
        Set<IrValue> local = new HashSet<>();
        for (IrBasicBlock b : loop) local.addAll(b.getInstructions());
        for (IrInstruction phi : head.getInstructions()) {
            if (phi.getOp() != PHI) continue;
            phis.add(phi);
            state.put(phi, phi.getOperands().get(phi.getTargets().indexOf(before)));
        }
        Set<IrBasicBlock> seen = new LinkedHashSet<>();
        IrBasicBlock block = head, latch;
        do {
            if (!seen.add(block)) return false;
            IrBasicBlock inside = null;
            for (IrBasicBlock target : IrTransforms.end(block).getTargets()) {
                if (!loop.contains(target)) continue;
                if (inside != null) return false; // 有两条内部路径时，两条路径的更新可能不同
                inside = target;
            }
            if (inside == null) return false;
            for (IrInstruction inst : block.getInstructions()) {
                if (inst.getOp() != BR && inst.getOp() != ICMP && !phis.contains(inst)) ops.add(inst);
            }
            latch = block;
            block = inside;
        } while (block != head);
        if (seen.size() != loop.size() || ops.size() > 20 || phis.size() > 8) return false;
        AffineRecurrence recurrence = AffineRecurrence.analyze(phis, ops, latch);
        if (recurrence == null) return false;
        List<int[][]> differences = recurrence.differences();
        if (differences.isEmpty()) return false;
        IrBasicBlock setup = ir.block();
        IrValue count = null;
        int tests = 0;
        for (IrBasicBlock b : seen) {
            IrInstruction branch = IrTransforms.end(b);
            if (branch.getTargets().size() == 1) continue;
            if (!(branch.getOperands().get(0) instanceof IrInstruction)) return false;
            IrInstruction cmp = (IrInstruction)branch.getOperands().get(0);
            if (cmp.getOp() != ICMP) return false;
            IrValue distance = distance(setup, cmp, loop.contains(branch.getTargets().get(0)), latch, state, local);
            if (distance == null) return false;
            if (count != null) distance = select(setup, compare(setup, ULT, count, distance), count, distance);
            count = distance;
            tests++;
        }
        if (tests < 2) return false;
        recurrence.sum(ir, setup, phis, state, differences, count);
        for (IrInstruction phi : phis) phi.setOperand(phi.getTargets().indexOf(before), state.get(phi));
        before.getInstructions().addAll(before.getInstructions().size()-1, setup.getInstructions());
        return true;
    }

    private IrValue distance(IrBasicBlock setup, IrInstruction cmp, boolean onTrue, IrBasicBlock latch,
                             Map<IrValue,IrValue> state, Set<IrValue> local) {
        List<IrValue> args = cmp.getOperands();
        int side = state.containsKey(args.get(0)) ? 0 : 1;
        IrValue index = args.get(side), bound = args.get(1-side);
        if (!state.containsKey(index) || local.contains(bound)) return null;
        IrInstruction phi = (IrInstruction)index;
        IrValue back = phi.getOperands().get(phi.getTargets().indexOf(latch));
        if (!(back instanceof IrInstruction)) return null;
        IrInstruction update = (IrInstruction)back;
        int pos = update.getOperands().indexOf(phi);
        if (pos < 0 || update.getOp() != ADD && !(pos == 0 && update.getOp() == SUB)) return null;
        IrValue delta = update.getOperands().get(1-pos);
        if (!(delta instanceof IrConstant)) return null;
        int step = ((IrConstant)delta).getValue();
        if (update.getOp() == SUB) step = -step;
        if (step != 1 && step != -1) return null;
        IrValue start = state.get(index), lo = step > 0 ? start : bound, hi = step > 0 ? bound : start;
        IrInstruction.Predicate pred = cmp.getPredicate();
        boolean less = (side == 0) == (step > 0);
        boolean unequal = onTrue ? pred == NE : pred == EQ;
        if (!unequal && pred != (onTrue ? (less ? SLT : SGT) : (less ? SGE : SLE))
                && pred != (onTrue ? (less ? SLE : SGE) : (less ? SGT : SLT))) return null;
        IrValue gap = append(setup, new IrInstruction(IrType.I32, ir.name(), SUB, List.of(hi,lo), List.of(), null, null));
        // 对 !=，无符号差正好是沿 i32 环首次相等的距离；对 <=，到达相等处也先交回原循环。
        return unequal ? gap : select(setup, compare(setup, SLT, lo, hi), gap, new IrConstant(IrType.I32, 0));
    }

    private IrValue compare(IrBasicBlock b, IrInstruction.Predicate pred, IrValue a, IrValue c) {
        return append(b, new IrInstruction(IrType.I1, ir.name(), ICMP, List.of(a,c), List.of(), null, pred));
    }

    private IrValue select(IrBasicBlock b, IrValue cond, IrValue yes, IrValue no) {
        return append(b, new IrInstruction(IrType.I32, ir.name(), SELECT, List.of(cond,yes,no), List.of(), null, null));
    }

    private IrValue append(IrBasicBlock b, IrInstruction inst) {
        IrValue folded = IrOptimizer.fold(inst);
        if (folded != null) return folded;
        b.addInstruction(inst);
        return inst;
    }
}
