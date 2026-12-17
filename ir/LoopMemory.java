package ir;

import java.util.*;
import static ir.IrInstruction.Op.*;

// 在循环内用 SSA 值保存同一个数组元素。先判断是否进入，再读取，退出时才写回。
class LoopMemory {
    private final IrTransforms ir;
    private final AvailableValues available;

    LoopMemory(IrTransforms ir, AvailableValues available) {
        this.ir = ir;
        this.available = available;
    }

    boolean run(IrFunction f) {
        ControlFlow flow = new ControlFlow(f);
        for (IrBasicBlock header : flow.loops.keySet()) {
            Set<IrBasicBlock> loop = flow.loops.get(header);
            IrInstruction branch = IrTransforms.end(header);
            if (loop.size() != 2 || branch.getTargets().size() != 2) continue;
            boolean onTrue = loop.contains(branch.getTargets().get(0));
            IrBasicBlock body = branch.getTargets().get(onTrue ? 0 : 1);
            IrBasicBlock exit = branch.getTargets().get(onTrue ? 1 : 0);
            if (body == header || !loop.contains(body) || loop.contains(exit)
                    || !IrTransforms.end(body).getTargets().equals(List.of(header))
                    || flow.predecessors.get(exit).size() != 1 || exit.getInstructions().get(0).getOp() == PHI) continue;
            IrBasicBlock before = flow.preheader(header);
            if (before != null && promote(f, header, before, body, exit, onTrue)) return true;
        }
        return false;
    }

    private boolean promote(IrFunction f, IrBasicBlock header, IrBasicBlock before, IrBasicBlock body,
                            IrBasicBlock exit, boolean onTrue) {
        IrInstruction branch = IrTransforms.end(header);
        IrValue condition = branch.getOperands().get(0);
        if (!(condition instanceof IrInstruction)) return false;
        IrInstruction cmp = (IrInstruction)condition;
        if (cmp.getOp() != ICMP || !header.getInstructions().contains(cmp)) return false;
        Map<IrValue, IrValue> initial = new LinkedHashMap<>();
        for (IrInstruction inst : header.getInstructions()) {
            if (inst == branch || inst == cmp) continue;
            if (inst.getOp() != PHI) return false;
            initial.put(inst, inst.getOperands().get(inst.getTargets().indexOf(before)));
        }
        Set<IrValue> local = new HashSet<>(header.getInstructions());
        local.addAll(body.getInstructions());
        Map<IrValue, IrInstruction.Op> first = new LinkedHashMap<>();
        Set<IrValue> writes = new HashSet<>();
        for (IrInstruction inst : body.getInstructions()) {
            if (inst.getOp() == CALL) return false;
            if (inst.getOp() != LOAD && inst.getOp() != STORE) continue;
            IrValue addr = inst.getOperands().get(inst.getOp() == LOAD ? 0 : 1);
            first.putIfAbsent(addr, inst.getOp());
            if (inst.getOp() == STORE) writes.add(addr);
        }
        List<IrValue> cells = new ArrayList<>();
        for (IrValue addr : first.keySet()) {
            if (first.get(addr) != LOAD || addr.getType().getElementType().getKind() != IrType.Kind.INTEGER) continue;
            if (local.contains(addr)) {
                if (!(addr instanceof IrInstruction) || ((IrInstruction)addr).getOp() != GEP
                        || !Collections.disjoint(((IrInstruction)addr).getOperands(), local)) continue;
            }
            boolean safe = true;
            for (IrValue other : first.keySet()) {
                if (addr != other && (writes.contains(addr) || writes.contains(other))
                        && available.mayAlias(addr, other)) safe = false;
            }
            if (safe) cells.add(addr);
        }
        if (cells.isEmpty()) return false;

        IrBasicBlock init = ir.block(), done = ir.block();
        before.getInstructions().remove(IrTransforms.end(before));
        List<IrValue> args = new ArrayList<>();
        for (IrValue v : cmp.getOperands()) args.add(initial.getOrDefault(v, v));
        IrInstruction guard = new IrInstruction(IrType.I1, ir.name(), ICMP, args, List.of(), null, cmp.getPredicate());
        before.addInstruction(guard);
        before.addInstruction(new IrInstruction(IrType.VOID, null, BR, List.of(guard),
                onTrue ? List.of(init, exit) : List.of(exit, init), null, null));
        Map<IrValue, IrValue> current = new HashMap<>(), addresses = new HashMap<>();
        Map<IrValue, IrInstruction> carried = new HashMap<>();
        for (IrValue addr : cells) {
            IrValue base = addr;
            if (local.contains(addr)) {
                base = new IrInstruction(addr.getType(), ir.name(), GEP, ((IrInstruction)addr).getOperands(), List.of(), null, null);
                init.addInstruction((IrInstruction)base);
            }
            addresses.put(addr, base);
            IrType type = addr.getType().getElementType();
            IrInstruction load = new IrInstruction(type, ir.name(), LOAD, List.of(base), List.of(), null, null);
            init.addInstruction(load);
            if (writes.contains(addr)) {
                IrInstruction phi = new IrInstruction(type, ir.name(), PHI, List.of(load,load), List.of(init,body), null, null);
                header.getInstructions().add(0, phi);
                current.put(addr, phi);
                carried.put(addr, phi);
            } else current.put(addr, load);
        }
        init.addInstruction(IrTransforms.jump(header));
        for (IrValue v : initial.keySet()) IrTransforms.redirect((IrInstruction)v, before, init);
        IrTransforms.redirect(branch, exit, done);
        Map<IrValue, IrValue> forwarded = new HashMap<>();
        Iterator<IrInstruction> iter = body.getInstructions().iterator();
        while (iter.hasNext()) {
            IrInstruction inst = iter.next();
            if (inst.getOp() != LOAD && inst.getOp() != STORE) continue;
            IrValue addr = inst.getOperands().get(inst.getOp() == LOAD ? 0 : 1);
            if (!current.containsKey(addr)) continue;
            if (inst.getOp() == LOAD) forwarded.put(inst, current.get(addr));
            else current.put(addr, inst.getOperands().get(0));
            iter.remove();
        }
        for (IrValue addr : cells) {
            if (!writes.contains(addr)) continue;
            IrInstruction phi = carried.get(addr);
            phi.setOperand(1, current.get(addr));
            done.addInstruction(new IrInstruction(IrType.VOID, null, STORE, List.of(phi, addresses.get(addr)), List.of(), null, null));
        }
        done.addInstruction(IrTransforms.jump(exit));
        // 零轮从 before 直接退出，原循环的变量在这条边上仍是初值。
        Map<IrValue, IrValue> outside = new HashMap<>();
        List<IrInstruction> merges = new ArrayList<>();
        for (IrValue phi : initial.keySet()) {
            IrInstruction merge = new IrInstruction(phi.getType(), ir.name(), PHI,
                    List.of(initial.get(phi), phi), List.of(before, done), null, null);
            merges.add(merge);
            outside.put(phi, merge);
        }
        outside.put(cmp, new IrConstant(IrType.I1, onTrue ? 0 : 1));
        for (IrBasicBlock block : f.getBlocks()) {
            if (block != header && block != body)
                for (IrInstruction inst : block.getInstructions()) IrOptimizer.replaceOperands(inst, outside);
        }
        exit.getInstructions().addAll(0, merges);
        f.getBlocks().add(f.getBlocks().indexOf(header), init);
        f.getBlocks().add(f.getBlocks().indexOf(exit), done);
        IrTransforms.replace(f, forwarded);
        return true;
    }
}
