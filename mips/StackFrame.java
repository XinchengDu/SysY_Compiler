package mips;

import ir.IrInstruction;
import ir.IrType;
import ir.IrValue;

import java.util.HashMap;
import java.util.Map;

public class StackFrame {
    private final Map<IrValue, Integer> objectOffsets = new HashMap<>();

    private final Map<IrValue, Integer> valueOffsets = new HashMap<>();

    private int nextOffset = 0;

    public StackFrame(int argumentSize) {
        nextOffset = argumentSize;
    }

    public void allocateObject(IrInstruction instruction) {
        if (objectOffsets.containsKey(instruction)) {
            return;
        }

        IrType objectType = instruction.getType().getElementType();

        nextOffset = alignTo(nextOffset, 4);

        objectOffsets.put(instruction, nextOffset);
        nextOffset += sizeOf(objectType);
    }

    public void allocateValue(IrValue value) {
        if (valueOffsets.containsKey(value)) {
            return;
        }

        nextOffset = alignTo(nextOffset, 4);

        valueOffsets.put(value, nextOffset);
        nextOffset += 4;
    }

    public int getObjectOffset(IrValue value) {
        Integer offset = objectOffsets.get(value);
        return offset;
    }

    public int getValueOffset(IrValue value) {
        Integer offset = valueOffsets.get(value);
        return offset;
    }

    public int getAllocatedSize() {
        return nextOffset;
    }

    private int sizeOf(IrType type) {
        switch (type.getKind()) {
            case INTEGER:
                return (type.getBitWidth() + 7) / 8;

            case POINTER:
                return 4;

            case ARRAY:
                return type.getLength() * sizeOf(type.getElementType());

            default:
                throw new IllegalArgumentException(
                    "不能为这种类型分配空间：" + type
                );
        }
    }

    private int alignTo(int value, int alignment) {
        return (value + alignment - 1) / alignment * alignment;
    }
}
