package ir;

import java.util.*;
import static ir.IrInstruction.Op.*;

// 例如 a[i] = a[i] + a[i-1]：下一轮读取的左邻居就是本轮最后写入的值。
class LoopLoadForwarding {
    private final IrTransforms ir;

    LoopLoadForwarding(IrTransforms ir) { this.ir = ir; }

    void run(IrFunction f) {
        ControlFlow flow = new ControlFlow(f);
        for (IrBasicBlock header : flow.loops.keySet()) {
            Set<IrBasicBlock> loop = flow.loops.get(header);
            IrBasicBlock before = flow.preheader(header);
            IrInstruction branch = IrTransforms.end(header);
            if (before == null || loop.size() != 2 || branch.getTargets().size() != 2) continue;
            boolean onTrue = loop.contains(branch.getTargets().get(0));
            IrBasicBlock body = branch.getTargets().get(onTrue ? 0 : 1);
            if (body == header || !loop.contains(body) || loop.contains(branch.getTargets().get(onTrue ? 1 : 0))
                    || !IrTransforms.end(body).getTargets().equals(List.of(header))) continue;
            IrValue flag = branch.getOperands().get(0);
            if (!(flag instanceof IrInstruction) || ((IrInstruction)flag).getOp() != ICMP) continue;
            List<IrInstruction> phis = new ArrayList<>();
            for (IrInstruction inst : header.getInstructions()) if (inst.getOp() == PHI) phis.add(inst);
            if (!header.getInstructions().contains(flag) || header.getInstructions().size() != phis.size()+2) continue;
            for (IrInstruction ptr : phis) {
                if (ptr.getType().getKind() != IrType.Kind.POINTER) continue;
                IrValue next = ptr.getOperands().get(ptr.getTargets().indexOf(body));
                Integer step = offset(ptr, next);
                if (step != null && forward(f, before, header, body, phis, (IrInstruction)flag, onTrue, ptr, step)) break;
            }
        }
    }

    // 游标本身偏移为零，其余地址必须直接由它加常量得到。
    private Integer offset(IrInstruction ptr, IrValue addr) {
        if (addr == ptr) return 0;
        if (!(addr instanceof IrInstruction)) return null;
        IrInstruction gep = (IrInstruction)addr;
        List<IrValue> args = gep.getOperands();
        if (gep.getOp() != GEP || args.size() != 2 || args.get(0) != ptr || !(args.get(1) instanceof IrConstant)) return null;
        return ((IrConstant)args.get(1)).getValue();
    }

    private boolean forward(IrFunction f, IrBasicBlock before, IrBasicBlock header, IrBasicBlock body,
                            List<IrInstruction> phis, IrInstruction cmp, boolean onTrue, IrInstruction ptr, int step) {
        int width = ptr.getType().getElementType().equals(IrType.I32) ? 4 : 1;
        if (step * width == 0) return false;
        Map<Integer, IrValue> last = new HashMap<>();
        Map<IrInstruction, Integer> reads = new LinkedHashMap<>();
        for (IrInstruction inst : body.getInstructions()) {
            if (inst.getOp() == CALL) return false;
            if (inst.getOp() != LOAD && inst.getOp() != STORE) continue;
            boolean load = inst.getOp() == LOAD;
            Integer index = offset(ptr, inst.getOperands().get(load ? 0 : 1));
            // 其它指针的写入可能指向同一数组，这时由原程序逐次读取。
            if (index == null) {
                if (!load) return false;
                continue;
            }
            int bytes = index * width;
            // 只有本轮第一次碰到该地址就是读，才可以从上一轮取值。
            if (load && !last.containsKey(bytes)) reads.put(inst, index);
            last.put(bytes, load ? inst : inst.getOperands().get(0));
        }
        for (IrInstruction read : reads.keySet()) {
            int index = reads.get(read);
            // 下一轮的 ptr[index] 正是本轮的 ptr[index + step]。取其最后一次读写，
            // 用字节偏移比较，让足以使 32 位地址回绕的下标仍指向同一位置。
            IrValue previous = last.get((index + step) * width);
            if (previous == null) continue;
            IrBasicBlock init = ir.block(), join = ir.block();
            List<IrValue> args = new ArrayList<>(cmp.getOperands());
            for (int i = 0; i < args.size(); i++) {
                if (phis.contains(args.get(i))) {
                    IrInstruction phi = (IrInstruction)args.get(i);
                    args.set(i, phi.getOperands().get(phi.getTargets().indexOf(before)));
                }
            }
            // 零轮时不允许预读 a[i-1]。只在原入口条件成立时加载首值。
            IrInstruction guard = new IrInstruction(IrType.I1, ir.name(), ICMP, args, List.of(), null, cmp.getPredicate());
            before.getInstructions().remove(IrTransforms.end(before));
            before.addInstruction(guard);
            before.addInstruction(new IrInstruction(IrType.VOID, null, BR, List.of(guard),
                    onTrue ? List.of(init, join) : List.of(join, init), null, null));
            IrValue address = ptr.getOperands().get(ptr.getTargets().indexOf(before));
            if (index != 0) {
                IrInstruction gep = new IrInstruction(ptr.getType(), ir.name(), GEP,
                        List.of(address, new IrConstant(IrType.I32, index)), List.of(), null, null);
                init.addInstruction(gep);
                address = gep;
            }
            IrInstruction first = new IrInstruction(read.getType(), ir.name(), LOAD, List.of(address), List.of(), null, null);
            init.addInstruction(first);
            init.addInstruction(IrTransforms.jump(join));
            IrInstruction seed = new IrInstruction(read.getType(), ir.name(), PHI,
                    List.of(new IrConstant(read.getType(), 0), first), List.of(before, init), null, null);
            join.addInstruction(seed);
            join.addInstruction(IrTransforms.jump(header));
            for (IrInstruction phi : phis) IrTransforms.redirect(phi, before, join);
            IrInstruction carried = new IrInstruction(read.getType(), ir.name(), PHI,
                    List.of(seed, previous), List.of(join, body), null, null);
            header.getInstructions().add(0, carried);
            body.getInstructions().remove(read);
            f.getBlocks().addAll(f.getBlocks().indexOf(header), List.of(init, join));
            IrTransforms.replace(f, Map.of(read, carried));
            return true;
        }
        return false;
    }
}
