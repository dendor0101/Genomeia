package io.github.some_example_name.teavm.plugin;

import java.util.ArrayList;
import java.util.List;
import org.teavm.model.BasicBlock;
import org.teavm.model.ClassHolder;
import org.teavm.model.ClassHolderTransformer;
import org.teavm.model.ClassHolderTransformerContext;
import org.teavm.model.Instruction;
import org.teavm.model.MethodHolder;
import org.teavm.model.MethodReference;
import org.teavm.model.Program;
import org.teavm.model.Variable;
import org.teavm.model.instructions.BinaryInstruction;
import org.teavm.model.instructions.BinaryOperation;
import org.teavm.model.instructions.IntegerConstantInstruction;
import org.teavm.model.instructions.InvocationType;
import org.teavm.model.instructions.LongConstantInstruction;
import org.teavm.model.instructions.InvokeInstruction;
import org.teavm.model.instructions.NegateInstruction;
import org.teavm.model.instructions.NumericOperandType;
import org.teavm.vm.spi.TeaVMHost;
import org.teavm.vm.spi.TeaVMPlugin;

/**
 * ВЕБ: ОТРИЦАНИЕ FLOAT И DOUBLE С ПРАВИЛЬНЫМ ЗНАКОМ НУЛЯ.
 *
 * TeaVM 0.14 в WebAssembly генерирует -x как 0.0 - x. По IEEE это +0.0 при x = +0.0, а JVM
 * (fneg) даёт -0.0. Знак нуля виден в битах хэша мира, в делении (1/±0 = ±∞) и в atan2. Повтор
 * .bug с ПК разошёлся именно на этом 28.11: стенд мотонейрона пишет angleDirectedSin = -fy при
 * fy = 0, и в браузере там оказывался +0.0 вместо -0.0 (поля совпадали во всех битах, кроме
 * знакового).
 *
 * Плагин компилятора (подключается через META-INF/services): до генерации кода каждое
 * отрицание float/double заменяется переворотом знакового бита прямо на месте —
 * floatToRawIntBits → xor 0x80000000 → intBitsToFloat (для double — то же с long), ровно как
 * fneg/dneg. Обе конверсии в WebAssembly — одна инструкция reinterpret, вызова нет. Раньше здесь
 * был вызов функции WebFloat.neg, и TeaVM его не встраивал: 188 вызовов, в том числе в горячей
 * физике касаний и связей (замер по wasm 29.11). Исходный код игры не меняется; в собранный веб
 * этот класс не попадает — он работает только в компиляторе.
 */
public final class ExactNegationPlugin implements TeaVMPlugin, ClassHolderTransformer {
    private static final MethodReference FLOAT_TO_BITS = new MethodReference(Float.class, "floatToRawIntBits", float.class, int.class);
    private static final MethodReference BITS_TO_FLOAT = new MethodReference(Float.class, "intBitsToFloat", int.class, float.class);
    private static final MethodReference DOUBLE_TO_BITS = new MethodReference(Double.class, "doubleToRawLongBits", double.class, long.class);
    private static final MethodReference BITS_TO_DOUBLE = new MethodReference(Double.class, "longBitsToDouble", long.class, double.class);

    @Override
    public void install(TeaVMHost host) {
        // В лог сборки: без этой строки подмена не подключилась (нет META-INF/services в пути).
        System.out.println("ExactNegationPlugin: отрицание float/double — побитово как fneg/dneg");
        host.add(this);
    }

    @Override
    public void transformClass(ClassHolder cls, ClassHolderTransformerContext context) {
        for (MethodHolder method : cls.getMethods()) {
            Program program = method.getProgram();
            if (program == null) continue;
            List<NegateInstruction> negations = new ArrayList<>();
            for (int b = 0; b < program.basicBlockCount(); b++) {
                BasicBlock block = program.basicBlockAt(b);
                if (block == null) continue;
                for (Instruction insn : block) {
                    if (insn instanceof NegateInstruction) {
                        NumericOperandType type = ((NegateInstruction) insn).getOperandType();
                        if (type == NumericOperandType.FLOAT || type == NumericOperandType.DOUBLE) {
                            negations.add((NegateInstruction) insn);
                        }
                    }
                }
            }
            for (NegateInstruction negate : negations) {
                boolean isFloat = negate.getOperandType() == NumericOperandType.FLOAT;
                Variable bits = program.createVariable();
                Variable sign = program.createVariable();
                Variable flipped = program.createVariable();

                InvokeInstruction toBits = new InvokeInstruction();
                toBits.setType(InvocationType.SPECIAL);
                toBits.setMethod(isFloat ? FLOAT_TO_BITS : DOUBLE_TO_BITS);
                toBits.setArguments(negate.getOperand());
                toBits.setReceiver(bits);

                Instruction signBit;
                if (isFloat) {
                    IntegerConstantInstruction c = new IntegerConstantInstruction();
                    c.setConstant(0x80000000);
                    c.setReceiver(sign);
                    signBit = c;
                } else {
                    LongConstantInstruction c = new LongConstantInstruction();
                    c.setConstant(0x8000000000000000L);
                    c.setReceiver(sign);
                    signBit = c;
                }

                BinaryInstruction xor = new BinaryInstruction(BinaryOperation.XOR,
                    isFloat ? NumericOperandType.INT : NumericOperandType.LONG);
                xor.setFirstOperand(bits);
                xor.setSecondOperand(sign);
                xor.setReceiver(flipped);

                InvokeInstruction fromBits = new InvokeInstruction();
                fromBits.setType(InvocationType.SPECIAL);
                fromBits.setMethod(isFloat ? BITS_TO_FLOAT : BITS_TO_DOUBLE);
                fromBits.setArguments(flipped);
                fromBits.setReceiver(negate.getReceiver());

                for (Instruction insn : List.of(toBits, signBit, xor, fromBits)) insn.setLocation(negate.getLocation());
                negate.insertPreviousAll(List.of(toBits, signBit, xor));
                negate.replace(fromBits);
            }
        }
    }
}
