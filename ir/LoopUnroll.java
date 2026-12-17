package ir;

import java.util.*;
import static ir.IrInstruction.Op.*;

class LoopUnroll {
    private final IrTransforms ir;
    LoopUnroll(IrTransforms ir) { this.ir = ir; }

    boolean run(IrFunction f) {
        ControlFlow flow = new ControlFlow(f);
        List<IrBasicBlock> headers = new ArrayList<>(flow.loops.keySet());
        headers.sort(Comparator.comparingInt(h -> flow.loops.get(h).size()));
        for (IrBasicBlock header : headers) {
            Set<IrBasicBlock> members = flow.loops.get(header);
            IrBasicBlock before = flow.preheader(header);
            IrInstruction branch = IrTransforms.end(header);
            if (before == null || branch.getTargets().size() != 2) continue;
            boolean enterOnTrue = members.contains(branch.getTargets().get(0));
            IrBasicBlock exit = branch.getTargets().get(enterOnTrue ? 1 : 0);
            if (members.contains(exit) || !members.contains(branch.getTargets().get(enterOnTrue ? 0 : 1))) continue;

            List<IrBasicBlock> preds = flow.predecessors.get(header);
            if (preds.size() != 2) continue;
            IrBasicBlock latch = preds.get(0) == before ? preds.get(1) : preds.get(0);
            if (IrTransforms.end(latch).getTargets().size() != 1) continue;
            boolean singleExit = true;
            int size = 0;
            for (IrBasicBlock b : members) {
                size += b.getInstructions().size();
                if (b == header) continue;
                for (IrBasicBlock next : IrTransforms.end(b).getTargets()) {
                    if (!members.contains(next)) singleExit = false;
                }
            }
            if (!singleExit) continue;
            int count = tripCount(branch.getOperands().get(0), header, before, latch, enterOnTrue);
            if (count < 0 || (long)size * (count + 1) > 512) continue;
            expand(f, members, header, before, latch, exit, branch.getTargets().get(enterOnTrue ? 0 : 1), count);
            return true;
        }
        return false;
    }

    private int tripCount(IrValue condition, IrBasicBlock header, IrBasicBlock before, IrBasicBlock latch, boolean enterOnTrue) {
        if (!(condition instanceof IrInstruction)) return -1;
        IrInstruction cmp = (IrInstruction)condition;
        if (cmp.getOp() != ICMP) return -1;
        for (int side = 0; side < 2; side++) {
            IrValue v = cmp.getOperands().get(side);
            IrValue limit = cmp.getOperands().get(1 - side);
            if (!(limit instanceof IrConstant) || !(v instanceof IrInstruction)) continue;
            IrInstruction phi = (IrInstruction)v;
            if (phi.getOp() != PHI || !header.getInstructions().contains(phi)) continue;
            IrValue initial = phi.getOperands().get(phi.getTargets().indexOf(before));
            IrValue back = phi.getOperands().get(phi.getTargets().indexOf(latch));
            if (!(initial instanceof IrConstant) || !(back instanceof IrInstruction)) continue;
            IrInstruction step = (IrInstruction)back;
            if (step.getOp() != ADD && step.getOp() != SUB) continue;
            List<IrValue> args = new ArrayList<>(step.getOperands());
            int variable = args.indexOf(phi);
            if (variable < 0 || !(args.get(1-variable) instanceof IrConstant)) continue;
            IrValue current = initial;
            // 按 IR 的位宽和有符号比较逐步试算，避免用数学公式误判溢出或负步长。
            for (int i = 0; i <= 64; i++) {
                List<IrValue> test = new ArrayList<>(cmp.getOperands());
                test.set(side, current);
                IrConstant flag = (IrConstant)ConstantCalls.calculate(cmp, test);
                if ((flag.getValue() != 0) != enterOnTrue) return i;
                args.set(variable, current);
                current = ConstantCalls.calculate(step, args);
            }
        }
        return -1;
    }

    private void expand(IrFunction f, Set<IrBasicBlock> members, IrBasicBlock header, IrBasicBlock before,
                        IrBasicBlock latch, IrBasicBlock exit, IrBasicBlock bodyEntry, int count) {
        List<IrBasicBlock> source = new ArrayList<>(f.getBlocks());
        source.retainAll(members);
        List<IrInstruction> phis = new ArrayList<>();
        Map<IrValue, IrValue> incoming = new HashMap<>();
        for (IrInstruction inst : header.getInstructions()) {
            if (inst.getOp() != PHI) continue;
            phis.add(inst);
            incoming.put(inst, inst.getOperands().get(inst.getTargets().indexOf(before)));
        }
        IrBasicBlock tail = before;
        List<IrBasicBlock> expanded = new ArrayList<>();
        Map<IrValue, IrValue> finalValues = new HashMap<>();
        IrBasicBlock finalHeader = null;
        for (int i = 0; i <= count; i++) {
            // 最后一次仍执行循环头，例如条件求值前发生的输出或函数调用也要保留。
            boolean finished = i == count;
            Map<IrBasicBlock, IrBasicBlock> blocks = new HashMap<>();
            Map<IrValue, IrValue> values = new HashMap<>();
            List<IrBasicBlock> copies = ir.copy(finished ? List.of(header) : source, blocks, values);
            IrBasicBlock head = blocks.get(header);
            IrTransforms.redirect(IrTransforms.end(tail), header, head);
            Map<IrValue, IrValue> replace = new HashMap<>();
            for (IrInstruction phi : phis) {
                replace.put(values.get(phi), incoming.get(phi));
                head.getInstructions().remove(values.get(phi));
                values.put(phi, incoming.get(phi));
            }
            for (IrBasicBlock copy : copies) {
                for (IrInstruction inst : copy.getInstructions()) IrOptimizer.replaceOperands(inst, replace);
            }
            head.getInstructions().set(head.getInstructions().size() - 1,
                    IrTransforms.jump(finished ? exit : blocks.get(bodyEntry)));
            expanded.addAll(copies);
            if (finished) {
                finalHeader = head;
                finalValues = values;
            } else {
                tail = blocks.get(latch);
                IrTransforms.redirect(IrTransforms.end(tail), head, header);
                for (IrInstruction phi : phis) {
                    IrValue back = phi.getOperands().get(phi.getTargets().indexOf(latch));
                    incoming.put(phi, values.getOrDefault(back, back));
                }
            }
        }
        for (IrInstruction inst : exit.getInstructions()) {
            if (inst.getOp() == PHI) IrTransforms.redirect(inst, header, finalHeader);
        }
        int index = f.getBlocks().indexOf(before) + 1;
        f.getBlocks().addAll(index, expanded);
        f.getBlocks().removeAll(members);
        IrTransforms.replace(f, finalValues);
    }
}
