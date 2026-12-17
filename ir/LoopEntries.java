package ir;

import java.util.*;
import static ir.IrInstruction.Op.PHI;

// 给循环建立独立入口，入口里的计算只在真正进入循环的路径上执行。
class LoopEntries {
    static void normalize(IrFunction f, IrTransforms ir) {
        ControlFlow flow = new ControlFlow(f);
        for (IrBasicBlock header : flow.loops.keySet()) {
            if (flow.preheader(header) != null || header == f.getBlocks().get(0)) continue;
            Set<IrBasicBlock> outside = new LinkedHashSet<>(flow.predecessors.get(header));
            outside.removeAll(flow.loops.get(header));
            if (outside.isEmpty()) continue;

            IrBasicBlock entry = ir.block();
            for (IrInstruction phi : header.getInstructions()) {
                if (phi.getOp() != PHI) continue;
                List<IrBasicBlock> preds = new ArrayList<>();
                List<IrValue> args = new ArrayList<>();
                for (int i = phi.getTargets().size()-1; i >= 0; i--) {
                    if (!outside.contains(phi.getTargets().get(i))) continue;
                    preds.add(phi.getTargets().get(i));
                    args.add(phi.getOperands().get(i));
                    phi.removeIncoming(i);
                }
                // 不同路径上可能有不同初值。入口先选出初值，循环头仍保留原来的回边值。
                IrValue start = args.get(0);
                if (new HashSet<>(args).size() > 1) {
                    IrInstruction merged = new IrInstruction(phi.getType(), ir.name(), PHI, args, preds, null, null);
                    entry.addInstruction(merged);
                    start = merged;
                }
                phi.addIncoming(entry, start);
            }
            for (IrBasicBlock pred : outside) IrTransforms.redirect(IrTransforms.end(pred), header, entry);
            entry.addInstruction(IrTransforms.jump(header));
            f.getBlocks().add(f.getBlocks().indexOf(header), entry);
        }
    }
}
