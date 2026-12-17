package ir;

import java.util.*;

import static ir.IrInstruction.Op.*;

class GlobalOptimizer {
    private final ControlFlow flow;
    private final Set<IrValue> privateSlots = new HashSet<>();

    GlobalOptimizer(IrFunction function) {
        flow = new ControlFlow(function);
    }

    void run() {
        forwardSingleStores();
        // 去掉已无用途的栈槽写入，否则 GCM 会把它们误当成计算结果必须保留的用途。
        IrOptimizer.removeDeadCode(flow.order);
        hoistInvariantLoads();
        numberExpressions();
        schedule();
    }

    private void forwardSingleStores() {
        // 前端把标量也放在栈里。若栈槽地址未逃逸、只有一次赋值，且赋值支配读取，
        // 就能直接使用赋入的 SSA 值，使不同基本块里的计算具有相同的操作数。
        Map<IrValue, IrInstruction> store = new HashMap<>();
        Map<IrInstruction, IrBasicBlock> location = new HashMap<>();
        Set<IrValue> escaped = new HashSet<>();
        for (IrBasicBlock block : flow.order) {
            for (IrInstruction inst : block.getInstructions()) {
                List<IrValue> args = inst.getOperands();
                if (inst.getOp() == ALLOCA && inst.getType().getElementType().getKind() == IrType.Kind.INTEGER) {
                    privateSlots.add(inst);
                }
                if (inst.getOp() == STORE) {
                    IrValue slot = args.get(1);
                    store.put(slot, store.containsKey(slot) ? null : inst);
                    location.put(inst, block);
                    escaped.add(args.get(0));
                } else if (inst.getOp() != LOAD) {
                    escaped.addAll(args);
                }
            }
        }
        privateSlots.removeAll(escaped);

        Set<IrInstruction> seenStores = new HashSet<>();
        Map<IrValue, IrValue> replacements = new HashMap<>();
        for (IrBasicBlock block : flow.order) {
            Iterator<IrInstruction> iter = block.getInstructions().iterator();
            while (iter.hasNext()) {
                IrInstruction inst = iter.next();
                IrOptimizer.replaceOperands(inst, replacements);
                if (inst.getOp() == STORE) {
                    seenStores.add(inst);
                } else if (inst.getOp() == LOAD) {
                    IrValue slot = inst.getOperands().get(0);
                    IrInstruction def = store.get(slot);
                    if (privateSlots.contains(slot) && seenStores.contains(def)
                            && flow.dominates(location.get(def), block)) {
                        replacements.put(inst, def.getOperands().get(0));
                        iter.remove();
                    }
                }
            }
        }
    }

    private void hoistInvariantLoads() {
        List<IrBasicBlock> headers = new ArrayList<>(flow.loops.keySet());
        // 内层先处理。移到内层前置块的读取，仍可能是外层循环的不变量。
        headers.sort(Comparator.comparingInt((IrBasicBlock block) -> flow.loopDepth.get(block)).reversed());
        for (IrBasicBlock header : headers) {
            IrBasicBlock before = flow.preheader(header);
            if (before == null) {
                continue;
            }
            Set<IrBasicBlock> members = flow.loops.get(header);
            Set<IrValue> written = new HashSet<>();
            for (IrBasicBlock block : members) {
                for (IrInstruction inst : block.getInstructions()) {
                    if (inst.getOp() == STORE) {
                        written.add(inst.getOperands().get(1));
                    }
                }
            }
            List<IrInstruction> hoisted = new ArrayList<>();
            for (IrBasicBlock block : members) {
                Iterator<IrInstruction> iter = block.getInstructions().iterator();
                while (iter.hasNext()) {
                    IrInstruction inst = iter.next();
                    if (inst.getOp() == LOAD) {
                        IrValue slot = inst.getOperands().get(0);
                        // 栈槽在函数入口分配，未逃逸。函数调用和数组写入都无法改动它。
                        if (privateSlots.contains(slot) && !written.contains(slot)) {
                            hoisted.add(inst);
                            iter.remove();
                        }
                    }
                }
            }
            List<IrInstruction> body = before.getInstructions();
            body.addAll(body.size() - 1, hoisted);
        }
    }

    private boolean movable(IrInstruction inst) {
        switch (inst.getOp()) {
            case ADD: case SUB: case MUL: case ICMP: case GEP: case ZEXT: case TRUNC:
                return true;
            case SDIV: case SREM: case UDIV: case UREM:
                // 代码可能被提到分支条件之前，包括循环执行零次的路径。
                // 仅允许已知非零除数，有符号运算额外排除 MIN_VALUE / -1。
                IrValue divisor = inst.getOperands().get(1);
                if (!(divisor instanceof IrConstant)) {
                    return false;
                }
                int value = ((IrConstant) divisor).getValue();
                return value != 0 && (value != -1 || inst.getOp() == UDIV || inst.getOp() == UREM);
            default:
                return false;
        }
    }

    private void numberExpressions() {
        Map<String, IrValue> numbers = new HashMap<>();
        Map<IrValue, IrValue> replacements = new HashMap<>();
        for (IrBasicBlock block : flow.order) {
            Iterator<IrInstruction> iter = block.getInstructions().iterator();
            while (iter.hasNext()) {
                IrInstruction inst = iter.next();
                IrOptimizer.replaceOperands(inst, replacements);
                if (movable(inst)) {
                    IrValue first = numbers.putIfAbsent(IrOptimizer.expressionKey(inst), inst);
                    if (first != null) {
                        // 两个定义可以来自并列分支。下一步 GCM 会把代表指令放到支配所有用途的位置。
                        replacements.put(inst, first);
                        iter.remove();
                    }
                }
            }
        }
    }

    private void schedule() {
        Map<IrValue, IrBasicBlock> earliest = new HashMap<>();
        Map<IrInstruction, IrBasicBlock> placement = new HashMap<>();
        Map<IrInstruction, Integer> position = new HashMap<>();
        List<IrInstruction> order = new ArrayList<>();
        for (IrBasicBlock block : flow.order) {
            List<IrInstruction> body = block.getInstructions();
            for (int i = 0; i < body.size(); i++) {
                IrInstruction inst = body.get(i);
                order.add(inst);
                position.put(inst, i);
                placement.put(inst, block);
                IrBasicBlock first = block;
                if (movable(inst)) {
                    first = flow.order.get(0);
                    // 最早也要等到所有操作数都已定义，取其中最深的支配块。
                    for (IrValue operand : inst.getOperands()) {
                        IrBasicBlock def = earliest.get(operand);
                        if (def != null && flow.dominates(first, def)) {
                            first = def;
                        }
                    }
                }
                earliest.put(inst, first);
            }
        }

        Map<IrValue, IrBasicBlock> useBlock = new HashMap<>();
        for (int i = order.size() - 1; i >= 0; i--) {
            IrInstruction inst = order.get(i);
            IrBasicBlock target = placement.get(inst);
            if (movable(inst) && useBlock.containsKey(inst)) {
                // 最晚位置是所有用途的最近公共支配块。沿支配链优先选循环层数少的块，
                // 层数相同选最晚位置，既能外提循环不变量，也能把单分支使用的值下沉。
                IrBasicBlock last = useBlock.get(inst);
                target = last;
                for (IrBasicBlock b = last; flow.loopDepth.get(target) > 0 && b != earliest.get(inst);
                     b = flow.parent.get(b)) {
                    IrBasicBlock parent = flow.parent.get(b);
                    if (flow.loopDepth.get(parent) < flow.loopDepth.get(target)) {
                        target = parent;
                    }
                }
                placement.put(inst, target);
            }
            for (IrValue operand : inst.getOperands()) {
                useBlock.merge(operand, target, flow::commonDominator);
            }
        }
        rebuildBlocks(order, placement, position);
    }

    private void rebuildBlocks(List<IrInstruction> order, Map<IrInstruction, IrBasicBlock> placement,
                               Map<IrInstruction, Integer> position) {
        // 每个插入位置表示“原来第 i 条指令之前”。反向传递同块内最早使用位置，
        // 再按定义顺序放入对应位置，保证先定义后使用，同时保持读写和调用的顺序。
        Map<IrBasicBlock, Map<Integer, List<IrInstruction>>> insertions = new HashMap<>();
        Map<IrInstruction, Integer> firstUse = new HashMap<>();
        for (int i = order.size() - 1; i >= 0; i--) {
            IrInstruction inst = order.get(i);
            IrBasicBlock target = placement.get(inst);
            List<IrInstruction> body = target.getInstructions();
            int original = position.get(inst);
            int slot = original;
            if (movable(inst)) {
                boolean stayed = original < body.size() && body.get(original) == inst;
                slot = Math.min(stayed ? original : body.size() - 1,
                        firstUse.getOrDefault(inst, Integer.MAX_VALUE));
                insertions.computeIfAbsent(target, key -> new HashMap<>())
                        .computeIfAbsent(slot, key -> new ArrayList<>()).add(inst);
            }
            for (IrValue operand : inst.getOperands()) {
                if (placement.get(operand) == target) {
                    firstUse.merge((IrInstruction) operand, slot, Math::min);
                }
            }
        }

        for (IrBasicBlock block : flow.order) {
            List<IrInstruction> original = block.getInstructions();
            List<IrInstruction> result = new ArrayList<>();
            Map<Integer, List<IrInstruction>> slots = insertions.getOrDefault(block, Collections.emptyMap());
            for (int i = 0; i < original.size(); i++) {
                List<IrInstruction> at = slots.get(i);
                if (at != null) {
                    for (int j = at.size() - 1; j >= 0; j--) {
                        result.add(at.get(j));
                    }
                }
                if (!movable(original.get(i))) {
                    result.add(original.get(i));
                }
            }
            original.clear();
            original.addAll(result);
        }
    }
}
