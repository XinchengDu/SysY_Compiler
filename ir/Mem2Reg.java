package ir;

import java.util.*;
import static ir.IrInstruction.Op.*;

class Mem2Reg {
    private final IrTransforms ir;
    Mem2Reg(IrTransforms ir) { this.ir = ir; }

    void run(IrFunction f) {
        ControlFlow flow = new ControlFlow(f);
        Set<IrValue> slots = new LinkedHashSet<>();
        Set<IrValue> escaped = new HashSet<>();
        Map<IrValue, Set<IrBasicBlock>> writes = new HashMap<>();
        Map<IrValue, Set<IrBasicBlock>> reads = new HashMap<>();
        for (IrBasicBlock b : flow.order) {
            Set<IrValue> assigned = new HashSet<>();
            for (IrInstruction inst : b.getInstructions()) {
                List<IrValue> args = inst.getOperands();
                if (inst.getOp() == ALLOCA && inst.getType().getElementType().getKind() == IrType.Kind.INTEGER) {
                    slots.add(inst);
                }
                if (inst.getOp() == STORE) {
                    assigned.add(args.get(1));
                    writes.computeIfAbsent(args.get(1), k -> new LinkedHashSet<>()).add(b);
                    escaped.add(args.get(0));
                } else if (inst.getOp() == LOAD) {
                    if (!assigned.contains(args.get(0))) reads.computeIfAbsent(args.get(0), k -> new LinkedHashSet<>()).add(b);
                } else {
                    escaped.addAll(args);
                }
            }
        }
        slots.removeAll(escaped);
        if (slots.isEmpty()) return;
        Map<IrBasicBlock, Set<IrBasicBlock>> frontier = new HashMap<>();
        for (IrBasicBlock b : flow.order) {
            if (flow.predecessors.get(b).size() < 2) continue;
            for (IrBasicBlock pred : flow.predecessors.get(b)) {
                for (IrBasicBlock p = pred; p != flow.parent.get(b); p = flow.parent.get(p)) {
                    frontier.computeIfAbsent(p, k -> new LinkedHashSet<>()).add(b);
                }
            }
        }

        Map<IrInstruction, IrValue> phiSlot = new HashMap<>();
        for (IrValue slot : slots) {
            // 从先读后写的块逆向求活跃范围；只在活跃的迭代支配边界插 phi。
            Set<IrBasicBlock> defs = writes.getOrDefault(slot, Collections.emptySet());
            Set<IrBasicBlock> live = new HashSet<>(reads.getOrDefault(slot, Collections.emptySet()));
            Deque<IrBasicBlock> work = new ArrayDeque<>(live);
            while (!work.isEmpty()) {
                for (IrBasicBlock pred : flow.predecessors.get(work.pop())) {
                    if (!defs.contains(pred) && live.add(pred)) work.push(pred);
                }
            }
            Set<IrBasicBlock> placed = new HashSet<>();
            work.addAll(defs);
            while (!work.isEmpty()) {
                for (IrBasicBlock join : frontier.getOrDefault(work.pop(), Collections.emptySet())) {
                    if (!live.contains(join) || !placed.add(join)) continue;
                    List<IrBasicBlock> preds = new ArrayList<>(new LinkedHashSet<>(flow.predecessors.get(join)));
                    IrType type = slot.getType().getElementType();
                    IrInstruction phi = new IrInstruction(type, ir.name(), PHI,
                            Collections.nCopies(preds.size(), new IrConstant(type, 0)), preds, null, null);
                    join.getInstructions().add(0, phi);
                    phiSlot.put(phi, slot);
                    work.push(join);
                }
            }
        }
        Map<IrValue, IrValue> replacements = new HashMap<>();
        Map<IrBasicBlock, Map<IrValue, IrValue>> outgoing = new HashMap<>();
        for (IrBasicBlock b : flow.order) {
            Map<IrValue, IrValue> values = new HashMap<>(outgoing.getOrDefault(flow.parent.get(b), Collections.emptyMap()));
            Iterator<IrInstruction> iter = b.getInstructions().iterator();
            while (iter.hasNext()) {
                IrInstruction inst = iter.next();
                List<IrValue> args = inst.getOperands();
                if (inst.getOp() == PHI) {
                    values.put(phiSlot.get(inst), inst);
                } else if (inst.getOp() == STORE && slots.contains(args.get(1))) {
                    values.put(args.get(1), args.get(0));
                    iter.remove();
                } else if (inst.getOp() == LOAD && slots.contains(args.get(0))) {
                    replacements.put(inst, values.getOrDefault(args.get(0), new IrConstant(inst.getType(), 0)));
                    iter.remove();
                } else if (slots.contains(inst)) {
                    iter.remove();
                }
            }
            outgoing.put(b, values);
        }
        for (Map.Entry<IrInstruction, IrValue> item : phiSlot.entrySet()) {
            IrInstruction phi = item.getKey();
            for (int i = 0; i < phi.getTargets().size(); i++) {
                IrValue val = outgoing.get(phi.getTargets().get(i)).get(item.getValue());
                if (val != null) phi.setOperand(i, val);
            }
        }
        IrTransforms.replace(f, replacements);
    }
}
