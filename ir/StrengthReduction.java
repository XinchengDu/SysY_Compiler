package ir;

import java.util.*;
import static ir.IrInstruction.Op.*;

class StrengthReduction {
    private final IrTransforms ir;
    StrengthReduction(IrTransforms ir) { this.ir = ir; }

    boolean run(IrFunction f) {
        IntegerRanges ranges = null;
        Map<IrValue, IrValue> replacements = new HashMap<>();
        for (IrBasicBlock block : f.getBlocks()) {
            ListIterator<IrInstruction> iter = block.getInstructions().listIterator();
            while (iter.hasNext()) {
                IrInstruction inst = iter.next();
                if (inst.getOp() != MUL && inst.getOp() != SDIV && inst.getOp() != SREM) continue;
                if (!inst.getType().equals(IrType.I32)) continue;
                IrValue x = inst.getOperands().get(0);
                IrValue c = inst.getOperands().get(1);
                if (inst.getOp() == MUL && x instanceof IrConstant) {
                    IrValue tmp = x;
                    x = c;
                    c = tmp;
                }
                if (!(c instanceof IrConstant)) continue;
                int divisor = ((IrConstant)c).getValue();
                long abs = Math.abs((long)divisor);
                if (abs < 2 || (abs & (abs - 1)) != 0) continue;
                int k = Long.numberOfTrailingZeros(abs);
                if (inst.getOp() != MUL && ranges == null) ranges = new IntegerRanges(f);
                iter.remove();
                IrValue result;
                if (inst.getOp() == MUL) {
                    result = emit(iter, SHL, x, constant(k));
                } else if (ranges.nonnegative(x, block)) {
                    // 已证明 x >= 0，商直接移位，余数保留低 k 位。
                    result = inst.getOp() == SREM ? emit(iter, AND, x, constant((int)(abs - 1)))
                            : emit(iter, LSHR, x, constant(k));
                } else {
                    // 正数加零，负数加 2^k-1，然后算术右移。这样 -3/2 得 -1。
                    IrValue sign = k == 1 ? x : emit(iter, ASHR, x, constant(31));
                    IrValue bias = emit(iter, LSHR, sign, constant(32-k));
                    IrValue biased = emit(iter, ADD, x, bias);
                    result = emit(iter, ASHR, biased, constant(k));
                    if (inst.getOp() == SREM) {
                        result = emit(iter, SUB, x, emit(iter, SHL, result, constant(k)));
                    }
                }
                if (divisor < 0 && inst.getOp() != SREM) result = emit(iter, SUB, constant(0), result);
                replacements.put(inst, result);
            }
        }
        IrTransforms.replace(f, replacements);
        return !replacements.isEmpty();
    }

    private IrConstant constant(int x) { return new IrConstant(IrType.I32, x); }

    private IrValue emit(ListIterator<IrInstruction> iter, IrInstruction.Op op, IrValue a, IrValue b) {
        IrInstruction inst = new IrInstruction(IrType.I32, ir.name(), op, List.of(a,b), List.of(), null, null);
        iter.add(inst);
        return inst;
    }
}
