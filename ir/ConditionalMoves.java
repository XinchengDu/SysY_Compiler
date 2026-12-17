package ir;

import java.util.*;
import static ir.IrInstruction.Op.*;

// 循环中的 min/max、条件赋值等短分支可以用 select 表示，MIPS 用 movn/movz 实现。
class ConditionalMoves {
    boolean run(IrFunction f, IrTransforms ir) {
        ControlFlow flow = new ControlFlow(f);
        boolean changed = false;
        for (IrBasicBlock head : flow.order) {
            IrInstruction branch = IrTransforms.end(head);
            if (flow.loopDepth.get(head) == 0 || branch.getTargets().size() != 2) continue;
            IrBasicBlock yes = branch.getTargets().get(0), no = branch.getTargets().get(1);
            if (yes == no || yes == head || no == head) continue;
            IrBasicBlock a = successor(yes), b = successor(no);
            IrBasicBlock join = a == no ? no : b == yes ? yes : a == b ? a : null;
            if (join == null || join == head || flow.predecessors.get(join).size() != 2) continue;
            if (!safeArm(yes, join, head, flow) || !safeArm(no, join, head, flow)) continue;
            List<IrInstruction> joinOps = join.getInstructions();
            IrInstruction phi = joinOps.get(0);
            if (phi.getOp() != PHI || joinOps.get(1).getOp() == PHI || !phi.getType().equals(IrType.I32)) continue;
            IrValue onTrue = phi.getOperands().get(phi.getTargets().indexOf(yes == join ? head : yes));
            IrValue onFalse = phi.getOperands().get(phi.getTargets().indexOf(no == join ? head : no));
            head.getInstructions().remove(branch);
            for (IrBasicBlock arm : List.of(yes, no)) {
                if (arm == join) continue;
                List<IrInstruction> ops = arm.getInstructions();
                head.getInstructions().addAll(ops.subList(0, ops.size()-1));
                f.getBlocks().remove(arm);
            }
            IrInstruction select = new IrInstruction(phi.getType(), ir.name(), SELECT,
                    List.of(branch.getOperands().get(0), onTrue, onFalse), List.of(), null, null);
            joinOps.remove(0);
            head.addInstruction(select);
            head.addInstruction(IrTransforms.jump(join));
            flow.predecessors.put(join, List.of(head));
            IrTransforms.replace(f, Map.of(phi, select));
            changed = true;
        }
        return changed;
    }

    private IrBasicBlock successor(IrBasicBlock block) {
        List<IrBasicBlock> targets = IrTransforms.end(block).getTargets();
        return targets.size() == 1 ? targets.get(0) : null;
    }

    private boolean safeArm(IrBasicBlock block, IrBasicBlock join, IrBasicBlock head, ControlFlow flow) {
        if (block == join) return true;
        if (!flow.predecessors.get(block).equals(List.of(head))) return false;
        List<IrInstruction> ops = block.getInstructions();
        if (ops.size() == 1) return true;
        if (ops.size() != 2 || !ops.get(0).getType().equals(IrType.I32)) return false;
        // 两边的表达式都会求值，只接纳一条无副作用且不会触发异常的整数运算。
        switch (ops.get(0).getOp()) {
            case ADD: case SUB: case AND: case SHL: case ASHR: case LSHR: return true;
            default: return false;
        }
    }
}
