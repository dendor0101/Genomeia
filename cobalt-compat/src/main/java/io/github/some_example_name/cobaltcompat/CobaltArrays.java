package io.github.some_example_name.cobaltcompat;

/**
 * Замена двух методов java.util.Arrays, которые Cobalt (Lua уровней) зовёт из LuaString.equals и
 * LuaString.compareTo: сравнение кусков байтовых массивов. Они из Java 9, а в Android есть только с API 33
 * (Android 13). На Android 12 и ниже первая же машина Lua падала с NoSuchMethodError — отчёты 02.12.2026 с
 * Xiaomi на Android 11: релизная сборка вылетала на старте любого уровня кампании. R8 эти методы не
 * переносит назад, а только выносит вызов в отдельный метод.
 *
 * Вызовы подменяет сборка модуля (cobalt-compat/build.gradle, задача patchCobalt) — на всех платформах
 * одинаково, поэтому ПК, телефон и повтор .bug исполняют один и тот же код. Результат совпадает с
 * Arrays побитово (сторож — CobaltArraysTest). Цена: обычный цикл вместо векторной встроенной функции JDK;
 * строки Lua в скриптах уровней короткие, разницы не видно.
 *
 * Проверок границ, как у Arrays, нет: Cobalt передаёт только верные куски, а выход за массив всё равно
 * бросит ArrayIndexOutOfBoundsException.
 */
public final class CobaltArrays {
    private CobaltArrays() {
    }

    /** Как Arrays.equals(byte[], int, int, byte[], int, int) из Java 9. */
    public static boolean equals(byte[] a, int aFrom, int aTo, byte[] b, int bFrom, int bTo) {
        int length = aTo - aFrom;
        if (length != bTo - bFrom) return false;
        for (int i = 0; i < length; i++) {
            if (a[aFrom + i] != b[bFrom + i]) return false;
        }
        return true;
    }

    /**
     * Как Arrays.mismatch(byte[], int, int, byte[], int, int) из Java 9: номер первого различного байта от
     * начала кусков; -1, если куски равны; длина короткого, если он — начало длинного.
     */
    public static int mismatch(byte[] a, int aFrom, int aTo, byte[] b, int bFrom, int bTo) {
        int aLength = aTo - aFrom;
        int bLength = bTo - bFrom;
        int length = Math.min(aLength, bLength);
        for (int i = 0; i < length; i++) {
            if (a[aFrom + i] != b[bFrom + i]) return i;
        }
        return aLength == bLength ? -1 : length;
    }
}
