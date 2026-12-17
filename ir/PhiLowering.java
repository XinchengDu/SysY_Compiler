package ir;

import java.util.*;
import static ir.IrInstruction.Op.*;

public class PhiLowering {
    public static IrFunction lower(IrFunction source) {
        boolean needed = source.getBlocks().stream().flatMap(b -> b.getInstructions().stream())
                .anyMatch(inst -> inst.getOp() == PHI);
        if (!needed) return source;

        // 仅后端使用此副本，输出的优化后 IR 保留标准 phi 形式。
        IrTransforms ir = new IrTransforms();
        IrFunction f = new IrFunction(source.getName(), source.getReturnType());
        f.getParameters().addAll(source.getParameters());
        f.getBlocks().addAll(ir.copy(source.getBlocks(), new HashMap<>(), new HashMap<>()));
        Map<IrValue, IrValue> replacements = new HashMap<>();
        IrBasicBlock entry = f.getBlocks().get(0);
        for (IrBasicBlock join : new ArrayList<>(f.getBlocks())) {
            List<IrInstruction> phis = new ArrayList<>();
            for (IrInstruction inst : join.getInstructions()) {
                if (inst.getOp() == PHI) phis.add(inst);
            }
            Map<IrBasicBlock, IrBasicBlock> split = new HashMap<>();
            for (IrInstruction phi : phis) {
                IrInstruction slot = new IrInstruction(IrType.pointer(phi.getType()), ir.name(), ALLOCA,
                        List.of(), List.of(), null, null);
                entry.addAlloca(slot);
                IrInstruction snapshot = new IrInstruction(phi.getType(), ir.name(), LOAD, List.of(slot), List.of(), null, null);
                join.getInstructions().set(join.getInstructions().indexOf(phi), snapshot);
                replacements.put(phi, snapshot);
                // 每个来源都用旧的 SSA 快照，即使 a、b 在回边互换，也不会读到刚覆盖的 a。
                // 后端把这些未逃逸槽纳入冲突图，只有寄存器不足时才真正落栈。
                for (int i = 0; i < phi.getOperands().size(); i++) {
                    IrBasicBlock pred = phi.getTargets().get(i);
                    IrBasicBlock edge = pred;
                    if (IrTransforms.end(pred).getTargets().size() > 1) {
                        edge = split.get(pred);
                        if (edge == null) {
                            edge = ir.block();
                            edge.addInstruction(IrTransforms.jump(join));
                            IrTransforms.redirect(IrTransforms.end(pred), join, edge);
                            f.getBlocks().add(f.getBlocks().indexOf(pred) + 1, edge);
                            split.put(pred, edge);
                        }
                    }
                    List<IrInstruction> body = edge.getInstructions();
                    body.add(body.size() - 1, new IrInstruction(IrType.VOID, null, STORE,
                            List.of(phi.getOperands().get(i), slot), List.of(), null, null));
                }
            }
        }
        IrTransforms.replace(f, replacements);
        return f;
    }
}
