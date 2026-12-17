package ir;

import java.util.*;
import static ir.IrInstruction.Op.*;

// 已知初值的纯整数循环有时没有简单的轮数公式。实际走到出口后才能替换循环，
// 遇到未知输入、除零或预算用尽就保留原图；预算由整个模块共享。
class ConstantLoops {
    private int remaining = 8_000_000;

    boolean run(IrFunction f) {
        boolean changed = false;
        Set<IrBasicBlock> tried = new HashSet<>();
        while (remaining > 0) {
            ControlFlow flow = new ControlFlow(f);
            List<IrBasicBlock> headers = new ArrayList<>(flow.loops.keySet());
            headers.sort(Comparator.comparingInt(h -> flow.loops.get(h).size()));
            boolean folded = false;
            for (IrBasicBlock head : headers) {
                if (!tried.add(head)) continue;
                IrBasicBlock before = flow.preheader(head);
                if (before != null && fold(f, head, before, flow.loops.get(head))) {
                    folded = true;
                    changed = true;
                    break;
                }
            }
            if (!folded) break;
        }
        return changed;
    }

    private boolean fold(IrFunction f, IrBasicBlock head, IrBasicBlock before, Set<IrBasicBlock> loop) {
        Set<IrValue> local = new HashSet<>();
        IrBasicBlock exit = null, exiting = null;
        int maxSize = 0;
        for (IrBasicBlock block : loop) {
            List<IrInstruction> ops = block.getInstructions();
            maxSize = Math.max(maxSize, ops.size());
            local.addAll(ops);
            for (IrInstruction inst : ops) {
                if (inst.getOp() == BR) continue;
                if (inst.getType().getKind() != IrType.Kind.INTEGER || inst.getOp() == LOAD || inst.getOp() == CALL) return false;
            }
            for (IrBasicBlock target : IrTransforms.end(block).getTargets()) {
                if (loop.contains(target)) continue;
                if (exit != null) return false;
                exit = target;
                exiting = block;
            }
        }
        if (exit == null) return false;
        Map<IrValue,Integer> values = new HashMap<>();
        for (IrBasicBlock block : loop) {
            for (IrInstruction inst : block.getInstructions()) {
                for (IrValue v : inst.getOperands()) {
                    if (v instanceof IrConstant) values.put(v, ((IrConstant)v).getValue());
                    else if (!local.contains(v)) return false;
                }
            }
        }
        Integer[] pending = new Integer[maxSize];
        IrBasicBlock block = head, pred = before;
        int budget = Math.min(remaining, 2_000_000);
        while (block != exit) {
            List<IrInstruction> ops = block.getInstructions();
            if (budget < ops.size()) return false;
            budget -= ops.size();
            remaining -= ops.size();
            int i = 0;
            // 回边上的 phi 同时取旧值，避免把交换或交叉依赖算成顺序赋值。
            while (ops.get(i).getOp() == PHI) {
                IrInstruction phi = ops.get(i);
                pending[i] = values.get(phi.getOperands().get(phi.getTargets().indexOf(pred)));
                if (pending[i] == null) return false;
                i++;
            }
            for (int j = 0; j < i; j++) values.put(ops.get(j), pending[j]);
            for (; i < ops.size()-1; i++) {
                IrInstruction inst = ops.get(i);
                List<IrValue> args = inst.getOperands();
                int a = values.get(args.get(0));
                int b = args.size() > 1 ? values.get(args.get(1)) : 0;
                int c = args.size() > 2 ? values.get(args.get(2)) : 0;
                Integer n = IrOptimizer.calculateInteger(inst, a, b, c);
                if (n == null) return false;
                int width = inst.getType().getBitWidth();
                values.put(inst, width == 32 ? n : n & ((1 << width)-1));
            }
            IrInstruction branch = IrTransforms.end(block);
            pred = block;
            int edge = branch.getOperands().isEmpty() || values.get(branch.getOperands().get(0)) != 0 ? 0 : 1;
            block = branch.getTargets().get(edge);
        }
        Map<IrValue,IrValue> result = new HashMap<>();
        for (IrValue v : local) {
            if (values.containsKey(v)) result.put(v, new IrConstant(v.getType(), values.get(v)));
        }
        IrTransforms.redirect(IrTransforms.end(before), head, exit);
        for (IrInstruction inst : exit.getInstructions()) if (inst.getOp() == PHI) IrTransforms.redirect(inst, exiting, before);
        f.getBlocks().removeAll(loop);
        IrTransforms.replace(f, result);
        return true;
    }
}
