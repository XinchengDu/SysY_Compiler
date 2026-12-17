package ir;

import java.util.*;
import static ir.IrInstruction.Op.*;
import static ir.IrInstruction.Predicate.*;

// 小循环原有的完全展开继续使用。这里只处理剩下的直线循环体，把多轮合成一轮。
class PartialUnroll {
    private final IrTransforms ir;

    PartialUnroll(IrTransforms ir) { this.ir = ir; }

    boolean run(IrFunction f) {
        ControlFlow flow = new ControlFlow(f);
        boolean changed = false;
        for (IrBasicBlock header : flow.loops.keySet()) {
            Set<IrBasicBlock> loop = flow.loops.get(header);
            if (loop.size() > 2 || flow.predecessors.get(header).size() != 2) continue;
            IrBasicBlock before = flow.preheader(header);
            IrInstruction branch = IrTransforms.end(header);
            if (before == null || branch.getTargets().size() != 2) continue;
            if (loop.size() == 1) {
                IrBasicBlock latch = peelFirst(f, before, header);
                if (latch != null) {
                    expand(f, before, header, latch, branch.getTargets().get(0) == latch);
                    changed = true;
                }
                continue;
            }
            IrBasicBlock body = branch.getTargets().get(0);
            boolean onTrue = loop.contains(body);
            if (!onTrue) body = branch.getTargets().get(1);
            if (body == header || !loop.contains(body) || loop.contains(branch.getTargets().get(onTrue ? 1 : 0))
                    || !IrTransforms.end(body).getTargets().equals(List.of(header))) continue;
            if (new LoopTestValues(ir).run(f, before, header, body)) changed = true;
            if (expand(f, before, header, body, onTrue)) changed = true;
        }
        return changed;
    }

    // while(1) { 更新; if (...) break; } 先执行再判断。先剥出确实会执行的首轮，
    // 把剩下的部分交给同一套计数和递推分析，保留退出时最后一轮的中间值。
    private IrBasicBlock peelFirst(IrFunction f, IrBasicBlock before, IrBasicBlock header) {
        List<IrInstruction> phis = new ArrayList<>(), ops = new ArrayList<>();
        IrInstruction branch = IrTransforms.end(header);
        IrValue flag = branch.getOperands().get(0);
        if (!(flag instanceof IrInstruction) || !header.getInstructions().contains(flag)
                || branch.getTargets().get(0) == branch.getTargets().get(1)) return null;
        IrInstruction cmp = (IrInstruction)flag;
        if (cmp.getOp() != ICMP) return null;
        for (IrInstruction inst : header.getInstructions()) {
            if (inst == cmp || inst == branch) continue;
            if (inst.getOp() == PHI) phis.add(inst);
            else ops.add(inst);
        }
        if (ops.size() > 20 || phis.size() > 8) return null;
        for (IrInstruction inst : ops) {
            // 只为纯整数循环剥出首轮，短 I/O 循环继续用原来的紧凑代码。
            if (!inst.getType().equals(IrType.I32) && !inst.getType().equals(IrType.I1)
                    || inst.getOp() == LOAD || inst.getOp() == CALL) return null;
        }
        Map<IrValue, IrValue> first = new HashMap<>(), after = new HashMap<>();
        boolean counted = false;
        for (IrInstruction phi : phis) {
            IrValue back = incoming(phi, header);
            if (!phi.getType().equals(IrType.I32) || back == cmp) return null;
            first.put(phi, incoming(phi, before));
            after.put(back, phi);
            if (cmp.getOperands().contains(back) && back instanceof IrInstruction) {
                IrInstruction update = (IrInstruction)back;
                int side = update.getOperands().indexOf(phi);
                if (side >= 0 && (update.getOp() == ADD || side == 0 && update.getOp() == SUB)
                        && !header.getInstructions().contains(update.getOperands().get(1-side))) counted = true;
            }
        }
        if (!counted) return null;
        for (IrValue v : cmp.getOperands()) if (header.getInstructions().contains(v) && !after.containsKey(v)) return null;
        for (IrInstruction inst : ops) if (inst.getOperands().contains(cmp)) return null;

        IrBasicBlock latch = ir.block();
        before.getInstructions().remove(IrTransforms.end(before));
        for (IrInstruction inst : ops) {
            List<IrValue> args = new ArrayList<>();
            for (IrValue v : inst.getOperands()) args.add(first.getOrDefault(v,v));
            IrInstruction copy = new IrInstruction(inst.getType(), inst.hasResult() ? ir.name() : null,
                    inst.getOp(), args, List.of(), inst.getCallee(), inst.getPredicate());
            IrValue folded = IrOptimizer.fold(copy);
            if (folded == null) before.addInstruction(copy);
            first.put(inst, folded == null ? copy : folded);
            latch.addInstruction(inst);
        }
        before.addInstruction(IrTransforms.jump(header));
        latch.addInstruction(IrTransforms.jump(header));
        for (IrInstruction phi : phis) {
            IrValue back = incoming(phi, header);
            phi.setOperand(phi.getTargets().indexOf(before), first.getOrDefault(back,back));
            IrTransforms.redirect(phi, header, latch);
        }
        boolean onTrue = branch.getTargets().get(0) == header;
        Set<IrValue> locals = new HashSet<>(header.getInstructions());
        after.put(cmp, new IrConstant(IrType.I1, onTrue ? 0 : 1));
        for (IrBasicBlock block : f.getBlocks()) {
            if (block == header) continue;
            for (IrInstruction inst : block.getInstructions()) {
                if (block == before && inst.getOp() != PHI) continue;
                for (int i = 0; i < inst.getOperands().size(); i++) {
                    IrValue v = inst.getOperands().get(i);
                    if (!locals.contains(v)) continue;
                    if (!after.containsKey(v)) {
                        IrInstruction last = new IrInstruction(v.getType(), ir.name(), PHI,
                                List.of(first.get(v), v), List.of(before,latch), null, null);
                        header.getInstructions().add(0, last);
                        after.put(v, last);
                    }
                    inst.setOperand(i, after.get(v));
                }
            }
        }
        for (int i = 0; i < cmp.getOperands().size(); i++) {
            IrValue v = cmp.getOperands().get(i);
            if (locals.contains(v)) cmp.setOperand(i, after.get(v));
        }
        header.getInstructions().removeAll(ops);
        IrTransforms.redirect(branch, header, latch);
        f.getBlocks().add(f.getBlocks().indexOf(header)+1, latch);
        return latch;
    }

    private boolean expand(IrFunction f, IrBasicBlock before, IrBasicBlock header, IrBasicBlock body, boolean onTrue) {
        IrInstruction branch = IrTransforms.end(header);
        if (!(branch.getOperands().get(0) instanceof IrInstruction)) return false;
        IrInstruction cmp = (IrInstruction) branch.getOperands().get(0);
        if (cmp.getOp() != ICMP || !header.getInstructions().contains(cmp)) return false;
        List<IrInstruction> phis = new ArrayList<>();
        for (IrInstruction inst : header.getInstructions()) {
            if (inst == cmp || inst == branch) continue;
            if (inst.getOp() != PHI) return false; // 跳过每轮须额外求值的循环条件
            phis.add(inst);
        }
        List<IrInstruction> source = new ArrayList<>(body.getInstructions());
        IrInstruction back = source.remove(source.size() - 1);
        if (source.size() > 20 || phis.size() > 8) return false;
        for (IrInstruction inst : source) {
            // 内建 I/O 逐条复制，仍按源程序的轮次执行；递推求值会拒绝含调用的循环体。
            if (inst.getOp() == CALL && !inst.getCallee().isDeclaration() || inst.getOp() == ALLOCA || inst.getOp() == PHI
                    || inst.getOperands().contains(cmp)) return false;
        }
        for (IrInstruction phi : phis) if (incoming(phi, body) == cmp) return false;

        int side = phis.contains(cmp.getOperands().get(0)) ? 0 : 1;
        IrValue value = cmp.getOperands().get(side);
        IrValue bound = cmp.getOperands().get(1 - side);
        if (!phis.contains(value) || !value.getType().equals(IrType.I32) || body.getInstructions().contains(bound)) return false;
        IrInstruction index = (IrInstruction) value;
        int step = constantStep(index, incoming(index, body));
        int direction = Integer.signum(step);
        IrInstruction.Predicate pred = cmp.getPredicate();
        boolean fixedBounds = incoming(index, before) instanceof IrConstant && bound instanceof IrConstant;
        boolean dynamicLimit = !(bound instanceof IrConstant);
        if (phis.contains(bound) || direction == 0 || step != direction && !fixedBounds
                || dynamicLimit && (onTrue ? pred == SLE || pred == SGE : pred == SLT || pred == SGT)) {
            return new GuardedRecurrence(ir).run(f, before, header, body, phis, source, cmp, onTrue);
        }
        boolean unequal = onTrue ? pred == NE : pred == EQ;
        // 将“界限和计数器交换位置”及“假边进入循环”都归一到计数器的方向。
        boolean less = side == 0 ? direction > 0 : direction < 0;
        IrInstruction.Predicate strict = onTrue ? (less ? SLT : SGT) : (less ? SGE : SLE);
        IrInstruction.Predicate inclusive = onTrue ? (less ? SLE : SGE) : (less ? SGT : SLT);
        if (!unequal && pred != strict) {
            if (pred != inclusive || !(bound instanceof IrConstant)) return false;
            long exclusive = (long)((IrConstant)bound).getValue() + direction;
            if (exclusive < Integer.MIN_VALUE || exclusive > Integer.MAX_VALUE) return false;
            bound = constant((int)exclusive);
        }
        IrValue start = incoming(index, before);
        int factor = source.size() <= 8 ? 8 : 4;
        AffineRecurrence recurrence = AffineRecurrence.analyze(phis, source, body);
        IrInstruction carried = recurrence == null ? independentState(phis, index, body, source) : null;
        if (start instanceof IrConstant && bound instanceof IrConstant) {
            int first = ((IrConstant)start).getValue();
            long distance = ((long)((IrConstant)bound).getValue() - first) * direction;
            long stride = Math.abs((long)step);
            long trips;
            if (unequal && stride == 1) {
                trips = distance & 0xffffffffL;
            } else {
                // i != end 必须恰好落在终点；i < end 可以在最后一轮跨过终点。
                // 用 long 检查最后一次更新，若 i32 会回绕，保留原循环。
                if (unequal && (distance < 0 || distance % stride != 0)) {
                    return new GuardedRecurrence(ir).run(f, before, header, body, phis, source, cmp, onTrue);
                }
                trips = (Math.max(0L, distance) + stride - 1) / stride;
                long last = first + trips * step;
                if (last < Integer.MIN_VALUE || last > Integer.MAX_VALUE) return false;
            }
            if (trips < 2 * factor) return false;
            if (recurrence != null) {
                // 已知总轮数时直接求最后一次循环头的状态，仍从原来的边进入出口。
                Map<IrValue, IrValue> state = new HashMap<>();
                for (IrInstruction phi : phis) state.put(phi, incoming(phi, before));
                header.getInstructions().clear();
                recurrence.advance(ir, header, phis, state, trips);
                header.addInstruction(IrTransforms.jump(branch.getTargets().get(onTrue ? 1 : 0)));
                state.put(cmp, new IrConstant(IrType.I1, onTrue ? 0 : 1));
                f.getBlocks().remove(body);
                IrTransforms.replace(f, state);
                return true;
            }
            if (trips % factor == 0) {
                // 原条件在每一组结束时都有效，不需要生成处理尾数的循环。
                Map<IrValue, IrValue> state = new HashMap<>();
                for (IrInstruction phi : phis) state.put(phi, incoming(phi, body));
                body.getInstructions().remove(back);
                repeat(source, body, body, phis, state, factor - 1);
                if (carried != null && trips >= 64) {
                    finishStableGroup(body, index, state, carried, state.get(carried), constant((int)(first + trips * step)));
                }
                for (IrInstruction phi : phis) phi.setOperand(phi.getTargets().indexOf(body), state.get(phi));
                body.addInstruction(back);
                return true;
            }
        }
        // 后面的动态分组、尾数和求和都按单位步长计算。
        if (step != direction) return false;
        if (recurrence != null) {
            List<int[][]> differences = recurrence.differences();
            if (!differences.isEmpty()) {
                Map<IrValue, IrValue> state = new HashMap<>();
                for (IrInstruction phi : phis) state.put(phi, incoming(phi, before));
                before.getInstructions().remove(IrTransforms.end(before));
                IrValue a = cmp.getOperands().get(0), b = cmp.getOperands().get(1);
                IrValue enter = compare(before, cmp.getPredicate(), state.getOrDefault(a,a), state.getOrDefault(b,b));
                before.addInstruction(branch(enter, onTrue ? body : header, onTrue ? header : body));
                body.getInstructions().clear();
                IrValue count = binary(body, SUB, direction > 0 ? bound : start, direction > 0 ? start : bound);
                recurrence.sum(ir, body, phis, state, differences, count);
                for (IrInstruction phi : phis) phi.setOperand(phi.getTargets().indexOf(body), state.get(phi));
                body.addInstruction(IrTransforms.jump(header));
                // 原循环头现在只负责合并零轮与非零轮的结果。
                header.getInstructions().remove(cmp);
                header.getInstructions().remove(branch);
                header.addInstruction(IrTransforms.jump(branch.getTargets().get(onTrue ? 1 : 0)));
                IrTransforms.replace(f, Map.of(cmp, new IrConstant(IrType.I1, onTrue ? 0 : 1)));
                return true;
            }
        }
        // 其余递推每组用同一个复合表达式，在尾循环逐轮完成余数。
        if (recurrence != null) factor = 32;

        // 已进入循环时，distance 的低位就是不足一组的尾数，即使有符号减法回绕也成立。
        // 整组循环停在 end，原循环负责剩余的 0～factor-1 轮。
        before.getInstructions().remove(IrTransforms.end(before));
        IrValue distance = binary(before, SUB, direction > 0 ? bound : start, direction > 0 ? start : bound);
        IrValue tail = binary(before, AND, distance, constant(factor - 1));
        IrValue end = binary(before, direction > 0 ? SUB : ADD, bound, tail);
        IrBasicBlock group = ir.block(), copies = ir.block();
        if (unequal) {
            before.addInstruction(IrTransforms.jump(group));
        } else {
            // 初值可能已越过界限，这时直接交给原入口，避免负距离被解释成很大的无符号数。
            IrValue enter = compare(before, direction > 0 ? SLT : SGT, start, bound);
            before.addInstruction(branch(enter, group, header));
        }
        Map<IrValue, IrValue> state = new HashMap<>();
        Map<IrInstruction, IrInstruction> groupPhis = new LinkedHashMap<>();
        for (IrInstruction phi : phis) {
            IrValue initial = incoming(phi, before);
            IrInstruction grouped = new IrInstruction(phi.getType(), ir.name(), PHI,
                    List.of(initial, initial), List.of(before, copies), null, null);
            group.addInstruction(grouped);
            state.put(phi, grouped);
            groupPhis.put(phi, grouped);
        }
        group.addInstruction(branch(compare(group, NE, state.get(index), end), copies, header));
        if (recurrence == null) repeat(source, body, copies, phis, state, factor);
        else recurrence.advance(ir, copies, phis, state, factor);
        if (carried != null) finishStableGroup(copies, index, state, groupPhis.get(carried), state.get(carried), end);
        copies.addInstruction(IrTransforms.jump(group));
        for (IrInstruction phi : phis) {
            IrInstruction grouped = groupPhis.get(phi);
            grouped.setOperand(1, state.get(phi));
            IrValue finalValue = phi == index ? end : grouped;
            if (unequal) {
                phi.setOperand(phi.getTargets().indexOf(before), finalValue);
                IrTransforms.redirect(phi, before, group);
            } else {
                phi.addIncoming(group, finalValue);
            }
        }
        f.getBlocks().addAll(f.getBlocks().indexOf(before) + 1, List.of(group, copies));
        return true;
    }

    private IrValue incoming(IrInstruction phi, IrBasicBlock block) {
        return phi.getOperands().get(phi.getTargets().indexOf(block));
    }

    // 仅在除法、截断或条件赋值等容易稳定的递推中增加检查。状态不能依赖轮号，
    // 其余操作必须是纯整数计算，这样跳过后续整组不会漏掉可见效果。
    private IrInstruction independentState(List<IrInstruction> phis, IrInstruction index, IrBasicBlock body,
                                           List<IrInstruction> source) {
        if (phis.size() != 2) return null;
        IrInstruction value = phis.get(0) == index ? phis.get(1) : phis.get(0);
        IrValue nextIndex = incoming(index, body), nextValue = incoming(value, body);
        if (!value.getType().equals(IrType.I32) || nextValue == index || nextValue == nextIndex) return null;
        boolean candidate = false;
        for (IrInstruction inst : source) {
            if (inst == nextIndex) continue;
            if (inst.getOperands().contains(index) || inst.getOperands().contains(nextIndex)) return null;
            switch (inst.getOp()) {
                case SDIV: case UDIV: case SREM: case UREM:
                    IrValue divisor = inst.getOperands().get(1);
                    if (!(divisor instanceof IrConstant) || ((IrConstant)divisor).getValue() == 0) return null;
                    candidate = true;
                    break;
                case AND: case ASHR: case LSHR: case TRUNC: case SELECT: candidate = true; break;
                case ADD: case SUB: case MUL: case SHL: case ZEXT: case ICMP: break;
                default: return null;
            }
        }
        return candidate ? value : null;
    }

    private void finishStableGroup(IrBasicBlock block, IrInstruction index, Map<IrValue,IrValue> state,
                                   IrValue previous, IrValue current, IrValue end) {
        // 若执行一整组后状态相同，再执行任意个整组也相同。尾数仍由原循环处理。
        IrValue equal = compare(block, EQ, previous, current);
        IrInstruction next = new IrInstruction(IrType.I32, ir.name(), SELECT,
                List.of(equal, end, state.get(index)), List.of(), null, null);
        block.addInstruction(next);
        state.put(index, next);
    }

    private int constantStep(IrValue index, IrValue next) {
        if (!(next instanceof IrInstruction)) return 0;
        IrInstruction update = (IrInstruction) next;
        int side = update.getOperands().indexOf(index);
        if (side < 0 || (update.getOp() != ADD && !(side == 0 && update.getOp() == SUB))) return 0;
        IrValue delta = update.getOperands().get(1 - side);
        if (!(delta instanceof IrConstant)) return 0;
        int n = ((IrConstant)delta).getValue();
        return update.getOp() == SUB ? -n : n;
    }

    private void repeat(List<IrInstruction> source, IrBasicBlock original, IrBasicBlock dest,
                        List<IrInstruction> phis, Map<IrValue, IrValue> state, int rounds) {
        for (int i = 0; i < rounds; i++) {
            // 同一轮的 phi 并行取上一轮的值，例如 a、b 互换时不能顺序覆盖。
            Map<IrValue, IrValue> values = new HashMap<>(state);
            for (IrInstruction inst : source) {
                List<IrValue> args = new ArrayList<>();
                for (IrValue v : inst.getOperands()) args.add(values.getOrDefault(v, v));
                IrValue result;
                if (inst.getOp() == ADD || inst.getOp() == SUB) {
                    result = binary(dest, inst.getOp(), args.get(0), args.get(1));
                } else {
                    if (inst.getOp() == GEP && args.size() == 2 && args.get(0) instanceof IrInstruction
                            && args.get(1) instanceof IrConstant) {
                        // 连续几轮的指针递增合成相对于组起点的常数下标。
                        IrInstruction prev = (IrInstruction)args.get(0);
                        if (prev.getOp() == GEP && prev.getOperands().size() == 2
                                && prev.getType().equals(inst.getType()) && prev.getOperands().get(1) instanceof IrConstant) {
                            int offset = ((IrConstant)prev.getOperands().get(1)).getValue();
                            args.set(0, prev.getOperands().get(0));
                            args.set(1, constant(offset + ((IrConstant)args.get(1)).getValue()));
                        }
                    }
                    IrInstruction copy = new IrInstruction(inst.getType(), inst.hasResult() ? ir.name() : null,
                            inst.getOp(), args, List.of(), inst.getCallee(), inst.getPredicate());
                    dest.addInstruction(copy);
                    result = copy;
                }
                values.put(inst, result);
            }
            for (IrInstruction phi : phis) {
                IrValue back = incoming(phi, original);
                state.put(phi, values.getOrDefault(back, back));
            }
        }
    }

    private IrConstant constant(int n) { return new IrConstant(IrType.I32, n); }

    private IrValue binary(IrBasicBlock block, IrInstruction.Op op, IrValue a, IrValue b) {
        // 展开后的 i+1+1 合成 i+2。中间的索引若用于访存，相应定义仍会保留。
        if (a.getType().equals(IrType.I32) && (op == ADD || op == SUB)
                && b instanceof IrConstant && a instanceof IrInstruction) {
            IrInstruction prev = (IrInstruction)a;
            if ((prev.getOp() == ADD || prev.getOp() == SUB) && prev.getOperands().get(1) instanceof IrConstant) {
                int first = ((IrConstant)prev.getOperands().get(1)).getValue();
                int second = ((IrConstant)b).getValue();
                a = prev.getOperands().get(0);
                b = constant((prev.getOp() == ADD ? first : -first) + (op == ADD ? second : -second));
                op = ADD;
            }
        }
        IrInstruction inst = new IrInstruction(a.getType(), ir.name(), op, List.of(a,b), List.of(), null, null);
        IrValue folded = IrOptimizer.fold(inst);
        if (folded != null) return folded;
        block.addInstruction(inst);
        return inst;
    }

    private IrValue compare(IrBasicBlock block, IrInstruction.Predicate pred, IrValue a, IrValue b) {
        IrInstruction inst = new IrInstruction(IrType.I1, ir.name(), ICMP, List.of(a,b), List.of(), null, pred);
        block.addInstruction(inst);
        return inst;
    }

    private IrInstruction branch(IrValue cond, IrBasicBlock yes, IrBasicBlock no) {
        return new IrInstruction(IrType.VOID, null, BR, List.of(cond), List.of(yes,no), null, null);
    }
}
