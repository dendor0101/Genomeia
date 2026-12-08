package io.github.some_example_name.teavm.plugin;

import java.util.ArrayList;
import java.util.List;
import org.teavm.model.BasicBlock;
import org.teavm.model.ClassHolder;
import org.teavm.model.ClassHolderTransformer;
import org.teavm.model.ClassHolderTransformerContext;
import org.teavm.model.Instruction;
import org.teavm.model.MethodHolder;
import org.teavm.model.Program;
import org.teavm.model.Variable;
import org.teavm.model.instructions.BinaryInstruction;
import org.teavm.model.instructions.BinaryOperation;
import org.teavm.model.instructions.IntegerConstantInstruction;
import org.teavm.model.instructions.NumericOperandType;
import org.teavm.vm.spi.TeaVMHost;
import org.teavm.vm.spi.TeaVMPlugin;

/**
 * ВЕБ: ByteBuffer.allocateDirect БЕЗ ЛОЖНОГО OutOfMemoryError.
 *
 * В WebAssembly (wasm-gc) TeaVM 0.14 кладёт direct-буферы в свою кучу в линейной памяти
 * (org.teavm.runtime.heap.Heap). Когда подходящего свободного блока нет, Heap.alloc растит кучу на
 * «нужно = размер − свободный хвост». Если хвост кучи занят, хвоста нет, и куча растёт ровно на
 * размер данных, округлённый до страницы 64 КБ, — а новому блоку нужен ещё заголовок. При размере,
 * кратном 64 КБ, блок выходит на заголовок меньше запрошенного, повторная попытка не находит места,
 * и allocateDirect бросает OutOfMemoryError при почти пустой памяти. Текстуры микроскопа по 4 МБ
 * (1024×1024×4, OpticalPipeline) попадали ровно сюда: «чёрный экран» после возврата в меню (28.11,
 * стек: MenuMicroscopeBackground → OpticalPipeline.<init> → BufferUtils.newByteBuffer). Падало не
 * каждый раз — только когда хвост кучи был занят. Проверка — адрес страницы ?selftest=buffers
 * (TeaVMLauncher): 29.11 без правки FAIL на 8190-м буфере по 64 КБ, с правкой все 9000 OK.
 *
 * Плагин компилятора: в Heap.alloc к «нужно» прибавляется {@link #PAD} байт — запас на заголовок
 * блока. Цена: изредка куча растёт на одну лишнюю страницу. Сборка печатает строку о правке; не
 * нашлась единственная разность в Heap.alloc (другая версия TeaVM) — сборка падает, а не молча
 * собирает с ошибкой.
 */
public final class HeapAllocFixPlugin implements TeaVMPlugin, ClassHolderTransformer {
    private static final String HEAP = "org.teavm.runtime.heap.Heap";
    /** Больше заголовка блока кучи (HeapRecord — два int) с запасом на выравнивание. */
    private static final int PAD = 64;

    @Override
    public void install(TeaVMHost host) {
        host.add(this);
    }

    @Override
    public void transformClass(ClassHolder cls, ClassHolderTransformerContext context) {
        if (!cls.getName().equals(HEAP)) return;
        for (MethodHolder method : cls.getMethods()) {
            if (!method.getName().equals("alloc") || method.getProgram() == null) continue;
            Program program = method.getProgram();
            List<BinaryInstruction> subs = new ArrayList<>();
            for (int b = 0; b < program.basicBlockCount(); b++) {
                BasicBlock block = program.basicBlockAt(b);
                if (block == null) continue;
                for (Instruction insn : block) {
                    if (insn instanceof BinaryInstruction) {
                        BinaryInstruction bin = (BinaryInstruction) insn;
                        if (bin.getOperation() == BinaryOperation.SUBTRACT && bin.getOperandType() == NumericOperandType.INT) {
                            subs.add(bin);
                        }
                    }
                }
            }
            if (subs.size() != 1) {
                throw new IllegalStateException("HeapAllocFixPlugin: в Heap.alloc ждали одну разность int, нашли "
                    + subs.size() + " — другая версия TeaVM, проверить правку заново");
            }
            BinaryInstruction need = subs.get(0);
            Variable result = need.getReceiver();
            Variable raw = program.createVariable();
            need.setReceiver(raw);
            IntegerConstantInstruction pad = new IntegerConstantInstruction();
            pad.setConstant(PAD);
            pad.setReceiver(program.createVariable());
            pad.setLocation(need.getLocation());
            BinaryInstruction add = new BinaryInstruction(BinaryOperation.ADD, NumericOperandType.INT);
            add.setFirstOperand(raw);
            add.setSecondOperand(pad.getReceiver());
            add.setReceiver(result);
            add.setLocation(need.getLocation());
            need.insertNextAll(List.of(pad, add));
            System.out.println("HeapAllocFixPlugin: Heap.alloc растит кучу с запасом " + PAD + " байт на заголовок");
        }
    }
}
