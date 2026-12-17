package ir;

import java.util.*;
import static ir.IrInstruction.Op.*;

// 让已有计数循环优化也能看懂 while (n-i > 0) 之类的条件。
// 递推的是原比较式中的 i32 值，保留加减回绕时的有符号比较语义。
class LoopTestValues {
    private final IrTransforms ir;

    LoopTestValues(IrTransforms ir) { this.ir = ir; }

    boolean run(IrFunction f, IrBasicBlock before, IrBasicBlock head, IrBasicBlock body) {
        IrInstruction branch = IrTransforms.end(head);
        IrValue test = branch.getOperands().get(0);
        if (!(test instanceof IrInstruction) || ((IrInstruction)test).getOp() != ICMP) return false;
        List<IrInstruction> exprs = new ArrayList<>();
        Map<IrValue, IrValue> first = new HashMap<>(), step = new HashMap<>();
        IrBasicBlock setup = ir.block();
        IrConstant zero = new IrConstant(IrType.I32, 0);
        for (IrInstruction inst : head.getInstructions()) {
            if (inst == test || inst == branch) continue;
            if (inst.getOp() == PHI) {
                if (!inst.getType().equals(IrType.I32)) continue;
                first.put(inst, inst.getOperands().get(inst.getTargets().indexOf(before)));
                IrValue next = inst.getOperands().get(inst.getTargets().indexOf(body));
                if (!(next instanceof IrInstruction)) continue;
                IrInstruction update = (IrInstruction)next;
                int side = update.getOperands().indexOf(inst);
                if (side < 0 || update.getOp() != ADD && !(side == 0 && update.getOp() == SUB)) continue;
                IrValue increment = update.getOperands().get(1-side);
                if (!head.getInstructions().contains(increment) && !body.getInstructions().contains(increment)) {
                    step.put(inst, update.getOp() == ADD ? increment : emit(setup, SUB, zero, increment));
                }
                continue;
            }
            if (!inst.getType().equals(IrType.I32)) return false;
            IrInstruction.Op op = inst.getOp();
            if (op != ADD && op != SUB && op != MUL && op != SHL) return false;
            IrValue a = inst.getOperands().get(0), b = inst.getOperands().get(1);
            if (head.getInstructions().contains(a) && !step.containsKey(a)
                    || head.getInstructions().contains(b) && !step.containsKey(b)) return false;
            IrValue x = first.getOrDefault(a,a), y = first.getOrDefault(b,b);
            IrValue dx = step.getOrDefault(a,zero), dy = step.getOrDefault(b,zero);
            IrValue change;
            if (op == ADD || op == SUB) change = emit(setup, op, dx, dy);
            else if (isZero(dy)) change = emit(setup, op, dx, y);
            else if (op == MUL && isZero(dx)) change = emit(setup, MUL, x, dy);
            else return false;
            first.put(inst, emit(setup, op, x, y));
            step.put(inst, change);
            exprs.add(inst);
        }
        if (exprs.isEmpty() || Collections.disjoint(((IrInstruction)test).getOperands(), exprs)) return false;
        Map<IrValue, IrValue> replacements = new HashMap<>();
        for (IrInstruction expr : exprs) {
            IrValue start = first.get(expr), delta = step.get(expr);
            if (isZero(delta)) replacements.put(expr, start);
            else {
                IrInstruction phi = new IrInstruction(IrType.I32, ir.name(), PHI, List.of(start,start),
                        List.of(before,body), null, null);
                IrInstruction next = new IrInstruction(IrType.I32, ir.name(), ADD, List.of(phi,delta), List.of(), null, null);
                phi.setOperand(1, next);
                head.getInstructions().add(0, phi);
                body.getInstructions().add(body.getInstructions().size()-1, next);
                replacements.put(expr, phi);
            }
        }
        before.getInstructions().addAll(before.getInstructions().size()-1, setup.getInstructions());
        head.getInstructions().removeAll(exprs);
        IrTransforms.replace(f, replacements);
        IrOptimizer.removeDeadCode(f.getBlocks());
        return true;
    }

    private boolean isZero(IrValue v) { return v instanceof IrConstant && ((IrConstant)v).getValue() == 0; }

    private IrValue emit(IrBasicBlock block, IrInstruction.Op op, IrValue a, IrValue b) {
        IrInstruction inst = new IrInstruction(IrType.I32, ir.name(), op, List.of(a,b), List.of(), null, null);
        IrValue folded = IrOptimizer.fold(inst);
        if (folded != null) return folded;
        block.addInstruction(inst);
        return inst;
    }
}
