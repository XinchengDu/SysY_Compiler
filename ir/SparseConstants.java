package ir;

import java.util.*;
import static ir.IrInstruction.Op.*;

class SparseConstants {
    // 格值有三种：尚无可执行来源(null)、一个确定常量、以及运行时才能确定的值。
    private static final IrValue VARIABLE = new IrValue(IrType.I32, "%varying");
    private final Map<IrValue, IrValue> lattice = new HashMap<>();
    private final Map<IrValue, List<IrInstruction>> users = new HashMap<>();
    private final Map<IrInstruction, IrBasicBlock> owner = new HashMap<>();
    private final Map<IrBasicBlock, Set<IrBasicBlock>> edges = new HashMap<>();
    private final Deque<IrInstruction> work = new ArrayDeque<>();
    private final Set<IrInstruction> queued = new HashSet<>();
    private final ConstantCalls calls = new ConstantCalls();

    void run(IrFunction f) {
        for (IrBasicBlock b : f.getBlocks()) {
            for (IrInstruction inst : b.getInstructions()) {
                owner.put(inst, b);
                for (IrValue v : inst.getOperands()) users.computeIfAbsent(v, k -> new ArrayList<>()).add(inst);
            }
        }
        enter(null, f.getBlocks().get(0));
        while (!work.isEmpty()) {
            IrInstruction inst = work.pop();
            queued.remove(inst);
            IrBasicBlock block = owner.get(inst);
            if (!edges.containsKey(block)) continue;
            if (inst.getOp() == BR) {
                if (inst.getOperands().isEmpty()) {
                    enter(block, inst.getTargets().get(0));
                } else {
                    IrValue cond = value(inst.getOperands().get(0));
                    if (cond == VARIABLE) {
                        for (IrBasicBlock next : inst.getTargets()) enter(block, next);
                    } else if (cond instanceof IrConstant) {
                        enter(block, inst.getTargets().get(((IrConstant) cond).getValue() == 0 ? 1 : 0));
                    }
                }
            } else if (inst.hasResult()) {
                IrValue old = lattice.get(inst);
                if (old == VARIABLE) continue;
                IrValue merged = meet(old, evaluate(inst));
                if (merged != old) {
                    lattice.put(inst, merged);
                    for (IrInstruction user : users.getOrDefault(inst, Collections.emptyList())) enqueue(user);
                }
            }
        }

        Map<IrValue, IrValue> replacements = new HashMap<>();
        for (IrBasicBlock b : f.getBlocks()) {
            if (!edges.containsKey(b)) continue;
            Iterator<IrInstruction> it = b.getInstructions().iterator();
            while (it.hasNext()) {
                IrInstruction inst = it.next();
                if (lattice.get(inst) instanceof IrConstant) {
                    replacements.put(inst, lattice.get(inst));
                    it.remove();
                } else if (inst.getOp() == PHI) {
                    for (int i = inst.getTargets().size() - 1; i >= 0; i--) {
                        if (!edges.get(b).contains(inst.getTargets().get(i))) inst.removeIncoming(i);
                    }
                    IrValue same = null;
                    for (IrValue v : inst.getOperands()) {
                        if (v == inst) continue;
                        if (same != null && same != v) { same = null; break; }
                        same = v;
                    }
                    if (same != null) {
                        replacements.put(inst, same);
                        it.remove();
                    }
                }
            }
            IrInstruction term = IrTransforms.end(b);
            if (term.getOp() == BR && !term.getOperands().isEmpty()) {
                IrValue cond = value(term.getOperands().get(0));
                if (cond instanceof IrConstant || term.getTargets().get(0) == term.getTargets().get(1)) {
                    int edge = cond instanceof IrConstant && ((IrConstant) cond).getValue() == 0 ? 1 : 0;
                    b.getInstructions().set(b.getInstructions().size()-1, IrTransforms.jump(term.getTargets().get(edge)));
                }
            }
        }
        f.getBlocks().removeIf(b -> !edges.containsKey(b));
        IrTransforms.replace(f, replacements);
    }

    private void enqueue(IrInstruction inst) {
        if (queued.add(inst)) work.addLast(inst);
    }

    private void enter(IrBasicBlock from, IrBasicBlock to) {
        boolean first = !edges.containsKey(to);
        if (!edges.computeIfAbsent(to, k -> new HashSet<>()).add(from)) return;
        for (IrInstruction inst : to.getInstructions()) {
            if (first || inst.getOp() == PHI) enqueue(inst);
        }
    }

    private IrValue value(IrValue v) {
        if (v instanceof IrConstant) return v;
        return v instanceof IrInstruction ? lattice.get(v) : VARIABLE;
    }

    private IrValue meet(IrValue a, IrValue b) {
        if (a == null) return b;
        if (b == null || a == b) return a;
        if (a instanceof IrConstant && b instanceof IrConstant
                && ((IrConstant)a).getValue() == ((IrConstant)b).getValue()) return a;
        return VARIABLE;
    }

    private IrValue evaluate(IrInstruction inst) {
        if (inst.getOp() == PHI) {
            IrValue result = null;
            Set<IrBasicBlock> incoming = edges.get(owner.get(inst));
            for (int i = 0; i < inst.getOperands().size(); i++) {
                if (incoming.contains(inst.getTargets().get(i))) result = meet(result, value(inst.getOperands().get(i)));
            }
            return result;
        }
        switch (inst.getOp()) {
            case AND: case SHL: case ASHR: case LSHR: case ADD: case SUB: case MUL: case SDIV: case UDIV: case SREM: case UREM:
            case ICMP: case SELECT: case ZEXT: case TRUNC: case CALL:
                List<IrValue> args = new ArrayList<>();
                for (IrValue v : inst.getOperands()) {
                    IrValue known = value(v);
                    if (known == null) return null;
                    args.add(known == VARIABLE ? v : known);
                }
                IrValue result = inst.getOp() == CALL ? calls.evaluate(inst.getCallee(), args)
                        : ConstantCalls.calculate(inst, args);
                return result instanceof IrConstant ? result : VARIABLE;
            default: return VARIABLE;
        }
    }
}
