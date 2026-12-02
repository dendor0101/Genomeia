package io.github.some_example_name.cobaltcompat;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import org.junit.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.squiddev.cobalt.LuaString;

/**
 * Сторож cobalt-compat: замена совпадает с Arrays побитово, а в классах Cobalt, которые получает игра,
 * не осталось вызовов Arrays по диапазону (на Android до 13 их нет — краш 02.12.2026).
 */
public class CobaltArraysTest {

    @Test
    public void sameResultsAsJdk() {
        Random random = new Random(20261202L);
        int checks = 0;
        for (int round = 0; round < 20000; round++) {
            // Маленький алфавит: совпадения кусков и общие начала встречаются часто.
            byte[] a = randomBytes(random, random.nextInt(12));
            byte[] b = random.nextInt(4) == 0 ? a.clone() : randomBytes(random, random.nextInt(12));
            int aFrom = random.nextInt(a.length + 1);
            int aTo = aFrom + random.nextInt(a.length - aFrom + 1);
            int bFrom = random.nextInt(b.length + 1);
            int bTo = bFrom + random.nextInt(b.length - bFrom + 1);
            assertEquals(Arrays.equals(a, aFrom, aTo, b, bFrom, bTo), CobaltArrays.equals(a, aFrom, aTo, b, bFrom, bTo));
            assertEquals(Arrays.mismatch(a, aFrom, aTo, b, bFrom, bTo), CobaltArrays.mismatch(a, aFrom, aTo, b, bFrom, bTo));
            checks++;
        }
        assertEquals(20000, checks);
    }

    @Test
    public void luaStringsCompareAsBefore() {
        // Через сами классы Cobalt — те, что получает игра: equals и compareTo идут через замену.
        assertTrue(LuaString.valueOf("abc").equals(LuaString.valueOf("abc")));
        assertTrue(!LuaString.valueOf("abc").equals(LuaString.valueOf("abd")));
        assertTrue(LuaString.valueOf("abc").compareTo(LuaString.valueOf("abd")) < 0);
        assertTrue(LuaString.valueOf("abd").compareTo(LuaString.valueOf("abc")) > 0);
        assertTrue(LuaString.valueOf("ab").compareTo(LuaString.valueOf("abc")) < 0);
        assertEquals(0, LuaString.valueOf("Лист").compareTo(LuaString.valueOf("Лист")));
        // Байты выше 127: сравнение без знака, как в Lua.
        assertTrue(LuaString.valueOf("ÿ").compareTo(LuaString.valueOf("a")) > 0);
    }

    @Test
    public void cobaltHasNoRangedArraysCalls() throws IOException {
        List<String> found = new ArrayList<>();
        int compatCalls = 0;
        // Оба метода LuaString, где они были; полный обход jar — в задаче patchCobalt.
        for (String name : new String[]{"org/squiddev/cobalt/LuaString.class"}) {
            try (InputStream in = CobaltArraysTest.class.getClassLoader().getResourceAsStream(name)) {
                assertTrue("нет класса " + name, in != null);
                int[] compat = {0};
                new ClassReader(in).accept(new ClassVisitor(Opcodes.ASM9) {
                    @Override
                    public MethodVisitor visitMethod(int access, String method, String desc, String signature, String[] exceptions) {
                        return new MethodVisitor(Opcodes.ASM9) {
                            @Override
                            public void visitMethodInsn(int opcode, String owner, String callee, String calleeDesc, boolean itf) {
                                if (owner.equals("java/util/Arrays") && calleeDesc.startsWith("([BII[BII)")) {
                                    found.add(method + " -> Arrays." + callee + calleeDesc);
                                }
                                if (owner.equals("io/github/some_example_name/cobaltcompat/CobaltArrays")) compat[0]++;
                            }
                        };
                    }
                }, 0);
                compatCalls += compat[0];
            }
        }
        assertEquals("вызовы Arrays по диапазону в Cobalt: " + found, 0, found.size());
        assertEquals("LuaString.equals и compareTo должны звать CobaltArrays", 2, compatCalls);
    }

    private static byte[] randomBytes(Random random, int length) {
        byte[] bytes = new byte[length];
        byte[] alphabet = {0, 1, 'a', (byte) 0x80, (byte) 0xff};
        for (int i = 0; i < length; i++) bytes[i] = alphabet[random.nextInt(alphabet.length)];
        return bytes;
    }
}
