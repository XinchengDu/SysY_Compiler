package ir;

import java.util.*;
import static ir.IrInstruction.Op.*;

// 每行描述一个循环变量下一轮的值，例如 (x,y) -> (y,x+y)。
// 最后一列乘以常数 1，循环不变量各占一列，跨多轮后仍按同一组输入求值。
class AffineRecurrence {
    private final List<IrValue> inputs;
    private final int[][] step;

    private AffineRecurrence(List<IrValue> inputs, int[][] step) {
        this.inputs = inputs;
        this.step = step;
    }

    static AffineRecurrence analyze(List<IrInstruction> phis, List<IrInstruction> body, IrBasicBlock latch) {
        Set<IrValue> local = new HashSet<>(body);
        List<IrValue> inputs = new ArrayList<>(phis);
        for (IrInstruction phi : phis) {
            if (!phi.getType().equals(IrType.I32)) return null;
        }
        // 仅允许在 i32 上做可组合的运算；乘数和左移位数都必须是常量。
        for (IrInstruction inst : body) {
            List<IrValue> args = inst.getOperands();
            if (!inst.getType().equals(IrType.I32)) return null;
            switch (inst.getOp()) {
                case ADD: case SUB: break;
                case MUL:
                    if (!(args.get(0) instanceof IrConstant) && !(args.get(1) instanceof IrConstant)) return null;
                    break;
                case SHL:
                    if (!(args.get(1) instanceof IrConstant)) return null;
                    break;
                default: return null;
            }
            for (IrValue v : args) addInput(inputs, local, v);
        }
        for (IrInstruction phi : phis) addInput(inputs, local, phi.getOperands().get(phi.getTargets().indexOf(latch)));
        // 限制矩阵大小，避免由大量独立变量组成的循环拖慢编译。
        if (inputs.size() > 12) return null;
        int n = inputs.size() + 1;
        Map<IrValue, int[]> forms = new HashMap<>();
        int[][] matrix = identity(n);
        for (int i = 0; i < inputs.size(); i++) forms.put(inputs.get(i), matrix[i]);
        for (IrInstruction inst : body) {
            IrValue a = inst.getOperands().get(0), b = inst.getOperands().get(1);
            int[] left = form(a, forms, n), right = form(b, forms, n);
            int[] result = new int[n];
            for (int j = 0; j < n; j++) {
                switch (inst.getOp()) {
                    case ADD: result[j] = left[j] + right[j]; break;
                    case SUB: result[j] = left[j] - right[j]; break;
                    case MUL: result[j] = a instanceof IrConstant ? left[n-1] * right[j] : left[j] * right[n-1]; break;
                    case SHL: result[j] = left[j] << right[n-1]; break;
                    default: throw new IllegalStateException();
                }
            }
            forms.put(inst, result);
        }
        for (int i = 0; i < phis.size(); i++) {
            IrInstruction phi = phis.get(i);
            matrix[i] = form(phi.getOperands().get(phi.getTargets().indexOf(latch)), forms, n);
        }
        return new AffineRecurrence(inputs, matrix);
    }

    private static void addInput(List<IrValue> inputs, Set<IrValue> local, IrValue value) {
        if (!(value instanceof IrConstant) && !local.contains(value) && !inputs.contains(value)) inputs.add(value);
    }

    private static int[] form(IrValue value, Map<IrValue, int[]> forms, int n) {
        if (!(value instanceof IrConstant)) return forms.get(value);
        int[] row = new int[n];
        row[n-1] = ((IrConstant)value).getValue();
        return row;
    }

    private static int[][] identity(int n) {
        int[][] rows = new int[n][n];
        for (int i = 0; i < n; i++) rows[i][i] = 1;
        return rows;
    }

    private int[][] multiply(int[][] a, int[][] b) {
        int n = a.length;
        int[][] c = new int[n][n];
        for (int i = 0; i < n; i++) {
            for (int k = 0; k < n; k++) {
                if (a[i][k] == 0) continue;
                for (int j = 0; j < n; j++) c[i][j] += a[i][k] * b[k][j];
            }
        }
        return c;
    }

    void advance(IrTransforms ir, IrBasicBlock dest, List<IrInstruction> phis, Map<IrValue, IrValue> state, long count) {
        // 在编译期按二进制拆分轮数。Java int 的回绕恰好保留原 i32 运算的低 32 位。
        int[][] power = step, total = identity(step.length);
        while (count != 0) {
            if ((count & 1) != 0) total = multiply(total, power);
            count >>>= 1;
            if (count != 0) power = multiply(power, power);
        }
        List<IrValue> args = arguments(state);
        for (int i = 0; i < phis.size(); i++) {
            state.put(phis.get(i), linear(ir, dest, total[i], args));
        }
    }

    // 若 T = I + D 且 D³ = 0，对任意运行时轮数 n 都有 T^n = I + nD + C(n,2)D²。
    // 它同时覆盖固定步长、用上一轮的变量累加以及计数器先增再用等写法。
    List<int[][]> differences() {
        int[][] first = new int[step.length][];
        for (int i = 0; i < step.length; i++) {
            first[i] = step[i].clone();
            first[i][i]--;
        }
        int[][] second = multiply(first, first);
        for (int[] row : multiply(second, first)) for (int k : row) if (k != 0) return List.of();
        return List.of(first, second);
    }

    void sum(IrTransforms ir, IrBasicBlock dest, List<IrInstruction> phis, Map<IrValue, IrValue> state,
             List<int[][]> differences, IrValue count) {
        List<IrValue> args = arguments(state);
        IrValue pairs = null;
        IrConstant one = new IrConstant(IrType.I32, 1);
        for (int i = 0; i < phis.size(); i++) {
            IrValue first = linear(ir, dest, differences.get(0)[i], args);
            IrValue result = emit(ir, dest, ADD, args.get(i), emit(ir, dest, MUL, count, first));
            IrValue second = linear(ir, dest, differences.get(1)[i], args);
            if (!(second instanceof IrConstant) || ((IrConstant)second).getValue() != 0) {
                if (pairs == null) {
                    // 偶因子先除以 2，再乘奇因子，避免 n*(n-1) 提前溢出。
                    IrValue half = emit(ir, dest, LSHR, count, one);
                    IrValue odd = emit(ir, dest, ADD, emit(ir, dest, SUB, count, one), emit(ir, dest, AND, count, one));
                    pairs = emit(ir, dest, MUL, half, odd);
                }
                result = emit(ir, dest, ADD, result, emit(ir, dest, MUL, pairs, second));
            }
            state.put(phis.get(i), result);
        }
    }

    private List<IrValue> arguments(Map<IrValue, IrValue> state) {
        List<IrValue> args = new ArrayList<>();
        for (IrValue v : inputs) args.add(state.getOrDefault(v, v));
        return args;
    }

    IrValue difference(IrTransforms ir, IrBasicBlock dest, int[] row, Map<IrValue, IrValue> state) {
        return linear(ir, dest, row, arguments(state));
    }

    private IrValue linear(IrTransforms ir, IrBasicBlock dest, int[] row, List<IrValue> args) {
        int offset = row[inputs.size()];
        IrValue result = null;
        for (int j = 0; j < args.size(); j++) {
            int k = row[j];
            IrValue arg = args.get(j);
            if (k == 0) continue;
            if (arg instanceof IrConstant) {
                offset += k * ((IrConstant)arg).getValue();
            } else if (k == -1 && result != null) {
                result = emit(ir, dest, SUB, result, arg);
            } else {
                IrValue term = emit(ir, dest, MUL, arg, new IrConstant(IrType.I32, k));
                result = result == null ? term : emit(ir, dest, ADD, result, term);
            }
        }
        IrConstant c = new IrConstant(IrType.I32, offset);
        return result == null ? c : emit(ir, dest, ADD, result, c);
    }

    private IrValue emit(IrTransforms ir, IrBasicBlock dest, IrInstruction.Op op, IrValue a, IrValue b) {
        IrInstruction inst = new IrInstruction(IrType.I32, ir.name(), op, List.of(a,b), List.of(), null, null);
        IrValue folded = IrOptimizer.fold(inst);
        if (folded != null) return folded;
        dest.addInstruction(inst);
        return inst;
    }
}
