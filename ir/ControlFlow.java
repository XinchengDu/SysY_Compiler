package ir;

import java.util.*;

// 每个函数单独分析。传入时不可达块已经删除，块末尾的 br 记录了所有后继。
public class ControlFlow {
    public static Map<IrBasicBlock, Integer> loopDepths(IrFunction f) {
        return new ControlFlow(f).loopDepth;
    }

    // phi 拆边和 break 都可能把出口排在回边前面。根据实际控制流收集循环块，
    // 让回边顺序落到判断，再让退出路径落到出口。所有跳转标签和 IR 边保持原意。
    public static List<IrBasicBlock> layoutLoops(IrFunction f) {
        ControlFlow flow = new ControlFlow(f);
        List<IrBasicBlock> blocks = new ArrayList<>(f.getBlocks());
        List<IrBasicBlock> headers = new ArrayList<>(flow.loops.keySet());
        headers.sort(Comparator.comparingInt(h -> flow.loopDepth.get(h)));
        for (IrBasicBlock header : headers) {
            Set<IrBasicBlock> loop = flow.loops.get(header);
            List<IrBasicBlock> targets = flow.successors(header);
            if (targets.size() != 2 || loop.contains(blocks.get(0))) continue;
            boolean firstInside = loop.contains(targets.get(0));
            if (firstInside == loop.contains(targets.get(1))) continue;
            IrBasicBlock exit = targets.get(firstInside ? 1 : 0);
            if (exit == blocks.get(0)) continue;
            IrBasicBlock latch = null;
            for (IrBasicBlock pred : flow.predecessors.get(header)) {
                if (!loop.contains(pred) || !flow.successors(pred).equals(List.of(header))) continue;
                // continue 可引入多条回边。优先让含实际运算的较长块顺序进入判断。
                if (latch == null || pred.getInstructions().size() >= latch.getInstructions().size()) latch = pred;
            }
            if (latch == null) continue;
            List<IrBasicBlock> group = new ArrayList<>();
            for (IrBasicBlock b : blocks) {
                if (loop.contains(b) && b != header && b != latch) group.add(b);
            }
            group.add(latch);
            group.add(header);
            blocks.removeIf(loop::contains);
            blocks.addAll(blocks.indexOf(exit), group);
        }
        return blocks;
    }

    final List<IrBasicBlock> order = new ArrayList<>();
    final Map<IrBasicBlock, List<IrBasicBlock>> predecessors = new HashMap<>();
    final Map<IrBasicBlock, IrBasicBlock> parent = new HashMap<>();
    final Map<IrBasicBlock, Set<IrBasicBlock>> loops = new LinkedHashMap<>();
    final Map<IrBasicBlock, Integer> loopDepth = new HashMap<>();
    private final Map<IrBasicBlock, Integer> index = new HashMap<>();

    ControlFlow(IrFunction function) {
        for (IrBasicBlock block : function.getBlocks()) {
            predecessors.put(block, new ArrayList<>());
            loopDepth.put(block, 0);
        }
        for (IrBasicBlock block : function.getBlocks()) {
            for (IrBasicBlock next : successors(block)) {
                predecessors.get(next).add(block);
            }
        }
        buildOrder(function.getBlocks().get(0));
        buildDominators();
        findLoops();
    }

    private List<IrBasicBlock> successors(IrBasicBlock block) {
        List<IrInstruction> body = block.getInstructions();
        return body.isEmpty() ? List.of() : body.get(body.size() - 1).getTargets();
    }

    private void buildOrder(IrBasicBlock entry) {
        // 逆后序保证支配块先于被支配块。显式栈也能处理很长的控制流链。
        Deque<IrBasicBlock> path = new ArrayDeque<>();
        Map<IrBasicBlock, Iterator<IrBasicBlock>> edges = new HashMap<>();
        path.push(entry);
        edges.put(entry, successors(entry).iterator());
        while (!path.isEmpty()) {
            IrBasicBlock block = path.peek();
            Iterator<IrBasicBlock> next = edges.get(block);
            if (!next.hasNext()) {
                order.add(path.pop());
            } else {
                IrBasicBlock child = next.next();
                if (!edges.containsKey(child)) {
                    edges.put(child, successors(child).iterator());
                    path.push(child);
                }
            }
        }
        Collections.reverse(order);
        for (int i = 0; i < order.size(); i++) {
            index.put(order.get(i), i);
        }
    }

    private void buildDominators() {
        IrBasicBlock entry = order.get(0);
        parent.put(entry, entry);
        boolean changed;
        do {
            changed = false;
            for (int i = 1; i < order.size(); i++) {
                IrBasicBlock block = order.get(i);
                IrBasicBlock common = null;
                for (IrBasicBlock pred : predecessors.get(block)) {
                    if (parent.containsKey(pred)) {
                        common = common == null ? pred : commonDominator(common, pred);
                    }
                }
                if (parent.put(block, common) != common) {
                    changed = true;
                }
            }
        } while (changed);
    }

    IrBasicBlock commonDominator(IrBasicBlock a, IrBasicBlock b) {
        while (a != b) {
            if (index.get(a) > index.get(b)) {
                a = parent.get(a);
            } else {
                b = parent.get(b);
            }
        }
        return a;
    }

    boolean dominates(IrBasicBlock a, IrBasicBlock b) {
        return commonDominator(a, b) == a;
    }

    private void findLoops() {
        for (IrBasicBlock tail : order) {
            for (IrBasicBlock header : successors(tail)) {
                if (!dominates(header, tail)) {
                    continue;
                }
                // 回边 tail -> header。向前收集能到达 tail 的块，在 header 处停止。
                Set<IrBasicBlock> members = loops.computeIfAbsent(header, key -> new LinkedHashSet<>());
                members.add(header);
                Deque<IrBasicBlock> pending = new ArrayDeque<>();
                pending.push(tail);
                while (!pending.isEmpty()) {
                    IrBasicBlock block = pending.pop();
                    if (members.add(block)) {
                        pending.addAll(predecessors.get(block));
                    }
                }
            }
        }
        for (Set<IrBasicBlock> members : loops.values()) {
            for (IrBasicBlock block : members) {
                loopDepth.merge(block, 1, Integer::sum);
            }
        }
    }

    IrBasicBlock preheader(IrBasicBlock header) {
        IrBasicBlock pred = parent.get(header);
        if (loops.get(header).contains(pred) || successors(pred).size() != 1
                || successors(pred).get(0) != header) {
            return null;
        }
        for (IrBasicBlock incoming : predecessors.get(header)) {
            if (incoming != pred && !loops.get(header).contains(incoming)) {
                return null;
            }
        }
        return pred;
    }
}
