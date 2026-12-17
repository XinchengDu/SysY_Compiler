package mips;

import ir.IrConstant;
import ir.PhiLowering;
import java.util.List;
import ir.ControlFlow;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import ir.IrGlobalVariable;
import ir.IrModule;
import ir.IrType;
import ir.IrFunction;
import ir.IrBasicBlock;
import ir.IrInstruction;
import ir.IrValue;

import java.util.StringJoiner;

public class MipsGenerator {
    private MipsModule module;
    private StackFrame currentFrame;

    private final boolean optimize;
    private RegisterAllocator allocator;
    private List<String> saved = List.of();
    private IrBasicBlock nextBlock;
    private IrInstruction lastDivision;
    private final Set<IrInstruction> tailCalls = new HashSet<>();
    private boolean leafFrame;
    private int frameBytes;
    private final Map<IrGlobalVariable, Long> globalOffsets = new HashMap<>();
    private IrGlobalVariable globalBase;
    private final Map<String,String> outputLabels = new HashMap<>();
    private final Map<Integer,String> loopConstants = new HashMap<>();

    private String frameBase() { return optimize ? "$sp" : "$fp"; }

    private int frameHeader() { return leafFrame ? 0 : optimize ? 4 : 8; }

    public MipsGenerator() {
        this(false);
    }

    public MipsGenerator(boolean optimize) {
        this.optimize = optimize;
    }

    private String registerOf(IrValue value) {
        return optimize ? allocator.registerOf(value) : null;
    }

    public MipsModule generate(IrModule irModule) {
        module = new MipsModule();
        outputLabels.clear();

        if (optimize) layoutGlobals(irModule);
        for (IrGlobalVariable variable : irModule.getGlobalVariables()) {
            generateGlobalVariable(variable);
        }

        module.addInstruction(".globl main");
        module.addLabel("main");
        if (globalBase != null) module.addInstruction("la $gp, " + globalLabel(globalBase));
        module.addInstruction("jal fn_main");
        module.addInstruction("nop");

        module.addInstruction("li $v0, 10");
        module.addInstruction("syscall");

        for (IrFunction function : irModule.getFunctions()) {
            generateFunction(PhiLowering.lower(function));
        }

        if (optimize) module.simplifyJumps();
        return module;
    }

    // 静态数据段由本编译器统一布局。让 $gp 指向频繁访问的对象，
    // 相邻的 int、char 和字符串可以直接用有符号 16 位字节偏移寻址。
    private void layoutGlobals(IrModule irModule) {
        globalOffsets.clear();
        globalBase = null;
        if (irModule.getGlobalVariables().isEmpty()) return;
        Map<IrValue, Long> weight = new HashMap<>();
        for (IrFunction f : irModule.getFunctions()) {
            if (f.isDeclaration()) continue;
            Map<IrBasicBlock, Integer> depth = ControlFlow.loopDepths(f);
            for (IrBasicBlock block : f.getBlocks()) {
                long cost = 1L << (3 * Math.min(depth.get(block), 4));
                for (IrInstruction inst : block.getInstructions()) {
                    for (IrValue v : inst.getOperands()) {
                        if (v instanceof IrGlobalVariable) weight.merge(v, cost, Long::sum);
                    }
                }
            }
        }
        long offset = 0, best = 1;
        for (IrGlobalVariable v : irModule.getGlobalVariables()) {
            IrType type = v.getObjectType();
            if (type.getKind() == IrType.Kind.ARRAY) type = type.getElementType();
            int width = type.equals(IrType.I32) ? 4 : 1;
            if (width == 4) offset = (offset + 3) & ~3L;
            globalOffsets.put(v, offset);
            offset += (long)width * v.getInitialValues().size();
            long score = weight.getOrDefault(v, 0L);
            if (score > best) {
                best = score;
                globalBase = v;
            }
        }
    }

    private Integer globalOffset(IrValue value, int displacement) {
        if (globalBase == null || !(value instanceof IrGlobalVariable)) return null;
        long total = globalOffsets.get(value) - globalOffsets.get(globalBase) + displacement;
        return total >= Short.MIN_VALUE && total <= Short.MAX_VALUE ? (int)total : null;
    }

    private void generateGlobalVariable(IrGlobalVariable variable) {
        IrType objectType = variable.getObjectType();

        IrType elementType = objectType;

        if (objectType.getKind() == IrType.Kind.ARRAY) {
            elementType = objectType.getElementType();
        }

        String directive;

        if (elementType == IrType.I32) {
            module.addData(".align 2");
            directive = ".word";
        } else {
            directive = ".byte";
        }

        String label = globalLabel(variable); // 将 IR 名称 @a 转成汇编标签 g_a
        module.addData(label + ":");

        StringJoiner values = new StringJoiner(", ");

        for (IrConstant value : variable.getInitialValues()) {
            values.add(Integer.toString(value.getValue()));
        }

        if (!variable.getInitialValues().isEmpty()) {
            module.addData("    " + directive + " " + values);
        }
    }

    private void generateCall(IrInstruction instruction) {
        IrFunction callee = instruction.getCallee();

        if (callee.isDeclaration()) {
            generateLibraryCall(instruction);
            return;
        }

        boolean tail = tailCalls.contains(instruction);
        // 尾调用先在当前帧中读取全部实参。栈上传参写入调用者原有的传参区。
        for (int i = 0; i < instruction.getOperands().size(); i++) {
            IrValue argument = instruction.getOperands().get(i);
            if (optimize && i < 4) {
                loadValue(argument, "$a" + i);
            } else {
                loadValue(argument, "$t0");
                int offset = i * 4 + (tail ? frameBytes : 0);
                module.addInstruction("sw $t0, " + offset + "($sp)");
            }
        }
        if (tail) {
            restoreFrame(frameBytes);
            module.addInstruction("j fn_" + callee.getName());
            module.addInstruction("nop");
            return;
        }

        module.addInstruction("jal fn_" + callee.getName());
        module.addInstruction("nop");

        if (instruction.hasResult()) {
            saveResult(instruction, "$v0");
        }
    }

    private StackFrame buildStackFrame(IrFunction function) {
        // 找出当前函数的所有调用中，最多需要传几个参数
        int maxArguments = 0;

        for (IrBasicBlock block : function.getBlocks()) {
            for (IrInstruction instruction : block.getInstructions()) {
                if (instruction.getOp() == IrInstruction.Op.CALL) {
                    int count = instruction.getOperands().size();

                    if (optimize && (tailCalls.contains(instruction) || instruction.getCallee().isDeclaration() || count <= 4)) {
                        continue;
                    }
                    if (count > maxArguments) {
                        maxArguments = count;
                    }
                }
            }
        }
        StackFrame frame = new StackFrame(maxArguments * 4);

        for (IrValue parameter : function.getParameters()) {
            if (optimize && !allocator.isUsed(parameter)) continue;
            if (registerOf(parameter) == null) frame.allocateValue(parameter);
        }

        for (IrBasicBlock block : function.getBlocks()) {
            for (IrInstruction instruction : block.getInstructions()) {
                if (registerOf(instruction) != null) {
                    continue;
                }
                if (instruction.getOp() == IrInstruction.Op.ALLOCA) {
                    frame.allocateObject(instruction);
                } else if (instruction.hasResult()) {
                    frame.allocateValue(instruction);
                }
            }
        }

        return frame;
    }

    private void addOffset(String destination, String base, int offset) {
        if (offset >= Short.MIN_VALUE && offset <= Short.MAX_VALUE) {
            module.addInstruction("addiu " + destination + ", " + base + ", " + offset);
        } else {
            // 大数组可能使栈帧超过 16 位有符号立即数的范围。
            module.addInstruction("li $v1, " + offset);
            module.addInstruction("addu " + destination + ", " + base + ", $v1");
        }
    }

    private void loadValue(IrValue value, String register) {
        String assigned = registerOf(value);
        if (assigned != null) {
            if (!register.equals(assigned)) {
                module.addInstruction("move " + register + ", " + assigned);
            }
        } else if (value instanceof IrConstant) {
            // 常量：直接放进寄存器
            int number = ((IrConstant) value).getValue();
            module.addInstruction("li " + register + ", " + number);
        } else if (value instanceof IrGlobalVariable) {
            Integer offset = globalOffset(value, 0);
            if (offset != null) addOffset(register, "$gp", offset);
            else module.addInstruction("la " + register + ", " + globalLabel((IrGlobalVariable)value));
        } else if (value instanceof IrInstruction && ((IrInstruction) value).getOp() == IrInstruction.Op.ALLOCA) {
            // 局部对象：计算它的地址
            int offset = currentFrame.getObjectOffset(value);
            addOffset(register, frameBase(), offset);
        }  else {
            // 参数或计算结果：从栈中读取保存的值
            int offest = currentFrame.getValueOffset(value);
            module.addInstruction("lw " + register + ", " + offest + "(" + frameBase() + ")");
        }
    }

    private void saveResult(IrInstruction instruction, String register) {
        if (instruction.getType().equals(IrType.I8)) {
            module.addInstruction("andi " + register + ", " + register + ", 255");
        } else if (instruction.getType().equals(IrType.I1)
                && !(optimize && (instruction.getOp() == IrInstruction.Op.ICMP || instruction.getOp() == IrInstruction.Op.AND))) {
            module.addInstruction("andi " + register + ", " + register + ", 1");
        }

        String assigned = registerOf(instruction);
        if (assigned != null) {
            if (!assigned.equals(register)) module.addInstruction("move " + assigned + ", " + register);
            return;
        }
        int offset = currentFrame.getValueOffset(instruction);
        module.addInstruction("sw " + register + ", " + offset + "(" + frameBase() + ")");
    }

    private void generateBinary(IrInstruction instruction) {
        // 直接写入着色得到的寄存器，溢出到栈的结果才需要暂存。
        String dest = registerOf(instruction);
        if (dest == null) dest = "$t2";
        IrInstruction.Op op = instruction.getOp();
        if (op == IrInstruction.Op.MUL) lastDivision = null;
        if (op == IrInstruction.Op.SDIV || op == IrInstruction.Op.SREM
                || op == IrInstruction.Op.UDIV || op == IrInstruction.Op.UREM) {
            generateDivision(instruction, dest);
            return;
        }
        if (optimize && generateImmediate(instruction, dest)) {
            return;
        }
        String left = operandRegister(instruction.getOperands().get(0), "$t0");
        String right = operandRegister(instruction.getOperands().get(1), "$t1");
        String operands = left + ", " + right;

        switch (instruction.getOp()) {
            case ADD:
                module.addInstruction("addu " + dest + ", " + operands);
                break;

            case SUB:
                module.addInstruction("subu " + dest + ", " + operands);
                break;
                
            case MUL:
                // i32 乘积只取低 32 位，MIPS32 的三寄存器 mul 可直接写回目的寄存器。
                if (optimize) module.addInstruction("mul " + dest + ", " + operands);
                else {
                    module.addInstruction("mult " + operands);
                    module.addInstruction("mflo " + dest);
                }
                break;

            default:
                throw new UnsupportedOperationException(
                "暂不支持的算术指令：" + instruction.getOp()
            );
        }

        saveResult(instruction, dest);
    }

    private boolean signedDivision(IrInstruction inst) {
        return inst.getOp() == IrInstruction.Op.SDIV || inst.getOp() == IrInstruction.Op.SREM;
    }

    private void generateDivision(IrInstruction inst, String dest) {
        boolean signed = signedDivision(inst);
        IrValue divisor = inst.getOperands().get(1);
        if (optimize && signed && divisor instanceof IrConstant && !isZero(divisor)) {
            lastDivision = null;
            int value = ((IrConstant) divisor).getValue();
            long magnitude = Math.abs((long) value);
            String src = operandRegister(inst.getOperands().get(0), "$t0");
            generateConstantDivision(inst.getOp(), value, magnitude, (magnitude & (magnitude - 1)) == 0,
                    Long.numberOfTrailingZeros(magnitude), src, dest);
            saveResult(inst, dest);
            return;
        }

        // 一次 div 同时产生 LO（商）和 HI（余数）。同块内操作数相同且 HI/LO 未被
        // 覆盖时只取结果；换块、函数调用、乘法或另一次除法都会使旧记录失效。
        if (!optimize || lastDivision == null || signed != signedDivision(lastDivision)
                || !inst.getOperands().equals(lastDivision.getOperands())) {
            String left = operandRegister(inst.getOperands().get(0), "$t0");
            String right = operandRegister(divisor, "$t1");
            module.addInstruction((signed ? "div " : "divu ") + left + ", " + right);
            lastDivision = inst;
        }
        boolean quotient = inst.getOp() == IrInstruction.Op.SDIV || inst.getOp() == IrInstruction.Op.UDIV;
        module.addInstruction((quotient ? "mflo " : "mfhi ") + dest);
        saveResult(inst, dest);
    }

    private void generateAnd(IrInstruction inst) {
        String src = operandRegister(inst.getOperands().get(0), "$t0");
        IrValue mask = inst.getOperands().get(1);
        String dest = registerOf(inst);
        if (dest == null) dest = "$t2";
        if (mask instanceof IrConstant && (((IrConstant)mask).getValue() & 0xffff0000) == 0) {
            module.addInstruction("andi " + dest + ", " + src + ", " + ((IrConstant)mask).getValue());
        } else {
            String rhs = operandRegister(mask, "$t1");
            module.addInstruction("and " + dest + ", " + src + ", " + rhs);
        }
        saveResult(inst, dest);
    }

    private void generateShift(IrInstruction inst) {
        String op;
        switch (inst.getOp()) {
            case SHL: op = "sll"; break;
            case ASHR: op = "sra"; break;
            case LSHR: op = "srl"; break;
            default: throw new IllegalArgumentException("未知移位操作");
        }
        String src = operandRegister(inst.getOperands().get(0), "$t0");
        String dest = registerOf(inst);
        if (dest == null) dest = "$t2";
        IrValue shift = inst.getOperands().get(1);
        if (shift instanceof IrConstant) {
            module.addInstruction(op + " " + dest + ", " + src + ", " + ((IrConstant)shift).getValue());
        } else {
            String amount = operandRegister(shift, "$t1");
            module.addInstruction(op + "v " + dest + ", " + src + ", " + amount);
        }
        saveResult(inst, dest);
    }

    private boolean generateImmediate(IrInstruction inst, String dest) {
        IrValue left = inst.getOperands().get(0);
        IrValue right = inst.getOperands().get(1);
        if (left instanceof IrConstant && (inst.getOp() == IrInstruction.Op.ADD || inst.getOp() == IrInstruction.Op.MUL)) {
            IrValue tmp = left;
            left = right;
            right = tmp;
        }
        if (!(right instanceof IrConstant)) {
            return false;
        }
        int value = ((IrConstant) right).getValue();
        long magnitude = Math.abs((long) value);
        int shift = Long.numberOfTrailingZeros(magnitude);
        boolean powerOfTwo = magnitude != 0 && (magnitude & (magnitude - 1)) == 0;
        switch (inst.getOp()) {
            case ADD:
            case SUB:
                long imm = inst.getOp() == IrInstruction.Op.SUB ? -(long) value : value;
                if (imm < Short.MIN_VALUE || imm > Short.MAX_VALUE) {
                    return false;
                }
                String source = operandRegister(left, "$t0");
                module.addInstruction("addiu " + dest + ", " + source + ", " + imm);
                saveResult(inst, dest);
                return true;
            case MUL:
                if (value == -1) {
                    module.addInstruction("subu " + dest + ", $zero, " + operandRegister(left, "$t0"));
                    saveResult(inst, dest);
                    return true;
                }
                if (!powerOfTwo) {
                    // 例如 7*x = (x<<3)-x，避免准备常数、mult 和 mflo。
                    long power = Long.highestOneBit(magnitude);
                    boolean plusOne = magnitude == power + 1;
                    if (!plusOne) power <<= 1;
                    if (!plusOne && magnitude != power - 1) return false;
                    String src = operandRegister(left, "$t0");
                    module.addInstruction("sll $t1, " + src + ", " + Long.numberOfTrailingZeros(power));
                    if (plusOne) {
                        module.addInstruction("addu " + dest + ", $t1, " + src);
                        if (value < 0) module.addInstruction("subu " + dest + ", $zero, " + dest);
                    } else {
                        module.addInstruction("subu " + dest + ", " + (value < 0 ? src + ", $t1" : "$t1, " + src));
                    }
                    saveResult(inst, dest);
                    return true;
                }
                String factor = operandRegister(left, "$t0");
                module.addInstruction("sll " + dest + ", " + factor + ", " + shift);
                if (value < 0) {
                    module.addInstruction("subu " + dest + ", $zero, " + dest);
                }
                saveResult(inst, dest);
                return true;
            default:
                return false;
        }
    }

    // 中间商留在 $t2，直到最后一次使用被除数才写 dest，两者可以分配到同一寄存器。
    private void generateConstantDivision(IrInstruction.Op op, int value, long magnitude, boolean powerOfTwo,
                                          int shift, String src, String dest) {
        if (magnitude == 1) {
            if (op == IrInstruction.Op.SREM) {
                module.addInstruction("move " + dest + ", $zero");
            } else if (value < 0) {
                module.addInstruction("subu " + dest + ", $zero, " + src);
            } else if (!dest.equals(src)) {
                module.addInstruction("move " + dest + ", " + src);
            }
            return;
        }
        if (powerOfTwo) {
            // 算术右移向下取整；负数先加 2^shift - 1，才符合向零取整。
            if (shift == 1) {
                module.addInstruction("srl $t1, " + src + ", 31");
            } else {
                module.addInstruction("sra $t1, " + src + ", 31");
                module.addInstruction("srl $t1, $t1, " + (32 - shift));
            }
            module.addInstruction("addu $t2, " + src + ", $t1");
            module.addInstruction("sra $t2, $t2, " + shift);
        } else {
            // m = ceil(2^(32+k)/|d|)。当 2^31 * (m*|d| - 2^(32+k)) < 2^(32+k)
            // 时，整个 i32 范围内误差都不足以多进一位。选最小的 k，常能省去加回被除数。
            int k = 63 - Long.numberOfLeadingZeros(magnitude);
            while (k > 0) {
                long smaller = 1L << (31+k);
                long error = (magnitude - smaller % magnitude) % magnitude;
                if ((error << 31) >= smaller) break;
                k--;
            }
            long multiplier = ((1L << (32 + k)) + magnitude - 1) / magnitude;
            module.addInstruction("li $t1, " + (int) multiplier);
            module.addInstruction("mult " + src + ", $t1");
            module.addInstruction("mfhi $t2");
            if ((int)multiplier < 0) module.addInstruction("addu $t2, $t2, " + src);
            if (k > 0) module.addInstruction("sra $t2, $t2, " + k);
            module.addInstruction("srl $t1, " + src + ", 31");
            String positive = op == IrInstruction.Op.SDIV && value > 0 ? dest : "$t2";
            module.addInstruction("addu " + positive + ", $t2, $t1");
        }
        if (op == IrInstruction.Op.SREM) {
            // 这里的商以 |d| 为除数，余数始终等于 x - q * |d|。
            if (powerOfTwo) {
                module.addInstruction("sll $t2, $t2, " + shift);
            } else {
                module.addInstruction("li $t1, " + magnitude);
                module.addInstruction("mul $t2, $t2, $t1");
            }
            module.addInstruction("subu " + dest + ", " + src + ", $t2");
        } else if (value < 0) {
            module.addInstruction("subu " + dest + ", $zero, $t2");
        } else if (powerOfTwo && !dest.equals("$t2")) {
            module.addInstruction("move " + dest + ", $t2");
        }
    }

    private String memoryAddress(IrValue address, int offset, String scratch) {
        Integer global = globalOffset(address, offset);
        if (global != null) return global + "($gp)";
        if (optimize && address instanceof IrInstruction && ((IrInstruction)address).getOp() == IrInstruction.Op.ALLOCA) {
            long total = (long)currentFrame.getObjectOffset(address) + offset;
            if (total >= Short.MIN_VALUE && total <= Short.MAX_VALUE) return total + "(" + frameBase() + ")";
        }
        return offset + "(" + operandRegister(address, scratch) + ")";
    }

    private void generateLoad(IrInstruction instruction, IrValue address, int offset) {
        if (address instanceof IrInstruction && ((IrInstruction) address).getOp() == IrInstruction.Op.ALLOCA
                && registerOf(address) != null) {
            if (registerOf(instruction) != null) {
                loadValue(address, registerOf(instruction));
            } else {
                saveResult(instruction, registerOf(address));
            }
            return;
        }
        String location = memoryAddress(address, offset, "$t0");
        String dest = registerOf(instruction);
        if (dest == null) dest = "$t1";

        String op;
        if (instruction.getType().equals(IrType.I32) || instruction.getType().getKind() == IrType.Kind.POINTER) {
            op = "lw";
        } else {
            op = "lbu";
        }

        module.addInstruction(op + " " + dest + ", " + location);
        saveResult(instruction, dest);
    }

    private void generateCast(IrInstruction instruction) {
        IrValue source = instruction.getOperands().get(0);

        loadValue(source, "$t0");

        if (instruction.getOp() == IrInstruction.Op.ZEXT) {
            if (source.getType().equals(IrType.I8)) {
                module.addInstruction("andi $t0, $t0, 255");
            } else if (source.getType().equals(IrType.I1)) {
                module.addInstruction("andi $t0, $t0, 1");
            }
        }

        saveResult(instruction, "$t0"); // saveResult 已经根据结果类型截断，因此也能处理 TRUNC
    }

    private void generateGep(IrInstruction instruction) {
        // 取得数组基地址
        IrValue base = instruction.getOperands().get(0);
        // 当前一维数组 IR 的最后一个操作数就是元素下标
        int last = instruction.getOperands().size() - 1;
        IrValue index = instruction.getOperands().get(last);
        if (optimize && index instanceof IrConstant) {
            int scale = instruction.getType().getElementType().equals(IrType.I32) ? 4 : 1;
            int offset = ((IrConstant) index).getValue() * scale;
            Integer global = globalOffset(base, offset);
            if (global != null) {
                String dest = registerOf(instruction);
                if (dest == null) dest = "$t2";
                addOffset(dest, "$gp", global);
                saveResult(instruction, dest);
                return;
            }
            String baseReg = operandRegister(base, "$t0");
            String dest = registerOf(instruction);
            if (dest == null) dest = "$t2";
            if (offset != 0 || !dest.equals(baseReg)) addOffset(dest, baseReg, offset);
            saveResult(instruction, dest);
            return;
        }
        String baseReg = operandRegister(base, "$t0");
        String indexReg = operandRegister(index, "$t1");

        IrType elementType = instruction.getType().getElementType();

        if (elementType.equals(IrType.I32)) {
            module.addInstruction("sll $t1, " + indexReg + ", 2");
            indexReg = "$t1";
        } // int 占4字节，下标乘4 char 占 1 字节，不动

        String dest = registerOf(instruction);
        if (dest == null) dest = "$t2";
        module.addInstruction("addu " + dest + ", " + baseReg + ", " + indexReg);
        saveResult(instruction, dest);
    }

    private void generateStore(IrInstruction instruction, IrValue address, int offset) {
        IrValue value = instruction.getOperands().get(0);

        if (address instanceof IrInstruction && ((IrInstruction) address).getOp() == IrInstruction.Op.ALLOCA
                && registerOf(address) != null) {
            loadValue(value, registerOf(address));
            return;
        }
        String source = operandRegister(value, "$t0");
        String location = memoryAddress(address, offset, "$t1");

        String op;
        if (value.getType().equals(IrType.I32) || value.getType().getKind() == IrType.Kind.POINTER) {
            op = "sw";
        } else {
            op = "sb";
        }

        module.addInstruction(op + " " + source + ", " + location);
    }

    private boolean generateIndexedAccess(IrInstruction gep, IrInstruction access) {
        List<IrValue> args = gep.getOperands();
        IrValue index = args.get(args.size()-1);
        if (!(index instanceof IrConstant)) return false;
        int scale = gep.getType().getElementType().equals(IrType.I32) ? 4 : 1;
        int offset = ((IrConstant)index).getValue() * scale;
        if (offset < Short.MIN_VALUE || offset > Short.MAX_VALUE) return false;
        if (access.getOp() == IrInstruction.Op.LOAD && access.getOperands().get(0) == gep) {
            generateLoad(access, args.get(0), offset);
        } else if (access.getOp() == IrInstruction.Op.STORE && access.getOperands().get(1) == gep) {
            generateStore(access, args.get(0), offset);
        } else {
            return false;
        }
        return true;
    }

    private void generateCompare(IrInstruction instruction) {
        String left = operandRegister(instruction.getOperands().get(0), "$t0");
        String right = operandRegister(instruction.getOperands().get(1), "$t1");
        String dest = registerOf(instruction);
        if (dest == null) dest = "$t2";
        IrInstruction.Predicate pred = instruction.getPredicate();
        if (pred == IrInstruction.Predicate.EQ || pred == IrInstruction.Predicate.NE) {
            // 与零比较只需判断原值；其它相等比较先异或，结果可直接留在目标寄存器。
            String diff = left;
            if (left.equals("$zero")) diff = right;
            else if (!right.equals("$zero")) {
                module.addInstruction("xor " + dest + ", " + left + ", " + right);
                diff = dest;
            }
            if (pred == IrInstruction.Predicate.EQ) module.addInstruction("sltiu " + dest + ", " + diff + ", 1");
            else module.addInstruction("sltu " + dest + ", $zero, " + diff);
        } else {
            boolean swap = pred == IrInstruction.Predicate.SGT || pred == IrInstruction.Predicate.UGT
                    || pred == IrInstruction.Predicate.SLE || pred == IrInstruction.Predicate.ULE;
            boolean unsigned = pred == IrInstruction.Predicate.ULT || pred == IrInstruction.Predicate.ULE
                    || pred == IrInstruction.Predicate.UGT || pred == IrInstruction.Predicate.UGE;
            module.addInstruction((unsigned ? "sltu " : "slt ") + dest + ", " + (swap ? right : left)
                    + ", " + (swap ? left : right));
            if (pred == IrInstruction.Predicate.SLE || pred == IrInstruction.Predicate.ULE
                    || pred == IrInstruction.Predicate.SGE || pred == IrInstruction.Predicate.UGE) {
                module.addInstruction("xori " + dest + ", " + dest + ", 1");
            }
        }
        saveResult(instruction, dest);
    }

    private String operandRegister(IrValue value, String scratch) {
        if (globalBase != null && value == globalBase) return "$gp";
        if (registerOf(value) != null) {
            return registerOf(value);
        }
        if (optimize && value instanceof IrConstant) {
            int n = ((IrConstant)value).getValue();
            if (n == 0) return "$zero";
            if (loopConstants.containsKey(n)) return loopConstants.get(n);
        }
        loadValue(value, scratch);
        return scratch;
    }

    private void generateSelect(IrInstruction inst) {
        List<IrValue> args = inst.getOperands();
        String flag = operandRegister(args.get(0), "$v1");
        String yes = operandRegister(args.get(1), "$t0");
        String no = operandRegister(args.get(2), "$t1");
        String dest = registerOf(inst);
        // dest 已经存有其中一个候选值时，只在选中另一个值时覆盖它。
        if (yes.equals(dest)) module.addInstruction("movz " + dest + ", " + no + ", " + flag);
        else {
            if (dest == null || dest.equals(flag) && !dest.equals(no)) dest = "$t2";
            if (!dest.equals(no)) module.addInstruction("move " + dest + ", " + no);
            module.addInstruction("movn " + dest + ", " + yes + ", " + flag);
        }
        saveResult(inst, dest);
    }

    private boolean generateCompareBranch(IrInstruction cmp, IrInstruction branch, IrFunction function) {
        if (branch.getOp() != IrInstruction.Op.BR || branch.getOperands().isEmpty()
                || branch.getOperands().get(0) != cmp) {
            return false;
        }
        IrBasicBlock target = branch.getTargets().get(0);
        IrBasicBlock other = branch.getTargets().get(1);
        boolean invert = target == nextBlock;
        if (invert) {
            target = other;
            other = nextBlock;
        }
        IrInstruction.Predicate pred = cmp.getPredicate();
        IrValue left = cmp.getOperands().get(0);
        IrValue right = cmp.getOperands().get(1);
        String test;
        if (pred == IrInstruction.Predicate.EQ || pred == IrInstruction.Predicate.NE) {
            String op = (pred == IrInstruction.Predicate.EQ) != invert ? "beq" : "bne";
            test = op + " " + operandRegister(left, "$t0") + ", " + operandRegister(right, "$t1");
        } else {
            // 统一成 left < right。对于 <= 和 >=，翻转跳转方向即可，无需再生成 xori。
            boolean swap = pred == IrInstruction.Predicate.SGT || pred == IrInstruction.Predicate.UGT
                    || pred == IrInstruction.Predicate.SLE || pred == IrInstruction.Predicate.ULE;
            boolean unsigned = pred == IrInstruction.Predicate.ULT || pred == IrInstruction.Predicate.UGT
                    || pred == IrInstruction.Predicate.ULE || pred == IrInstruction.Predicate.UGE;
            if (swap) {
                IrValue tmp = left;
                left = right;
                right = tmp;
            }
            if (pred == IrInstruction.Predicate.SLE || pred == IrInstruction.Predicate.ULE
                    || pred == IrInstruction.Predicate.SGE || pred == IrInstruction.Predicate.UGE) invert = !invert;
            // c < x 等价于 !(x < c+1)。能放进 slti 的立即数就不必每轮先 li 常数。
            if (!unsigned && left instanceof IrConstant && !isZero(left) && !(right instanceof IrConstant)) {
                long limit = (long)((IrConstant)left).getValue() + 1;
                if (limit >= Short.MIN_VALUE && limit <= Short.MAX_VALUE) {
                    left = right;
                    right = new IrConstant(IrType.I32, (int)limit);
                    invert = !invert;
                }
            }
            if (!unsigned && isZero(right)) {
                test = (invert ? "bgez " : "bltz ") + operandRegister(left, "$t0");
            } else if (!unsigned && isZero(left)) {
                test = (invert ? "blez " : "bgtz ") + operandRegister(right, "$t1");
            } else {
                String lhs = operandRegister(left, "$t0");
                if (right instanceof IrConstant && ((IrConstant) right).getValue() >= Short.MIN_VALUE
                        && ((IrConstant) right).getValue() <= Short.MAX_VALUE) {
                    module.addInstruction((unsigned ? "sltiu" : "slti") + " $t2, " + lhs + ", " + ((IrConstant) right).getValue());
                } else {
                    String rhs = operandRegister(right, "$t1");
                    module.addInstruction((unsigned ? "sltu" : "slt") + " $t2, " + lhs + ", " + rhs);
                }
                test = invert ? "beq $t2, $zero" : "bne $t2, $zero";
            }
        }
        module.addInstruction(test + ", " + blockLabel(function, target));
        module.addInstruction("nop");
        if (other != nextBlock) {
            module.addInstruction("j " + blockLabel(function, other));
            module.addInstruction("nop");
        }
        return true;
    }

    private boolean isZero(IrValue value) {
        return value instanceof IrConstant && ((IrConstant) value).getValue() == 0;
    }

    private void generateBranch(IrInstruction instruction, IrFunction function) {
        String firstTarget = blockLabel(function, instruction.getTargets().get(0));

        if (instruction.getOperands().isEmpty()) {
            if (optimize && instruction.getTargets().get(0) == nextBlock) {
                return;
            }
            // 无条件跳转
            module.addInstruction("j " + firstTarget);
            module.addInstruction("nop");
        } else {
            // 条件跳转：非0去第一个目标，否则去第二个
            String condition = operandRegister(instruction.getOperands().get(0), "$t0");
            String secondTarget = blockLabel(function, instruction.getTargets().get(1));

            if (optimize && instruction.getTargets().get(0) == nextBlock) {
                module.addInstruction("beq " + condition + ", $zero, " + secondTarget);
                module.addInstruction("nop");
                return;
            }
            module.addInstruction("bne " + condition + ", $zero, " + firstTarget);
            module.addInstruction("nop");
            if (optimize && instruction.getTargets().get(1) == nextBlock) {
                return;
            }
            module.addInstruction("j " + secondTarget);
            module.addInstruction("nop");
        }
    }

    private void generateReturn(IrInstruction instruction, IrFunction function) {
        // ret 有返回值时，把它放进 $v0
        if (!instruction.getOperands().isEmpty()) {
            loadValue(instruction.getOperands().get(0), "$v0");
        }

        if (optimize && nextBlock == null) return; // 最后一个块可直接进入收尾代码
        if (optimize && leafFrame && frameBytes == 0) {
            module.addInstruction("jr $ra");
        } else {
            module.addInstruction("j " + exitLabel(function));
        }
        module.addInstruction("nop");
    }

    private void generatePrologue(IrFunction function, int frameSize) {
        module.addLabel("fn_" + function.getName());

        // 申请当前函数的栈空间
        if (frameSize != 0) addOffset("$sp", "$sp", -frameSize);

        if (!leafFrame) {
            module.addInstruction("sw $ra, " + (frameSize - 4) + "($sp)");
        }
        if (!optimize) {
            module.addInstruction("sw $fp, " + (frameSize - 8) + "($sp)");
            module.addInstruction("move $fp, $sp");
        }

        // 每层递归各自保存本函数实际写入的 $s 寄存器。
        for (int i = 0; i < saved.size(); i++) {
            module.addInstruction("sw " + saved.get(i) + ", " + (frameSize - frameHeader() - 4 - i * 4) + "($sp)");
        }

    }

    private void generateEpilogue(IrFunction function, int frameSize) {
        module.addLabel(exitLabel(function));

        restoreFrame(frameSize);
        module.addInstruction("jr $ra");
        module.addInstruction("nop");
    }

    private void restoreFrame(int frameSize) {
        if (!optimize) module.addInstruction("move $sp, $fp");
        for (int i = 0; i < saved.size(); i++) {
            module.addInstruction("lw " + saved.get(i) + ", " + (frameSize - frameHeader() - 4 - i * 4) + "($sp)");
        }
        if (!leafFrame) {
            module.addInstruction("lw $ra, " + (frameSize - 4) + "($sp)");
        }
        if (!optimize) module.addInstruction("lw $fp, " + (frameSize - 8) + "($sp)");
        if (frameSize != 0) addOffset("$sp", "$sp", frameSize);
    }

    private void classifyCalls(IrFunction f) {
        tailCalls.clear();
        leafFrame = optimize;
        if (!optimize) return;
        for (IrBasicBlock block : f.getBlocks()) {
            List<IrInstruction> body = block.getInstructions();
            for (int i = 0; i < body.size(); i++) {
                IrInstruction call = body.get(i);
                if (call.getOp() != IrInstruction.Op.CALL || call.getCallee().isDeclaration()) continue;
                if (i + 2 == body.size() && canTailCall(f, call, body.get(i+1))) {
                    tailCalls.add(call);
                } else {
                    leafFrame = false;
                }
            }
        }
    }

    private boolean canTailCall(IrFunction f, IrInstruction call, IrInstruction ret) {
        if (ret.getOp() != IrInstruction.Op.RET || !call.getType().equals(f.getReturnType())) return false;
        if (call.hasResult() && ret.getOperands().get(0) != call) return false;
        if (call.getOperands().size() > Math.max(4, f.getParameters().size())) return false;
        for (IrValue arg : call.getOperands()) {
            if (arg.getType().getKind() != IrType.Kind.POINTER) continue;
            // 局部数组在释放当前帧后就失效。只转交可追溯到全局或传入形参的地址。
            IrValue base = arg;
            while (base instanceof IrInstruction && ((IrInstruction)base).getOp() == IrInstruction.Op.GEP) {
                base = ((IrInstruction)base).getOperands().get(0);
            }
            if (!(base instanceof IrGlobalVariable) && !f.getParameters().contains(base)) return false;
        }
        return true;
    }

    private void generateInstruction(IrInstruction instruction, IrFunction function) {
        switch (instruction.getOp()) {
            case ALLOCA:
                // buildStackFrame 已经安排空间，无须生成指令
                break;

            case AND:
                generateAnd(instruction);
                break;
            case SHL:
            case ASHR:
            case LSHR:
                generateShift(instruction);
                break;

            case ADD:
            case SUB:
            case MUL:
            case SDIV:
            case UDIV:
            case SREM:
            case UREM:
                generateBinary(instruction);
                break;

            case LOAD:
                generateLoad(instruction, instruction.getOperands().get(0), 0);
                break;

            case STORE:
                generateStore(instruction, instruction.getOperands().get(1), 0);
                break;

            case ZEXT:
            case TRUNC:
                generateCast(instruction);
                break;

            case GEP:
                generateGep(instruction);
                break;

            case ICMP:
                generateCompare(instruction);
                break;
            case SELECT:
                generateSelect(instruction);
                break;

            case BR:
                generateBranch(instruction, function);
                break;

            case RET:
                generateReturn(instruction, function);
                break;

            case CALL:
                lastDivision = null;
                generateCall(instruction);
                break;

            default:
                throw new UnsupportedOperationException(
                    "暂不支持的指令：" + instruction.getOp()
                );
        }
    }

    // 循环里的 beq/bne 需要两个寄存器，大界限也可能需要 lui + ori。
    // 只借用着色后完全空闲的临时寄存器；有普通函数调用时它们会被覆盖。
    private void loadLoopConstants(IrFunction function) {
        loopConstants.clear();
        if (!leafFrame) return;
        List<String> free = allocator.unusedTemporaries();
        if (free.isEmpty()) return;
        Map<IrBasicBlock,Integer> depth = ControlFlow.loopDepths(function);
        Map<Integer,Long> weight = new LinkedHashMap<>();
        for (IrBasicBlock block : function.getBlocks()) {
            int level = depth.get(block);
            if (level == 0) continue;
            for (IrInstruction inst : block.getInstructions()) {
                if (inst.getOp() != IrInstruction.Op.ICMP) continue;
                boolean equality = inst.getPredicate() == IrInstruction.Predicate.EQ
                        || inst.getPredicate() == IrInstruction.Predicate.NE;
                for (IrValue v : inst.getOperands()) {
                    if (!(v instanceof IrConstant)) continue;
                    int n = ((IrConstant)v).getValue();
                    if (n != 0 && (equality || n < Short.MIN_VALUE-1 || n > Short.MAX_VALUE)) {
                        weight.merge(n, 1L << (3 * Math.min(level, 5)), Long::sum);
                    }
                }
            }
        }
        List<Integer> constants = new ArrayList<>(weight.keySet());
        constants.sort((a,b) -> Long.compare(weight.get(b), weight.get(a)));
        for (int i = 0; i < Math.min(constants.size(), free.size()); i++) {
            int n = constants.get(i);
            loopConstants.put(n, free.get(i));
            module.addInstruction("li " + free.get(i) + ", " + n);
        }
    }

    private void generateFunction(IrFunction function) {
        if (function.isDeclaration()) {
            return;
        }

        if (optimize) {
            allocator = new RegisterAllocator(function);
            saved = allocator.savedRegisters();
        }
        classifyCalls(function);
        currentFrame = buildStackFrame(function);

        // 局部对象和最大传参区一次分配。优化模式下，整次调用中 $sp 都是稳定的帧基址。
        int framesize = currentFrame.getAllocatedSize() + frameHeader() + saved.size() * 4;
        framesize = (framesize + 7) / 8 * 8;

        frameBytes = framesize;
        generatePrologue(function, framesize);
        loadLoopConstants(function);

        // 栈上传入的第 i 个参数位于帧基址 + frameSize + i * 4。
        // 优化模式前四个参数走 $a0～$a3。
        for (int i = 0; i < function.getParameters().size(); i++) {
            IrValue parameter = function.getParameters().get(i);
            if (optimize && !allocator.isUsed(parameter)) continue;

            int sourceOffset = framesize + i * 4;
            String dest = registerOf(parameter);
            if (dest != null) {
                // 入口时 $a0～$a3 尚未改写；跨普通调用存活的参数由分配器放在 $s 中。
                if (i < 4 && dest.equals("$a" + i)) continue;
                if (i < 4) module.addInstruction("move " + dest + ", $a" + i);
                else module.addInstruction("lw " + dest + ", " + sourceOffset + "(" + frameBase() + ")");
                continue;
            }
            int targetOffset = currentFrame.getValueOffset(parameter);

            if (optimize && i < 4) {
                module.addInstruction("sw $a" + i + ", " + targetOffset + "(" + frameBase() + ")");
                continue;
            }
            module.addInstruction("lw $t0, " + sourceOffset + "(" + frameBase() + ")");
            module.addInstruction("sw $t0, " + targetOffset + "(" + frameBase() + ")");
        }

        Map<IrValue, Integer> uses = new HashMap<>();
        if (optimize) {
            for (IrBasicBlock block : function.getBlocks()) {
                for (IrInstruction inst : block.getInstructions()) {
                    for (IrValue operand : inst.getOperands()) {
                        uses.merge(operand, 1, Integer::sum);
                    }
                }
            }
        }
        List<IrBasicBlock> blocks = optimize ? ControlFlow.layoutLoops(function) : function.getBlocks();
        for (int i = 0; i < blocks.size(); i++) {
            IrBasicBlock block = blocks.get(i);
            nextBlock = i + 1 < blocks.size() ? blocks.get(i + 1) : null;
            module.addLabel(blockLabel(function, block));
            lastDivision = null;

            List<IrInstruction> instructions = block.getInstructions();
            for (int j = 0; j < instructions.size(); j++) {
                IrInstruction inst = instructions.get(j);
                if (optimize && inst.getOp() == IrInstruction.Op.CALL) {
                    int end = groupOutput(instructions, j);
                    if (end > j) {
                        j = end;
                        continue;
                    }
                }
                if (optimize && inst.getOp() == IrInstruction.Op.ICMP && uses.getOrDefault(inst, 0) == 1
                        && j + 1 < instructions.size() && generateCompareBranch(inst, instructions.get(j + 1), function)) {
                    j++;
                } else if (optimize && inst.getOp() == IrInstruction.Op.GEP && uses.getOrDefault(inst, 0) == 1
                        && j + 1 < instructions.size() && generateIndexedAccess(inst, instructions.get(j+1))) {
                    j++; // 基址和常量字节偏移已直接写进 lw/sw 或 lbu/sb
                } else {
                    generateInstruction(inst, function);
                    if (tailCalls.contains(inst)) j++; // 尾跳转已经完成紧随的 ret
                }
            }
        }

        generateEpilogue(function, framesize);
    }

    private void generateLibraryCall(IrInstruction instruction) {
        String name = instruction.getCallee().getName();

        switch (name) {
            case "get_int":
                module.addInstruction("li $v0, 5");
                break;

            case "get_char":
                module.addInstruction("li $v0, 12");
                break;

            case "put_int":
                loadValue(instruction.getOperands().get(0), "$a0");
                module.addInstruction("li $v0, 1");
                break;

            case "put_char":
                loadValue(instruction.getOperands().get(0), "$a0");
                module.addInstruction("li $v0, 11");
                break;

            case "put_string":
                loadValue(instruction.getOperands().get(0), "$a0");
                module.addInstruction("li $v0, 4");
                break;

            case "get_string":
                loadValue(instruction.getOperands().get(0), "$a0");
                loadValue(instruction.getOperands().get(1), "$a1");
                module.addInstruction("li $v0, 8");
                break;

            default:
                throw new UnsupportedOperationException(
                    "未知运行库函数：" + name
                );
        }

        module.addInstruction("syscall");

        if (instruction.hasResult()) {
            saveResult(instruction, "$v0");
        }
    }

    // 展开后的几次常量输出可共用一次 MARS 字符串系统调用。在块边界或其它指令前停止，
    // 避免跨过一次输入、可见的写入或另一条控制流路径。
    private int groupOutput(List<IrInstruction> instructions, int start) {
        StringBuilder chars = new StringBuilder();
        int i = start;
        for (; i < instructions.size(); i++) {
            IrInstruction call = instructions.get(i);
            if (call.getOp() != IrInstruction.Op.CALL || !call.getCallee().isDeclaration()
                    || call.getOperands().size() != 1 || !(call.getOperands().get(0) instanceof IrConstant)) break;
            int n = ((IrConstant)call.getOperands().get(0)).getValue();
            String function = call.getCallee().getName();
            if (function.equals("put_int")) chars.append(n);
            else if (function.equals("put_char") && n > 0 && n < 128) chars.append((char)n);
            else break;
        }
        if (i - start < 2) return start;
        String label = outputLabels.computeIfAbsent(chars.toString(), s -> {
            String name = "out_chars_" + outputLabels.size();
            StringJoiner bytes = new StringJoiner(", ");
            for (int j = 0; j < s.length(); j++) bytes.add(Integer.toString(s.charAt(j)));
            module.addData(name + ":");
            module.addData("    .byte " + bytes.add("0"));
            return name;
        });
        module.addInstruction("la $a0, " + label);
        module.addInstruction("li $v0, 4");
        module.addInstruction("syscall");
        lastDivision = null;
        return i-1;
    }

    private String blockLabel(IrFunction function, IrBasicBlock block) {
        return "fn_" + function.getName() + "__" + block.getName();
    }

    private String exitLabel(IrFunction function) {
        return "fn_" + function.getName() + "__exit";
    }

    private String globalLabel(IrGlobalVariable variable) {
        return "g_" + variable.getName().substring(1);
    }
}
