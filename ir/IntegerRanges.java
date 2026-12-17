package ir;

import java.util.*;

import static ir.IrInstruction.Op.*;

class IntegerRanges {
    private static final long MIN = Integer.MIN_VALUE, MAX = Integer.MAX_VALUE;
    private static final Bounds ANY = new Bounds(MIN, MAX);
    private final ControlFlow flow;
    private final Map<IrInstruction, IrBasicBlock> location = new HashMap<>();

    private static class Bounds {
        final long low, high;
        Bounds(long low, long high) { this.low = low; this.high = high; }
        Bounds intersect(Bounds other) {
            return new Bounds(Math.max(low, other.low), Math.min(high, other.high));
        }
    }

    IntegerRanges(IrFunction f) {
        flow = new ControlFlow(f);
        for (IrBasicBlock b : flow.order) {
            for (IrInstruction inst : b.getInstructions()) location.put(inst, b);
        }
    }

    boolean nonnegative(IrValue value, IrBasicBlock use) {
        return range(value, use, new int[]{64}).low >= 0;
    }

    private Bounds range(IrValue value, IrBasicBlock use, int[] budget) {
        if (value instanceof IrConstant) {
            int n = ((IrConstant)value).getValue();
            return new Bounds(n, n);
        }
        if (--budget[0] < 0) return ANY;
        Bounds result = guards(value, use);
        if (!(value instanceof IrInstruction)) return result;
        IrInstruction inst = (IrInstruction)value;
        IrBasicBlock def = location.get(inst);
        if (def == null) return result;
        List<IrValue> args = inst.getOperands();
        switch (inst.getOp()) {
            case ICMP: return result.intersect(new Bounds(0, 1));
            case ZEXT: return result.intersect(new Bounds(0, (1L << args.get(0).getType().getBitWidth()) - 1));
            case PHI: return result.intersect(induction(inst, def));
            case ADD: case SUB: case MUL:
                Bounds a = range(args.get(0), def, budget);
                Bounds b = range(args.get(1), def, budget);
                long low, high;
                if (inst.getOp() == ADD) {
                    low = a.low + b.low; high = a.high + b.high;
                } else if (inst.getOp() == SUB) {
                    low = a.low - b.high; high = a.high - b.low;
                } else {
                    long x = a.low*b.low, y = a.low*b.high, z = a.high*b.low, w = a.high*b.high;
                    low = Math.min(Math.min(x,y), Math.min(z,w));
                    high = Math.max(Math.max(x,y), Math.max(z,w));
                }
                // 发生 32 位回绕时，数学整数的上下界不再适用。
                if (low >= MIN && high <= MAX) return result.intersect(new Bounds(low, high));
                return result;
            default: return result;
        }
    }

    private Bounds induction(IrInstruction phi, IrBasicBlock header) {
        if (!flow.loops.containsKey(header) || phi.getOperands().size() != 2) return ANY;
        IrBasicBlock before = flow.preheader(header);
        int start = phi.getTargets().indexOf(before);
        if (start < 0 || !(phi.getOperands().get(start) instanceof IrConstant)) return ANY;
        IrValue back = phi.getOperands().get(1-start);
        if (!(back instanceof IrInstruction)) return ANY;
        IrInstruction add = (IrInstruction)back;
        if (add.getOp() != ADD) return ANY;
        int side = add.getOperands().indexOf(phi);
        if (side < 0 || !(add.getOperands().get(1-side) instanceof IrConstant)) return ANY;
        int step = ((IrConstant)add.getOperands().get(1-side)).getValue();
        int initial = ((IrConstant)phi.getOperands().get(start)).getValue();
        Bounds bound = guards(phi, phi.getTargets().get(1-start));
        if (step > 0 && bound.high + step <= MAX) return new Bounds(initial, MAX);
        if (step < 0 && bound.low + step >= MIN) return new Bounds(MIN, initial);
        return ANY;
    }

    private Bounds guards(IrValue value, IrBasicBlock use) {
        Bounds bounds = ANY;
        for (IrBasicBlock child = use; child != flow.order.get(0); child = flow.parent.get(child)) {
            IrInstruction br = IrTransforms.end(flow.parent.get(child));
            if (br.getTargets().size() != 2 || flow.predecessors.get(child).size() != 1) continue;
            int edge = br.getTargets().indexOf(child);
            IrValue cond = br.getOperands().get(0);
            if (edge < 0 || !(cond instanceof IrInstruction)) continue;
            IrInstruction cmp = (IrInstruction)cond;
            if (cmp.getOp() != ICMP) continue;
            int side = cmp.getOperands().indexOf(value);
            if (side < 0) continue;
            IrValue other = cmp.getOperands().get(1-side);
            long low = MIN, high = MAX;
            if (other instanceof IrConstant) low = high = ((IrConstant)other).getValue();
            // 把 x 在比较右侧的情况换向，再根据真假边取补集。
            boolean less, strict;
            switch (cmp.getPredicate()) {
                case SLT: less = true; strict = true; break;
                case SLE: less = true; strict = false; break;
                case SGT: less = false; strict = true; break;
                case SGE: less = false; strict = false; break;
                case EQ: case NE:
                    if ((cmp.getPredicate() == IrInstruction.Predicate.EQ) == (edge == 0)) {
                        bounds = bounds.intersect(new Bounds(low, high));
                    }
                    continue;
                default: continue;
            }
            if (side == 1) less = !less;
            if (edge == 1) { less = !less; strict = !strict; }
            Bounds fact = less ? new Bounds(MIN, high - (strict ? 1 : 0))
                    : new Bounds(low + (strict ? 1 : 0), MAX);
            bounds = bounds.intersect(fact);
        }
        return bounds;
    }
}
