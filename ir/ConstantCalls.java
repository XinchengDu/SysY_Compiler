package ir;

import java.util.*;
import static ir.IrInstruction.Op.*;

class ConstantCalls {
    private final Map<IrFunction, Map<List<Integer>, IrConstant>> memo = new HashMap<>();

    static IrValue calculate(IrInstruction inst, List<IrValue> args) {
        return IrOptimizer.fold(new IrInstruction(inst.getType(), inst.getName(), inst.getOp(),
                args, List.of(), null, inst.getPredicate()));
    }

    IrConstant evaluate(IrFunction f, List<IrValue> args) {
        return evaluate(f, args, new int[]{10000}, 0);
    }

    private IrConstant evaluate(IrFunction f, List<IrValue> args, int[] fuel, int depth) {
        if (f.isDeclaration() || f.getReturnType().getKind() != IrType.Kind.INTEGER || depth >= 64) return null;
        Map<IrValue, IrValue> env = new HashMap<>();
        List<Integer> key = new ArrayList<>();
        for (int i = 0; i < args.size(); i++) {
            if (!(args.get(i) instanceof IrConstant)) return null;
            key.add(((IrConstant) args.get(i)).getValue());
            env.put(f.getParameters().get(i), args.get(i));
        }
        Map<List<Integer>, IrConstant> cache = memo.computeIfAbsent(f, k -> new HashMap<>());
        if (cache.containsKey(key)) return cache.get(key);
        IrBasicBlock block = f.getBlocks().get(0);
        IrBasicBlock pred = null;
        while (fuel[0] > 0) {
            // 同一块的 phi 同时读取上一条边上的值；先全部读取，再统一更新。
            Map<IrValue, IrValue> incoming = new HashMap<>();
            for (IrInstruction phi : block.getInstructions()) {
                if (phi.getOp() != PHI) break;
                int edge = phi.getTargets().indexOf(pred);
                if (edge < 0) return null;
                IrValue val = phi.getOperands().get(edge);
                incoming.put(phi, env.getOrDefault(val, val));
            }
            env.putAll(incoming);
            for (IrInstruction inst : block.getInstructions()) {
                if (--fuel[0] < 0) return null;
                if (inst.getOp() == PHI) continue;
                List<IrValue> values = new ArrayList<>();
                for (IrValue v : inst.getOperands()) {
                    IrValue value = env.getOrDefault(v, v);
                    if (!(value instanceof IrConstant)) return null;
                    values.add(value);
                }
                if (inst.getOp() == BR) {
                    int edge = values.isEmpty() || ((IrConstant) values.get(0)).getValue() != 0 ? 0 : 1;
                    pred = block;
                    block = inst.getTargets().get(edge);
                    break;
                }
                if (inst.getOp() == RET) {
                    IrConstant result = (IrConstant) values.get(0);
                    cache.put(key, result);
                    return result;
                }
                IrValue result;
                switch (inst.getOp()) {
                    case CALL: result = evaluate(inst.getCallee(), values, fuel, depth + 1); break;
                    case AND: case SHL: case ASHR: case LSHR: case ADD: case SUB: case MUL: case SDIV: case UDIV: case SREM: case UREM:
                    case ICMP: case SELECT: case ZEXT: case TRUNC:
                        result = calculate(inst, values);
                        break;
                    default: return null; // 内存访问、I/O 等行为留给运行时。
                }
                if (!(result instanceof IrConstant)) return null;
                env.put(inst, result);
            }
        }
        return null;
    }
}
