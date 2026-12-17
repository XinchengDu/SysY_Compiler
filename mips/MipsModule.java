package mips;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class MipsModule {
    private final List<String> data = new ArrayList<>();
    private final List<String> text = new ArrayList<>();

    public void addData(String line) {
        data.add(line);
    }

    public void addInstruction(String instruction) {
        text.add("    " + instruction);
    }

    public void addLabel(String label) {
        text.add(label + ":");
    }

    // phi 边上的复制在分配寄存器后可能全部消失，留下只会 j 到下一块的标签。
    // 在最终指令上消除这次中转；所有参与改写的跳转都带有空延迟槽。
    void simplifyJumps() {
        Map<String, String> inverse = Map.of("beq", "bne", "bne", "beq", "bltz", "bgez",
                "bgez", "bltz", "blez", "bgtz", "bgtz", "blez");
        Map<String, Integer> labels = new HashMap<>();
        int[] next = new int[text.size() + 1];
        next[text.size()] = text.size();
        for (int i = text.size()-1; i >= 0; i--) {
            String line = text.get(i);
            next[i] = line.endsWith(":") ? next[i+1] : i;
            if (line.endsWith(":")) labels.put(line.substring(0, line.length()-1), next[i]);
        }
        Map<String, String> targets = new HashMap<>();
        for (String label : labels.keySet()) {
            if (targets.containsKey(label)) continue;
            Set<String> path = new HashSet<>();
            String end = label;
            while (!targets.containsKey(end) && path.add(end)) {
                int i = labels.getOrDefault(end, text.size());
                if (i + 1 >= text.size() || !text.get(i).startsWith("    j ") || !isNop(i+1)) break;
                end = text.get(i).substring(6);
            }
            end = targets.getOrDefault(end, end);
            for (String from : path) targets.put(from, end);
        }
        List<String> result = new ArrayList<>();
        for (int i = 0; i < text.size(); i++) {
            String line = text.get(i);
            String inst = line.trim();
            int space = inst.indexOf(' ');
            String op = space < 0 ? inst : inst.substring(0, space);
            if ((!op.equals("j") && !inverse.containsKey(op)) || !isNop(i+1)) {
                result.add(line);
                continue;
            }
            int split = line.lastIndexOf(' ') + 1;
            String label = line.substring(split);
            String target = targets.getOrDefault(label, label);
            int address = labels.getOrDefault(target, -1);
            if (address == next[i+2]) {
                i++; // 两条路径都会落入同一条指令
                continue;
            }
            if (inverse.containsKey(op) && i+4 <= text.size() && text.get(i+2).startsWith("    j ")
                    && isNop(i+3) && address == next[i+4]) {
                String other = text.get(i+2).substring(6);
                result.add("    " + inverse.get(op) + line.substring(4+op.length(), split)
                        + targets.getOrDefault(other, other));
                result.add(text.get(i+1));
                i += 3;
            } else {
                result.add(line.substring(0, split) + target);
            }
        }
        text.clear();
        text.addAll(result);
    }

    private boolean isNop(int i) {
        return i < text.size() && text.get(i).equals("    nop");
    }

    @Override 
    public String toString() {
        StringBuilder result = new StringBuilder();

        result.append(".data\n");

        for (String line : data) {
            result.append(line).append("\n");
        }

        result.append("\n.text\n");

        for (String line : text) {
            result.append(line).append("\n");
        }

        return result.toString();
    }
}
