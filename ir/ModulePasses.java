package ir;

import java.util.*;
import static ir.IrInstruction.Op.*;

class ModulePasses {
    private final IrTransforms ir = new IrTransforms();

    void localize(IrModule module) {
        Map<IrValue, Set<IrFunction>> users = new HashMap<>();
        boolean mainCalled = false;
        for (IrFunction f : module.getFunctions()) {
            for (IrBasicBlock b : f.getBlocks()) {
                for (IrInstruction inst : b.getInstructions()) {
                    if (inst.getOp() == CALL && inst.getCallee().getName().equals("main")) mainCalled = true;
                    for (IrValue v : inst.getOperands()) {
                        if (v instanceof IrGlobalVariable) users.computeIfAbsent(v, k -> new HashSet<>()).add(f);
                    }
                }
            }
        }
        Iterator<IrGlobalVariable> globals = module.getGlobalVariables().iterator();
        while (globals.hasNext()) {
            IrGlobalVariable g = globals.next();
            Set<IrFunction> owners = users.get(g);
            if (owners == null) {
                globals.remove();
                continue;
            }
            if (owners.size() != 1 || g.getObjectType().getKind() != IrType.Kind.INTEGER) continue;
            IrFunction f = owners.iterator().next();
            // main 只进入一次，初值只需写入一次。其它函数里的 static 要保留跨调用状态。
            if (!f.getName().equals("main") || mainCalled) continue;
            IrInstruction slot = new IrInstruction(g.getType(), ir.name(), ALLOCA, List.of(), List.of(), null, null);
            IrBasicBlock entry = f.getBlocks().get(0);
            entry.addAlloca(slot);
            int i = entry.getInstructions().indexOf(slot);
            entry.getInstructions().add(i + 1, new IrInstruction(IrType.VOID, null, STORE,
                    List.of(g.getInitialValues().get(0), slot), List.of(), null, null));
            IrTransforms.replace(f, Map.of(g, slot));
            globals.remove();
        }
    }

    void inline(IrModule module) {
        Set<IrFunction> recursive = new HashSet<>();
        for (IrFunction f : module.getFunctions()) {
            if (recursive(f)) recursive.add(f);
        }
        for (IrFunction caller : module.getFunctions()) {
            if (caller.isDeclaration()) continue;
            // 限制每个调用者的累计复制量，避免多层包装函数使代码指数膨胀。
            int budget = 500;
            boolean changed;
            do {
                changed = false;
                outer:
                for (IrBasicBlock block : caller.getBlocks()) {
                    for (IrInstruction call : block.getInstructions()) {
                        if (call.getOp() != CALL || call.getCallee().isDeclaration()) continue;
                        IrFunction callee = call.getCallee();
                        int size = callee.getBlocks().stream().mapToInt(b -> b.getInstructions().size()).sum();
                        if (size > budget || recursive.contains(callee)) continue;
                        // 大数组在调用点才需要。内联到递归函数会让每层递归都多占一份数组空间。
                        if (recursive.contains(caller) && hasStackArray(callee)) continue;
                        inlineAt(caller, block, call);
                        budget -= Math.max(size, 1);
                        changed = true;
                        break outer;
                    }
                }
            } while (changed && budget > 0);
            IrTransforms.simplifyBlocks(caller);
        }
    }

    private boolean hasStackArray(IrFunction f) {
        for (IrBasicBlock block : f.getBlocks()) {
            for (IrInstruction inst : block.getInstructions()) {
                if (inst.getOp() == ALLOCA && inst.getType().getElementType().getKind() == IrType.Kind.ARRAY) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean recursive(IrFunction f) {
        Deque<IrFunction> pending = new ArrayDeque<>();
        Set<IrFunction> seen = new HashSet<>();
        pending.add(f);
        while (!pending.isEmpty()) {
            for (IrBasicBlock b : pending.remove().getBlocks()) {
                for (IrInstruction inst : b.getInstructions()) {
                    if (inst.getOp() != CALL) continue;
                    if (inst.getCallee() == f) return true;
                    if (seen.add(inst.getCallee())) pending.add(inst.getCallee());
                }
            }
        }
        return false;
    }

    private void inlineAt(IrFunction caller, IrBasicBlock block, IrInstruction call) {
        IrFunction callee = call.getCallee();
        Map<IrValue, IrValue> args = new HashMap<>();
        for (int i = 0; i < callee.getParameters().size(); i++) {
            args.put(callee.getParameters().get(i), call.getOperands().get(i));
        }
        List<IrBasicBlock> copies = ir.copy(callee.getBlocks(), new HashMap<>(), args);
        IrBasicBlock rest = ir.block();
        List<IrInstruction> body = block.getInstructions();
        int at = body.indexOf(call);
        rest.getInstructions().addAll(body.subList(at + 1, body.size()));
        body.subList(at, body.size()).clear();
        block.addInstruction(IrTransforms.jump(copies.get(0)));

        IrInstruction slot = null;
        IrBasicBlock entry = caller.getBlocks().get(0);
        if (call.hasResult()) {
            slot = new IrInstruction(IrType.pointer(call.getType()), ir.name(), ALLOCA, List.of(), List.of(), null, null);
            entry.addAlloca(slot);
        }
        for (IrBasicBlock copy : copies) {
            // 栈对象统一在入口分配；初始化仍留在调用发生的位置。
            copy.getInstructions().removeIf(inst -> {
                if (inst.getOp() != ALLOCA) return false;
                entry.addAlloca(inst);
                return true;
            });
            IrInstruction ret = IrTransforms.end(copy);
            if (ret.getOp() == RET) {
                copy.getInstructions().remove(ret);
                if (slot != null) copy.addInstruction(new IrInstruction(IrType.VOID, null, STORE,
                        List.of(ret.getOperands().get(0), slot), List.of(), null, null));
                copy.addInstruction(IrTransforms.jump(rest));
            }
        }
        int index = caller.getBlocks().indexOf(block) + 1;
        caller.getBlocks().addAll(index, copies);
        caller.getBlocks().add(index + copies.size(), rest);
        if (slot != null) {
            IrInstruction result = new IrInstruction(call.getType(), ir.name(), LOAD, List.of(slot), List.of(), null, null);
            rest.getInstructions().add(0, result);
            IrTransforms.replace(caller, Map.of(call, result));
        }
    }

    void discardUnusedFunctions(IrModule module) {
        Deque<IrFunction> work = new ArrayDeque<>();
        for (IrFunction f : module.getFunctions()) {
            if (f.getName().equals("main")) work.add(f);
        }
        if (work.isEmpty()) return;
        Set<IrFunction> live = new HashSet<>();
        while (!work.isEmpty()) {
            IrFunction f = work.remove();
            if (!live.add(f)) continue;
            for (IrBasicBlock b : f.getBlocks()) {
                for (IrInstruction inst : b.getInstructions()) {
                    if (inst.getOp() == CALL) work.add(inst.getCallee());
                }
            }
        }
        module.getFunctions().removeIf(f -> !f.isDeclaration() && !live.contains(f));
    }

    // 把直接返回自身调用结果的边接回函数入口，实参通过 phi 同时更新。
    // 仍有栈对象时保留原调用，以免下一层覆盖上一层传入的局部数组。
    private void eliminateTailRecursion(IrFunction f) {
        IrBasicBlock entry = f.getBlocks().get(0);
        List<IrBasicBlock> tails = new ArrayList<>();
        for (IrBasicBlock block : f.getBlocks()) {
            List<IrInstruction> body = block.getInstructions();
            for (IrInstruction inst : body) if (inst.getOp() == ALLOCA) return;
            IrInstruction ret = IrTransforms.end(block);
            if (ret.getTargets().contains(entry)) return;
            if (ret.getOp() != RET || body.size() < 2) continue;
            IrInstruction call = body.get(body.size()-2);
            if (call.getOp() == CALL && call.getCallee() == f &&
                    (ret.getOperands().isEmpty() || ret.getOperands().get(0) == call)) tails.add(block);
        }
        if (tails.isEmpty()) return;
        IrBasicBlock before = ir.block();
        before.addInstruction(IrTransforms.jump(entry));
        List<IrInstruction> phis = new ArrayList<>();
        Map<IrValue, IrValue> replace = new HashMap<>();
        for (IrValue parameter : f.getParameters()) {
            IrInstruction phi = new IrInstruction(parameter.getType(), ir.name(), PHI, List.of(parameter),
                    List.of(before), null, null);
            phis.add(phi);
            replace.put(parameter, phi);
        }
        IrTransforms.replace(f, replace);
        for (IrBasicBlock block : tails) {
            List<IrInstruction> body = block.getInstructions();
            body.remove(body.size()-1);
            IrInstruction call = body.remove(body.size()-1);
            for (int i = 0; i < phis.size(); i++) phis.get(i).addIncoming(block, call.getOperands().get(i));
            block.addInstruction(IrTransforms.jump(entry));
        }
        entry.getInstructions().addAll(0, phis);
        f.getBlocks().add(0, before);
    }

    void finish(IrModule module) {
        for (IrFunction f : module.getFunctions()) {
            if (!f.isDeclaration()) {
                new Mem2Reg(ir).run(f);
                eliminateTailRecursion(f);
            }
        }
        AvailableValues reuse = new AvailableValues(module);
        ConstantLoops constants = new ConstantLoops();
        for (IrFunction f : module.getFunctions()) {
            if (f.isDeclaration()) continue;
            int unswitched = 0;
            for (int round = 0; round < 6; round++) {
                reuse.run(f);
                new SparseConstants().run(f);
                if (new StrengthReduction(ir).run(f)) {
                    reuse.run(f);
                    new SparseConstants().run(f);
                }
                IrOptimizer.removeDeadCode(f.getBlocks());
                IrTransforms.simplifyBlocks(f);
                if (round == 5) break;
                if (unswitched < 2 && new LoopUnswitch(ir).run(f)) {
                    unswitched++;
                    new SparseConstants().run(f); // 两份循环各自删去刚断开的边及其 phi 来源
                    continue;
                }
                if (!new LoopMemory(ir, reuse).run(f) && !new CountedLoops(ir).run(f) && !new LoopUnroll(ir).run(f)) break;
            }
            new LoopRecurrences(ir, reuse).run(f);
            IrOptimizer.removeDeadCode(f.getBlocks());
            new LoopLoadForwarding(ir).run(f);
            if (new ConditionalMoves().run(f, ir)) IrTransforms.simplifyBlocks(f);
            LoopEntries.normalize(f, ir);
            boolean advanced = new LoopExitDistances(ir).run(f);
            if (new PartialUnroll(ir).run(f) || advanced) {
                new SparseConstants().run(f);
                reuse.run(f);
                IrTransforms.simplifyBlocks(f);
            }
            IrOptimizer.removeDeadCode(f.getBlocks());
            if (constants.run(f)) {
                new SparseConstants().run(f);
                IrTransforms.simplifyBlocks(f);
                IrOptimizer.removeDeadCode(f.getBlocks());
            }
            new LoopEndTests(ir).run(f);
            IrOptimizer.removeDeadCode(f.getBlocks());
            ir.sinkAddresses(f);
        }
        discardUnusedFunctions(module);
    }
}
