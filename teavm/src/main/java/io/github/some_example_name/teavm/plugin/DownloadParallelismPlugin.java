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
import org.teavm.model.instructions.IntegerConstantInstruction;
import org.teavm.model.instructions.PutFieldInstruction;
import org.teavm.vm.spi.TeaVMHost;
import org.teavm.vm.spi.TeaVMPlugin;

/**
 * ВЕБ: БОЛЬШЕ ОДНОВРЕМЕННЫХ ЗАГРУЗОК ПРИ СТАРТЕ.
 *
 * gdx-teavm (AssetLoadImpl) качает ресурсы предзагрузки не больше чем по 5 за раз (закрытое поле
 * maxMultiDownloadCount, настройки нет). На itch.io каждый файл идёт медленно — около 0.5 МБ/с
 * (замер 08.12: трек 1.7 МБ — 3 с), и скорость упиралась в число потоков, а не в канал: меню
 * появлялось через 15–20 с. Хост itch.io отдаёт по HTTP/2, там один канал на все файлы, и
 * ограничения браузера «6 на сайт» нет. Поэтому — {@link #PARALLEL} за раз.
 *
 * Плагин компилятора: в конструкторе AssetLoadImpl константа, которую пишут в
 * maxMultiDownloadCount, заменяется на {@link #PARALLEL}. Не нашлась ровно одна такая запись —
 * сборка падает (другая версия gdx-teavm), а не молча оставляет 5.
 */
public final class DownloadParallelismPlugin implements TeaVMPlugin, ClassHolderTransformer {
    private static final String LOADER = "com.github.xpenatan.gdx.teavm.backends.web.assetloader.AssetLoadImpl";
    private static final String FIELD = "maxMultiDownloadCount";
    static final int PARALLEL = 16;

    @Override
    public void install(TeaVMHost host) {
        host.add(this);
    }

    @Override
    public void transformClass(ClassHolder cls, ClassHolderTransformerContext context) {
        if (!cls.getName().equals(LOADER)) return;
        List<IntegerConstantInstruction> found = new ArrayList<>();
        for (MethodHolder method : cls.getMethods()) {
            if (!method.getName().equals("<init>") || method.getProgram() == null) continue;
            Program program = method.getProgram();
            for (int b = 0; b < program.basicBlockCount(); b++) {
                BasicBlock block = program.basicBlockAt(b);
                if (block == null) continue;
                List<IntegerConstantInstruction> constants = new ArrayList<>();
                for (Instruction insn : block) {
                    if (insn instanceof IntegerConstantInstruction) {
                        constants.add((IntegerConstantInstruction) insn);
                    } else if (insn instanceof PutFieldInstruction) {
                        PutFieldInstruction put = (PutFieldInstruction) insn;
                        if (!put.getField().getFieldName().equals(FIELD)) continue;
                        Variable value = put.getValue();
                        for (IntegerConstantInstruction c : constants) {
                            if (c.getReceiver() == value) found.add(c);
                        }
                    }
                }
            }
        }
        if (found.size() != 1) {
            throw new IllegalStateException("DownloadParallelismPlugin: в " + LOADER + " ждали одну запись "
                + FIELD + " константой, нашли " + found.size() + " — другая версия gdx-teavm, проверить заново");
        }
        int was = found.get(0).getConstant();
        found.get(0).setConstant(PARALLEL);
        System.out.println("DownloadParallelismPlugin: загрузок за раз " + was + " → " + PARALLEL);
    }
}
