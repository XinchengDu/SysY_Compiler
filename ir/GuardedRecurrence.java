package ir;

import java.util.*;
import static ir.IrInstruction.Op.*;
import static ir.IrInstruction.Predicate.*;

// 比较两端都可能移动，步长也可以来自输入。在入口算出能安全跳过的整轮数，
// 然后回到原循环头判断，保留最后一次跨过边界或整数回绕的原始行为。
class GuardedRecurrence {
    private final IrTransforms ir;

    GuardedRecurrence(IrTransforms ir) { this.ir = ir; }

    boolean run(IrFunction f, IrBasicBlock before, IrBasicBlock header, IrBasicBlock body,
                List<IrInstruction> phis, List<IrInstruction> ops, IrInstruction cmp, boolean onTrue) {
        AffineRecurrence recurrence = AffineRecurrence.analyze(phis, ops, body);
        if (recurrence == null) return false;
        List<int[][]> differences = recurrence.differences();
        if (differences.isEmpty()) return false;
        IrInstruction.Predicate pred = cmp.getPredicate();
        boolean unequal = onTrue ? pred == NE : pred == EQ;
        if (!unequal && pred != SLT && pred != SLE && pred != SGT && pred != SGE) return false;
        boolean swap = onTrue ? pred == SGT || pred == SGE : pred == SLT || pred == SLE;
        IrValue left = cmp.getOperands().get(swap ? 1 : 0), right = cmp.getOperands().get(swap ? 0 : 1);
        Map<IrValue, IrValue> state = new HashMap<>();
        for (IrInstruction phi : phis) state.put(phi, phi.getOperands().get(phi.getTargets().indexOf(before)));

        // 先在独立块中构造表达式；不能证明是固定步长时直接保留原图。
        IrBasicBlock setup = ir.block(), fast = ir.block();
        IrValue up = step(setup, left, false, header, body, phis);
        IrValue down = step(setup, right, true, header, body, phis);
        if (up == null || down == null) {
            if (unequal || phis.contains(left) == phis.contains(right)) return false;
            boolean ascending = phis.contains(left);
            return groupQuadratic(f, before, header, phis, recurrence, differences,
                    ascending ? left : right, ascending ? right : left, ascending);
        }
        IrValue stride = binary(setup, ADD, up, down);
        IrValue guard = compare(setup, NE, stride, constant(0));
        left = state.getOrDefault(left, left);
        right = state.getOrDefault(right, right);
        if (!unequal) {
            // 左端只增、右端只减。跳 floor((right-left)/stride) 轮后仍在原区间内，
            // 所以两端更新都不会溢出。相等或反向移动时走原循环。
            if (stride == up || stride == down) {
                guard = compare(setup, SGT, stride, constant(0));
            } else {
                guard = both(setup, guard, compare(setup, SGE, up, constant(0)));
                guard = both(setup, guard, compare(setup, SGE, down, constant(0)));
            }
            guard = both(setup, guard, compare(setup, SLT, left, right));
        }
        if (guard instanceof IrConstant && ((IrConstant)guard).getValue() == 0) return false;
        IrValue count;
        if (unequal && stride instanceof IrConstant) {
            // 第一次相遇满足 stride*n = right-left (mod 2^32)。约去 2 的因子，
            // 奇数部分有乘法逆元，取最小非负解。不可达的终点仍由原循环处理。
            int s = ((IrConstant)stride).getValue(), k = Integer.numberOfTrailingZeros(s);
            IrValue distance = binary(setup, SUB, right, left);
            if (k != 0) guard = compare(setup, EQ, binary(setup, AND, distance, constant((1 << k)-1)), constant(0));
            int odd = s >>> k, inverse = 1;
            for (int bits = 1; bits < 32; bits *= 2) inverse *= 2 - odd * inverse;
            IrValue reduced = k == 0 ? distance : binary(fast, LSHR, distance, constant(k));
            count = binary(fast, MUL, reduced, constant(inverse));
            if (k != 0) count = binary(fast, AND, count, constant(-1 >>> k));
        } else {
            IrValue distance = binary(fast, SUB, right, left);
            if (stride instanceof IrConstant && Integer.bitCount(((IrConstant)stride).getValue()) == 1) {
                int shift = Integer.numberOfTrailingZeros(((IrConstant)stride).getValue());
                count = shift == 0 ? distance : binary(fast, LSHR, distance, constant(shift));
            } else {
                // != 且步长动态时同样按无符号距离前进，在第一处可能相等的位置前停下。
                count = binary(fast, UDIV, distance, stride);
            }
        }
        recurrence.sum(ir, fast, phis, state, differences, count);
        fast.addInstruction(IrTransforms.jump(header));
        before.getInstructions().remove(IrTransforms.end(before));
        before.getInstructions().addAll(setup.getInstructions());
        before.addInstruction(new IrInstruction(IrType.VOID, null, BR, List.of(guard), List.of(fast, header), null, null));
        for (IrInstruction phi : phis) phi.addIncoming(fast, state.get(phi));
        f.getBlocks().add(f.getBlocks().indexOf(header), fast);
        return true;
    }

    // 比较量每轮加的数本身也在等差变化，例如 i=i+1; sum=sum+i。
    // 证明一组内的每一步都朝界限前进，整组仍未触及界限时才合并。
    private boolean groupQuadratic(IrFunction f, IrBasicBlock before, IrBasicBlock header,
                                   List<IrInstruction> phis, AffineRecurrence recurrence, List<int[][]> differences,
                                   IrValue index, IrValue bound, boolean ascending) {
        final int rounds = 64;
        int row = phis.indexOf(index);
        int[] second = differences.get(1)[row];
        for (int i = 0; i < second.length-1; i++) if (second[i] != 0) return false;
        long delta = (ascending ? 1L : -1L) * second[second.length-1];
        if (delta == 0) return false;
        long span = delta * (rounds-1);
        long low = Math.max(0, -span), high = Integer.MAX_VALUE / rounds - Math.max(0, span);
        if (low > high) return false;

        IrBasicBlock group = ir.block(), advance = ir.block();
        Map<IrValue, IrValue> state = new HashMap<>();
        for (IrInstruction phi : phis) {
            IrValue start = phi.getOperands().get(phi.getTargets().indexOf(before));
            IrInstruction grouped = new IrInstruction(phi.getType(), ir.name(), PHI, List.of(start, start),
                    List.of(before, advance), null, null);
            group.addInstruction(grouped);
            state.put(phi, grouped);
        }
        IrValue current = state.get(index);
        IrValue first = recurrence.difference(ir, group, differences.get(0)[row], state);
        if (!ascending) first = binary(group, SUB, constant(0), first);
        // 每步介于 0 和 INT_MAX/rounds 之间，故整组距离可以用 i32 精确表示。
        IrValue range = binary(group, SUB, first, constant((int)low));
        IrValue valid = compare(group, ULE, range, constant((int)(high-low)));
        IrValue travel = binary(group, ADD, binary(group, SHL, first, constant(Integer.numberOfTrailingZeros(rounds))),
                constant((int)(span * rounds / 2)));
        IrValue gap = binary(group, SUB, ascending ? bound : current, ascending ? current : bound);
        valid = both(group, valid, compare(group, ascending ? SLT : SGT, current, bound));
        valid = both(group, valid, compare(group, ULT, travel, gap));
        group.addInstruction(new IrInstruction(IrType.VOID, null, BR, List.of(valid), List.of(advance, header), null, null));
        Map<IrValue, IrValue> next = new HashMap<>(state);
        recurrence.advance(ir, advance, phis, next, rounds);
        advance.addInstruction(IrTransforms.jump(group));
        for (IrInstruction phi : phis) {
            IrInstruction grouped = (IrInstruction)state.get(phi);
            grouped.setOperand(1, next.get(phi));
            phi.setOperand(phi.getTargets().indexOf(before), grouped);
            IrTransforms.redirect(phi, before, group);
        }
        IrTransforms.redirect(IrTransforms.end(before), header, group);
        f.getBlocks().addAll(f.getBlocks().indexOf(header), List.of(group, advance));
        return true;
    }

    private IrValue step(IrBasicBlock setup, IrValue value, boolean negate, IrBasicBlock header,
                         IrBasicBlock body, List<IrInstruction> phis) {
        if (!phis.contains(value)) {
            return header.getInstructions().contains(value) || body.getInstructions().contains(value) ? null : constant(0);
        }
        IrInstruction phi = (IrInstruction)value;
        IrValue back = phi.getOperands().get(phi.getTargets().indexOf(body));
        if (back == phi) return constant(0);
        if (!(back instanceof IrInstruction)) return null;
        IrInstruction inst = (IrInstruction)back;
        int side = inst.getOperands().indexOf(phi);
        if (side < 0 || inst.getOp() != ADD && !(side == 0 && inst.getOp() == SUB)) return null;
        IrValue amount = inst.getOperands().get(1-side);
        if (header.getInstructions().contains(amount) || body.getInstructions().contains(amount)) return null;
        return negate != (inst.getOp() == SUB) ? binary(setup, SUB, constant(0), amount) : amount;
    }

    private IrConstant constant(int n) { return new IrConstant(IrType.I32, n); }

    private IrValue both(IrBasicBlock block, IrValue a, IrValue b) {
        if (a instanceof IrConstant) return ((IrConstant)a).getValue() == 0 ? a : b;
        if (b instanceof IrConstant) return ((IrConstant)b).getValue() == 0 ? b : a;
        return binary(block, AND, a, b);
    }

    private IrValue binary(IrBasicBlock block, IrInstruction.Op op, IrValue a, IrValue b) {
        return append(block, new IrInstruction(a.getType(), ir.name(), op, List.of(a,b), List.of(), null, null));
    }

    private IrValue compare(IrBasicBlock block, IrInstruction.Predicate pred, IrValue a, IrValue b) {
        return append(block, new IrInstruction(IrType.I1, ir.name(), ICMP, List.of(a,b), List.of(), null, pred));
    }

    private IrValue append(IrBasicBlock block, IrInstruction inst) {
        IrValue folded = IrOptimizer.fold(inst);
        if (folded != null) return folded;
        block.addInstruction(inst);
        return inst;
    }
}
