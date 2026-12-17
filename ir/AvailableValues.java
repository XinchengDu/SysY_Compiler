package ir;

import java.util.*;
import static ir.IrInstruction.Op.*;

class AvailableValues {
    private final Set<IrFunction> pure = new HashSet<>();

    AvailableValues(IrModule module) {
        for (IrFunction f : module.getFunctions()) {
            if (!f.isDeclaration()) pure.add(f);
        }
        // 从调用图中逐步排除依赖内存、I/O 或其它非纯函数的函数，递归调用也参与收敛。
        boolean changed;
        do {
            changed = pure.removeIf(f -> {
                for (IrBasicBlock b : f.getBlocks()) {
                    for (IrInstruction inst : b.getInstructions()) {
                        if (inst.getOp() == LOAD || inst.getOp() == STORE ||
                                inst.getOp() == CALL && !pure.contains(inst.getCallee())) return true;
                    }
                }
                return false;
            });
        } while (changed);
    }

    boolean isPure(IrFunction f) { return pure.contains(f); }

    void run(IrFunction f) {
        ControlFlow flow = new ControlFlow(f);
        Map<IrBasicBlock, Map<String, IrValue>> available = new HashMap<>();
        Map<IrBasicBlock, Map<IrValue, IrValue>> memory = new HashMap<>();
        Map<IrValue, IrValue> replacements = new HashMap<>();
        // 父块的最后一个支配树子节点可直接接管它的表，长链上的表达式无需反复复制。
        Map<IrBasicBlock, Integer> children = new HashMap<>();
        for (IrBasicBlock b : flow.order) {
            if (flow.parent.get(b) != b) children.merge(flow.parent.get(b), 1, Integer::sum);
        }
        for (IrBasicBlock block : flow.order) {
            IrBasicBlock parent = flow.parent.get(block);
            boolean last = parent != block && children.merge(parent, -1, Integer::sum) == 0;
            Map<String, IrValue> expr = last ? available.remove(parent)
                    : new HashMap<>(available.getOrDefault(parent, Collections.emptyMap()));
            // 单前驱可以继承内存状态；多路汇合时，其它路径可能已经改写了地址。
            Map<IrValue, IrValue> known = new HashMap<>();
            Map<IrValue, IrValue> inherited = last ? memory.remove(parent) : memory.get(parent);
            if (inherited != null && flow.predecessors.get(block).size() == 1) {
                known = last ? inherited : new HashMap<>(inherited);
            }
            Iterator<IrInstruction> iter = block.getInstructions().iterator();
            while (iter.hasNext()) {
                IrInstruction inst = iter.next();
                IrOptimizer.replaceOperands(inst, replacements);
                List<IrValue> args = inst.getOperands();
                IrValue old = null;
                switch (inst.getOp()) {
                    case LOAD:
                        old = known.putIfAbsent(args.get(0), inst);
                        break;
                    case STORE:
                        IrValue dest = args.get(1);
                        IrValue stored = known.get(dest);
                        if (stored == args.get(0) || stored instanceof IrConstant && args.get(0) instanceof IrConstant
                                && ((IrConstant)stored).getValue() == ((IrConstant)args.get(0)).getValue()) {
                            iter.remove();
                            break;
                        }
                        known.keySet().removeIf(address -> mayAlias(dest, address));
                        known.put(args.get(1), args.get(0));
                        break;
                    case CALL:
                        if (!pure.contains(inst.getCallee())) known.clear();
                        else if (inst.hasResult()) old = expr.putIfAbsent(inst.getCallee().getName() + "/" +
                                IrOptimizer.expressionKey(inst), inst);
                        break;
                    case ALLOCA: case PHI: case BR: case RET: break;
                    default:
                        old = expr.putIfAbsent(IrOptimizer.expressionKey(inst), inst);
                }
                if (old != null) {
                    replacements.put(inst, old);
                    iter.remove();
                }
            }
            if (children.getOrDefault(block, 0) > 0) {
                available.put(block, expr);
                memory.put(block, known);
            }
        }
        IrTransforms.replace(f, replacements);
        for (IrBasicBlock block : f.getBlocks()) removeOverwrittenStores(block);
    }

    private void removeOverwrittenStores(IrBasicBlock block) {
        Set<IrValue> overwritten = new HashSet<>();
        List<IrInstruction> body = block.getInstructions();
        ListIterator<IrInstruction> it = body.listIterator(body.size());
        while (it.hasPrevious()) {
            IrInstruction inst = it.previous();
            if (inst.getOp() == STORE) {
                // 后面必定写同一地址，中间也没有读取它，早先这次写入可以删去。
                if (!overwritten.add(inst.getOperands().get(1))) it.remove();
            } else if (inst.getOp() == LOAD) {
                overwritten.removeIf(address -> mayAlias(address, inst.getOperands().get(0)));
            } else if (inst.getOp() == CALL && !pure.contains(inst.getCallee())) {
                overwritten.clear();
            }
        }
    }

    private IrValue base(IrValue address) {
        while (address instanceof IrInstruction && ((IrInstruction)address).getOp() == GEP) {
            address = ((IrInstruction)address).getOperands().get(0);
        }
        return address;
    }

    boolean mayAlias(IrValue a, IrValue b) {
        // 同一数组（也可以是同一个形参）上，相同元素类型的不同常量偏移不会重叠。
        if (a instanceof IrInstruction && b instanceof IrInstruction && a.getType().equals(b.getType())) {
            IrInstruction x = (IrInstruction)a, y = (IrInstruction)b;
            List<IrValue> p = x.getOperands(), q = y.getOperands();
            if (x.getOp() == GEP && y.getOp() == GEP && p.get(0) == q.get(0) && p.size() == q.size()
                    && (p.size() == 2 || p.size() == 3 && p.get(1) instanceof IrConstant
                    && q.get(1) instanceof IrConstant && ((IrConstant)p.get(1)).getValue() == ((IrConstant)q.get(1)).getValue())) {
                IrValue i = p.get(p.size()-1), j = q.get(q.size()-1);
                if (i instanceof IrConstant && j instanceof IrConstant) {
                    int scale = a.getType().getElementType().equals(IrType.I32) ? 4 : 1;
                    if (((IrConstant)i).getValue()*scale != ((IrConstant)j).getValue()*scale) return false;
                }
            }
        }
        a = base(a);
        b = base(b);
        boolean aKnown = a instanceof IrGlobalVariable || a instanceof IrInstruction && ((IrInstruction)a).getOp() == ALLOCA;
        boolean bKnown = b instanceof IrGlobalVariable || b instanceof IrInstruction && ((IrInstruction)b).getOp() == ALLOCA;
        return a == b || !aKnown || !bKnown;
    }
}
