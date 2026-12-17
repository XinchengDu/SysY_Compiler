package ir;

import java.util.*;
import static ir.IrInstruction.Op.*;

class IrTransforms {
    private int serial;

    String name() { return "%opt" + serial++; }
    IrBasicBlock block() { return new IrBasicBlock("optb" + serial++); }

    static IrInstruction end(IrBasicBlock block) {
        List<IrInstruction> body = block.getInstructions();
        return body.get(body.size() - 1);
    }

    static IrInstruction jump(IrBasicBlock target) {
        return new IrInstruction(IrType.VOID, null, BR, List.of(), List.of(target), null, null);
    }

    static void redirect(IrInstruction inst, IrBasicBlock from, IrBasicBlock to) {
        for (int i = 0; i < inst.getTargets().size(); i++) {
            if (inst.getTargets().get(i) == from) inst.setTarget(i, to);
        }
    }

    static void replace(IrFunction f, Map<IrValue, IrValue> values) {
        for (IrBasicBlock block : f.getBlocks()) {
            for (IrInstruction inst : block.getInstructions()) IrOptimizer.replaceOperands(inst, values);
        }
    }

    // 先建块和指令，再修正操作数。回边、前向跳转以及相互依赖的 phi 都可以引用副本。
    List<IrBasicBlock> copy(List<IrBasicBlock> source, Map<IrBasicBlock, IrBasicBlock> blocks,
                            Map<IrValue, IrValue> values) {
        List<IrBasicBlock> result = new ArrayList<>();
        for (IrBasicBlock old : source) {
            IrBasicBlock fresh = block();
            blocks.put(old, fresh);
            result.add(fresh);
        }
        for (IrBasicBlock old : source) {
            for (IrInstruction inst : old.getInstructions()) {
                List<IrBasicBlock> targets = new ArrayList<>();
                for (IrBasicBlock target : inst.getTargets()) targets.add(blocks.getOrDefault(target, target));
                IrInstruction fresh = new IrInstruction(inst.getType(), inst.hasResult() ? name() : null,
                        inst.getOp(), inst.getOperands(), targets, inst.getCallee(), inst.getPredicate());
                blocks.get(old).getInstructions().add(fresh);
                if (inst.hasResult()) values.put(inst, fresh);
            }
        }
        for (IrBasicBlock block : result) {
            for (IrInstruction inst : block.getInstructions()) {
                for (int i = 0; i < inst.getOperands().size(); i++) {
                    IrValue value = inst.getOperands().get(i);
                    inst.setOperand(i, values.getOrDefault(value, value));
                }
            }
        }
        return result;
    }

    // 把常量偏移地址放到对应访存前，寄存器分配也按新顺序计算基址的活跃区间。
    void sinkAddresses(IrFunction f) {
        Map<IrValue, Integer> uses = new HashMap<>();
        for (IrBasicBlock block : f.getBlocks()) {
            for (IrInstruction inst : block.getInstructions()) {
                for (IrValue v : inst.getOperands()) uses.merge(v, 1, Integer::sum);
            }
        }
        for (IrBasicBlock block : f.getBlocks()) {
            List<IrInstruction> body = block.getInstructions();
            Set<IrInstruction> candidates = new HashSet<>();
            Map<IrInstruction, IrInstruction> move = new HashMap<>();
            Map<IrInstruction, Integer> accesses = new HashMap<>();
            for (IrInstruction inst : body) {
                if (inst.getOp() == GEP) {
                    List<IrValue> args = inst.getOperands();
                    IrValue index = args.get(args.size()-1);
                    if (index instanceof IrConstant) {
                        int width = inst.getType().getElementType().equals(IrType.I32) ? 4 : 1;
                        int offset = ((IrConstant)index).getValue() * width;
                        // 重复使用的循环游标地址也可以分开写进每条 lw/sw，无需另外占一个寄存器。
                        if (uses.getOrDefault(inst, 0) == 1 || args.get(0) instanceof IrInstruction
                                && ((IrInstruction)args.get(0)).getOp() == PHI
                                && offset >= Short.MIN_VALUE && offset <= Short.MAX_VALUE) candidates.add(inst);
                    }
                }
                if (inst.getOp() == CALL) candidates.clear();
                if (inst.getOp() == LOAD || inst.getOp() == STORE) {
                    IrValue address = inst.getOperands().get(inst.getOp() == LOAD ? 0 : 1);
                    if (candidates.contains(address)) {
                        move.put(inst, (IrInstruction)address);
                        accesses.merge((IrInstruction)address, 1, Integer::sum);
                    }
                }
            }
            // 全部使用都必须是本块内的访存；跨调用、跨块或传递地址时保留原定义。
            move.values().removeIf(gep -> !accesses.get(gep).equals(uses.get(gep)));
            if (move.isEmpty()) continue;
            Set<IrInstruction> moved = new HashSet<>(move.values());
            List<IrInstruction> ordered = new ArrayList<>();
            for (IrInstruction inst : body) {
                if (moved.contains(inst)) continue;
                IrInstruction gep = move.get(inst);
                if (gep != null) {
                    if (accesses.merge(gep, -1, Integer::sum) > 0) {
                        gep = new IrInstruction(gep.getType(), name(), GEP, gep.getOperands(), List.of(), null, null);
                        inst.setOperand(inst.getOp() == LOAD ? 0 : 1, gep);
                    }
                    ordered.add(gep);
                }
                ordered.add(inst);
            }
            body.clear();
            body.addAll(ordered);
        }
    }

    static void simplifyBlocks(IrFunction f) {
        boolean changed;
        do {
            changed = false;
            Map<IrBasicBlock, Set<IrBasicBlock>> preds = new HashMap<>();
            for (IrBasicBlock b : f.getBlocks()) {
                for (IrBasicBlock next : end(b).getTargets()) {
                    preds.computeIfAbsent(next, k -> new LinkedHashSet<>()).add(b);
                }
            }
            for (IrBasicBlock b : f.getBlocks()) {
                IrInstruction term = end(b);
                if (term.getTargets().size() != 1) continue;
                IrBasicBlock next = term.getTargets().get(0);
                if (next == b || next == f.getBlocks().get(0)) continue;
                if (preds.get(next).size() == 1 && next.getInstructions().get(0).getOp() != PHI) {
                    b.getInstructions().remove(term);
                    b.getInstructions().addAll(next.getInstructions());
                    for (IrBasicBlock after : end(b).getTargets()) {
                        for (IrInstruction phi : after.getInstructions()) {
                            if (phi.getOp() == PHI) redirect(phi, next, b);
                        }
                    }
                    f.getBlocks().remove(next);
                } else if (b != f.getBlocks().get(0) && b.getInstructions().size() == 1
                        && next.getInstructions().get(0).getOp() != PHI) {
                    for (IrBasicBlock pred : preds.get(b)) redirect(end(pred), b, next);
                    f.getBlocks().remove(b);
                } else {
                    continue;
                }
                changed = true;
                break;
            }
        } while (changed);
    }
}
