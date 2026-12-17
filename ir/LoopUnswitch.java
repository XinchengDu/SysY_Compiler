package ir;

import java.util.*;
import static ir.IrInstruction.Op.*;

// 循环内若总是在判断同一个布尔值，入口分流一次，两份循环各自只保留一条分支。
class LoopUnswitch {
    private final IrTransforms ir;
    LoopUnswitch(IrTransforms ir) { this.ir = ir; }

    boolean run(IrFunction f) {
        ControlFlow flow = new ControlFlow(f);
        for (IrBasicBlock header : flow.loops.keySet()) {
            Set<IrBasicBlock> loop = flow.loops.get(header);
            if (loop.size() < 3 || loop.size() > 7) continue;
            IrBasicBlock before = flow.preheader(header);
            List<IrBasicBlock> edges = IrTransforms.end(header).getTargets();
            if (before == null || edges.size() != 2 || loop.contains(edges.get(0)) == loop.contains(edges.get(1))) continue;
            IrBasicBlock exit = edges.get(loop.contains(edges.get(0)) ? 1 : 0);
            if (flow.predecessors.get(exit).size() != 1 || exit.getInstructions().get(0).getOp() == PHI) continue;
            Set<IrValue> local = new HashSet<>();
            boolean simple = true;
            for (IrBasicBlock block : loop) {
                local.addAll(block.getInstructions());
                if (block != header && (flow.loops.containsKey(block) ||
                        !loop.containsAll(IrTransforms.end(block).getTargets()) || IrTransforms.end(block).getOp() == RET)) simple = false;
            }
            if (!simple || local.size() > 48) continue;
            for (IrBasicBlock b : loop) {
                IrInstruction branch = IrTransforms.end(b);
                if (b == header || branch.getTargets().size() != 2 || branch.getTargets().get(0) == branch.getTargets().get(1)) continue;
                IrValue flag = branch.getOperands().get(0);
                if (local.contains(flag)) {
                    IrInstruction cmp = (IrInstruction)flag;
                    if (cmp.getOp() != ICMP || !Collections.disjoint(cmp.getOperands(), local)) continue;
                    IrInstruction guard = new IrInstruction(IrType.I1, ir.name(), ICMP, cmp.getOperands(), List.of(), null, cmp.getPredicate());
                    before.getInstructions().add(before.getInstructions().size()-1, guard);
                    flag = guard;
                }
                split(f, header, before, exit, loop, b, flag);
                return true;
            }
        }
        return false;
    }

    private void split(IrFunction f, IrBasicBlock header, IrBasicBlock before, IrBasicBlock exit,
                       Set<IrBasicBlock> loop, IrBasicBlock test, IrValue flag) {
        List<IrBasicBlock> source = new ArrayList<>(f.getBlocks());
        source.retainAll(loop);
        Map<IrBasicBlock, IrBasicBlock> blocks = new HashMap<>();
        Map<IrValue, IrValue> values = new HashMap<>();
        List<IrBasicBlock> copies = ir.copy(source, blocks, values);
        IrBasicBlock yes = ir.block(), no = ir.block();
        yes.addInstruction(IrTransforms.jump(header));
        no.addInstruction(IrTransforms.jump(blocks.get(header)));
        before.getInstructions().set(before.getInstructions().size()-1,
                new IrInstruction(IrType.VOID, null, BR, List.of(flag), List.of(yes,no), null, null));
        for (IrInstruction phi : header.getInstructions()) {
            if (phi.getOp() != PHI) continue;
            IrTransforms.redirect(phi, before, yes);
            IrTransforms.redirect((IrInstruction)values.get(phi), before, no);
        }
        IrInstruction branch = IrTransforms.end(test);
        IrBasicBlock other = blocks.get(test);
        test.getInstructions().set(test.getInstructions().size()-1, IrTransforms.jump(branch.getTargets().get(0)));
        other.getInstructions().set(other.getInstructions().size()-1, IrTransforms.jump(blocks.get(branch.getTargets().get(1))));

        // 出口只有原循环头这一条来源。为循环外实际还使用的结果补上两份定义的 phi。
        Map<IrValue, IrValue> merges = new LinkedHashMap<>();
        List<IrBasicBlock> origins = List.of(header, blocks.get(header));
        for (IrBasicBlock block : f.getBlocks()) {
            if (loop.contains(block)) continue;
            for (IrInstruction inst : block.getInstructions()) {
                for (IrValue v : inst.getOperands()) if (values.containsKey(v)) {
                    merges.computeIfAbsent(v, key -> new IrInstruction(key.getType(), ir.name(), PHI,
                            List.of(key, values.get(key)), origins, null, null));
                }
                IrOptimizer.replaceOperands(inst, merges);
            }
        }
        for (IrValue v : merges.values()) exit.getInstructions().add(0, (IrInstruction)v);
        f.getBlocks().add(f.getBlocks().indexOf(header), yes);
        int at = f.getBlocks().indexOf(exit);
        f.getBlocks().add(at, no);
        f.getBlocks().addAll(at+1, copies);
    }
}
