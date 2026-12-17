package ir;

import java.util.*;

import static ir.IrInstruction.Op.*;

class LoopRecurrences {
    private final IrTransforms ir;
    private final AvailableValues available;

    LoopRecurrences(IrTransforms ir, AvailableValues available) {
        this.ir = ir;
        this.available = available;
    }

    void run(IrFunction f) {
        Set<IrInstruction> cached = new HashSet<>();
        ControlFlow flow = new ControlFlow(f);
        // 拆块后回边和支配关系会变化，每次变换后重新分析。
        while (cacheOneCall(f, flow, cached)) {
            flow = new ControlFlow(f);
        }
        for (IrBasicBlock header : flow.loops.keySet()) {
            IrBasicBlock before = flow.preheader(header);
            if (before == null || flow.predecessors.get(header).size() != 2) continue;
            List<IrBasicBlock> preds = flow.predecessors.get(header);
            IrBasicBlock latch = preds.get(0) == before ? preds.get(1) : preds.get(0);
            advanceAddresses(f, flow.loops.get(header), header, before, latch);
        }
    }

    private Set<IrValue> definitions(Set<IrBasicBlock> loop) {
        Set<IrValue> values = new HashSet<>();
        for (IrBasicBlock block : loop) values.addAll(block.getInstructions());
        return values;
    }

    private boolean cacheOneCall(IrFunction f, ControlFlow flow, Set<IrInstruction> cached) {
        for (IrBasicBlock header : flow.loops.keySet()) {
            IrBasicBlock before = flow.preheader(header);
            if (before == null || flow.predecessors.get(header).size() != 2) continue;
            List<IrBasicBlock> preds = flow.predecessors.get(header);
            IrBasicBlock latch = preds.get(0) == before ? preds.get(1) : preds.get(0);
            Set<IrBasicBlock> loop = flow.loops.get(header);
            Set<IrValue> varying = definitions(loop);
            for (IrBasicBlock block : loop) {
                if (block == header || !flow.dominates(block, latch)) continue;
                for (IrInstruction call : block.getInstructions()) {
                    if (call.getOp() == CALL && call.hasResult() && available.isPure(call.getCallee())
                            && Collections.disjoint(varying, call.getOperands()) && cached.add(call)) {
                        cache(f, header, before, latch, block, call);
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private void cache(IrFunction f, IrBasicBlock header, IrBasicBlock before, IrBasicBlock latch,
                       IrBasicBlock block, IrInstruction call) {
        IrBasicBlock compute = ir.block();
        IrBasicBlock rest = ir.block();
        List<IrInstruction> body = block.getInstructions();
        int at = body.indexOf(call);
        rest.getInstructions().addAll(body.subList(at + 1, body.size()));
        body.subList(at, body.size()).clear();
        for (IrBasicBlock next : IrTransforms.end(rest).getTargets()) {
            for (IrInstruction phi : next.getInstructions()) {
                if (phi.getOp() == PHI) IrTransforms.redirect(phi, block, rest);
            }
        }
        int index = f.getBlocks().indexOf(block) + 1;
        f.getBlocks().add(index, compute);
        f.getBlocks().add(index + 1, rest);
        IrBasicBlock back = latch == block ? rest : latch;
        List<IrBasicBlock> edges = List.of(before, back);
        IrInstruction first = new IrInstruction(IrType.I1, ir.name(), PHI,
                List.of(new IrConstant(IrType.I1, 1), new IrConstant(IrType.I1, 0)), edges, null, null);
        IrInstruction previous = new IrInstruction(call.getType(), ir.name(), PHI,
                List.of(new IrConstant(call.getType(), 0), call), edges, null, null);
        IrInstruction result = new IrInstruction(call.getType(), ir.name(), PHI,
                List.of(call, previous), List.of(compute, block), null, null);

        // 仅在原调用点第一次到达时求值。循环执行零次或提前退出时，不会提前执行递归或除法。
        IrTransforms.replace(f, Map.of(call, result));
        previous.setOperand(1, result);
        header.getInstructions().add(0, first);
        header.getInstructions().add(0, previous);
        block.addInstruction(new IrInstruction(IrType.VOID, null, BR, List.of(first), List.of(compute, rest), null, null));
        compute.addInstruction(call);
        compute.addInstruction(IrTransforms.jump(rest));
        rest.getInstructions().add(0, result);
    }

    private void advanceAddresses(IrFunction f, Set<IrBasicBlock> loop, IrBasicBlock header,
                                  IrBasicBlock before, IrBasicBlock latch) {
        Set<IrValue> varying = definitions(loop);
        Map<IrValue, Map<IrInstruction, IrInstruction>> pointers = new HashMap<>();
        for (IrBasicBlock block : loop) {
            for (IrInstruction gep : new ArrayList<>(block.getInstructions())) {
                if (gep.getOp() != GEP) continue;
                List<IrValue> args = gep.getOperands();
                IrValue base = args.get(0);
                IrValue index = args.get(args.size()-1);
                if (varying.contains(base) || !(index instanceof IrInstruction)) continue;
                IrInstruction counter = (IrInstruction) index;
                // a[i-1]、a[i]、a[i+1] 共用指向 a[i] 的游标，常量差留给访存指令。
                int offset = 0;
                if (counter.getOp() == ADD || counter.getOp() == SUB) {
                    List<IrValue> terms = counter.getOperands();
                    int c = terms.get(1) instanceof IrConstant ? 1 : 0;
                    if (!(terms.get(c) instanceof IrConstant) || !(terms.get(1-c) instanceof IrInstruction)
                            || counter.getOp() == SUB && c == 0) continue;
                    offset = ((IrConstant)terms.get(c)).getValue();
                    if (counter.getOp() == SUB) offset = -offset;
                    counter = (IrInstruction)terms.get(1-c);
                }
                if (counter.getOp() != PHI || !header.getInstructions().contains(counter)) continue;
                IrValue start = counter.getOperands().get(counter.getTargets().indexOf(before));
                IrValue back = counter.getOperands().get(counter.getTargets().indexOf(latch));
                if (!(back instanceof IrInstruction)) continue;
                IrInstruction update = (IrInstruction) back;
                if (update.getOp() != ADD && update.getOp() != SUB) continue;
                List<IrValue> op = update.getOperands();
                int side = op.indexOf(counter);
                if (side < 0 || (update.getOp() == SUB && side != 0) || !(op.get(1-side) instanceof IrConstant)) continue;
                int step = ((IrConstant) op.get(1-side)).getValue();
                if (update.getOp() == SUB) step = -step;

                Map<IrInstruction, IrInstruction> byIndex = pointers.computeIfAbsent(base, k -> new HashMap<>());
                IrInstruction ptr = byIndex.get(counter);
                if (ptr == null) {
                    // 首地址在循环前计算，回边只移动固定的元素数。
                    List<IrValue> initArgs = new ArrayList<>(args);
                    initArgs.set(args.size()-1, start);
                    IrInstruction initial = new IrInstruction(gep.getType(), ir.name(), GEP, initArgs, List.of(), null, null);
                    ptr = new IrInstruction(gep.getType(), ir.name(), PHI, List.of(initial, initial),
                            List.of(before, latch), null, null);
                    IrInstruction next = new IrInstruction(gep.getType(), ir.name(), GEP,
                            List.of(ptr, new IrConstant(IrType.I32, step)), List.of(), null, null);
                    ptr.setOperand(1, next);
                    byIndex.put(counter, ptr);
                    varying.add(ptr);
                    varying.add(next);
                    before.getInstructions().add(before.getInstructions().size()-1, initial);
                    latch.getInstructions().add(latch.getInstructions().size()-1, next);
                    header.getInstructions().add(0, ptr);
                }
                IrValue address = ptr;
                if (offset != 0) {
                    IrInstruction displaced = new IrInstruction(gep.getType(), ir.name(), GEP,
                            List.of(ptr, new IrConstant(IrType.I32, offset)), List.of(), null, null);
                    block.getInstructions().add(block.getInstructions().indexOf(gep), displaced);
                    varying.add(displaced);
                    address = displaced;
                }
                block.getInstructions().remove(gep);
                IrTransforms.replace(f, Map.of(gep, address));
            }
        }
    }
}
