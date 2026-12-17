package ir;

import java.util.*;
import static ir.IrInstruction.Op.*;
import static ir.IrInstruction.Predicate.*;

// 单位步长循环一定会先到达终点，然后才可能越过它。
// 把有符号大小判断留在入口，循环内用一条 beq/bne 判停。
class LoopEndTests {
    private final IrTransforms ir;
    LoopEndTests(IrTransforms ir) { this.ir = ir; }

    void run(IrFunction f) {
        ControlFlow flow = new ControlFlow(f);
        for (IrBasicBlock header : flow.loops.keySet()) {
            IrBasicBlock before = flow.preheader(header);
            IrInstruction branch = IrTransforms.end(header);
            if (before == null || branch.getTargets().size() != 2) continue;
            Set<IrBasicBlock> loop = flow.loops.get(header);
            boolean onTrue = loop.contains(branch.getTargets().get(0));
            if (onTrue == loop.contains(branch.getTargets().get(1))) continue;
            // 终点需要额外占用一个寄存器直到退出。跨函数调用时保存它的代价可能高于一次 slt。
            if (loop.stream().flatMap(b -> b.getInstructions().stream()).anyMatch(i -> i.getOp() == CALL)) continue;
            IrValue flag = branch.getOperands().get(0);
            if (!(flag instanceof IrInstruction)) continue;
            IrInstruction cmp = (IrInstruction)flag;
            if (cmp.getOp() != ICMP || !header.getInstructions().contains(cmp)) continue;
            for (int side = 0; side < 2; side++) {
                if (rewrite(before, header, loop, cmp, side, onTrue)) break;
            }
        }
    }

    private boolean rewrite(IrBasicBlock before, IrBasicBlock header, Set<IrBasicBlock> loop,
                            IrInstruction cmp, int side, boolean onTrue) {
        IrValue index = cmp.getOperands().get(side), bound = cmp.getOperands().get(1-side);
        if (!(index instanceof IrInstruction) || !index.getType().equals(IrType.I32)) return false;
        IrInstruction phi = (IrInstruction)index;
        if (phi.getOp() != PHI || !header.getInstructions().contains(phi)) return false;
        // 与零比较已有 bltz 等单指令形式。常数界限交给原来的立即数选择。
        if (bound instanceof IrConstant) return false;
        for (IrBasicBlock block : loop) if (block.getInstructions().contains(bound)) return false;
        IrInstruction.Predicate pred = cmp.getPredicate();
        int step;
        if (side == 0 ? (onTrue ? pred == SLT : pred == SGE) : (onTrue ? pred == SGT : pred == SLE)) step = 1;
        else if (side == 0 ? (onTrue ? pred == SGT : pred == SLE) : (onTrue ? pred == SLT : pred == SGE)) step = -1;
        else return false;

        IrValue start = phi.getOperands().get(phi.getTargets().indexOf(before));
        for (int i = 0; i < phi.getOperands().size(); i++) {
            if (phi.getTargets().get(i) == before) continue;
            IrValue next = phi.getOperands().get(i);
            if (next == phi) continue; // continue 可以保持原值，但任何回边都不能跳过终点。
            if (!(next instanceof IrInstruction)) return false;
            IrInstruction update = (IrInstruction)next;
            int pos = update.getOperands().indexOf(phi);
            if (pos < 0 || update.getOp() != ADD && !(pos == 0 && update.getOp() == SUB)) return false;
            IrValue amount = update.getOperands().get(1-pos);
            if (!(amount instanceof IrConstant)) return false;
            int delta = ((IrConstant)amount).getValue();
            if ((update.getOp() == SUB ? -delta : delta) != step) return false;
        }
        // 初值已越界时令 end=start，保留零轮退出；其余情况下每轮等价于 index!=bound。
        IrInstruction enter = new IrInstruction(IrType.I1, ir.name(), ICMP, List.of(start,bound),
                List.of(), null, step > 0 ? SLT : SGT);
        IrInstruction end = new IrInstruction(IrType.I32, ir.name(), SELECT, List.of(enter,bound,start), List.of(), null, null);
        before.getInstructions().addAll(before.getInstructions().size()-1, List.of(enter,end));
        IrInstruction test = new IrInstruction(IrType.I1, ir.name(), ICMP, List.of(index,end),
                List.of(), null, onTrue ? NE : EQ);
        header.getInstructions().add(header.getInstructions().size()-1, test);
        IrTransforms.end(header).setOperand(0, test);
        return true;
    }
}
