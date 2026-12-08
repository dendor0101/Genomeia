package io.github.some_example_name.teavm;

import com.badlogic.gdx.ApplicationLogger;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import org.teavm.jso.JSBody;

/**
 * Консоль браузера для System.out/err и логов Gdx.
 *
 * В сборке WebAssembly System.out TeaVM портит вывод после первой строки с кириллицей: дальше
 * в консоль идут обрывки и повторы начала строк («сессия пиш�BugSeя»). Итог повтора .bug,
 * ошибки уровня и всё прочее, что игра пишет в лог, становилось нечитаемым. Здесь вывод
 * собирается по строкам в байтах, декодируется как UTF-8 и уходит в console.log/console.error
 * целой строкой.
 */
final class WebConsole {
    private WebConsole() {
    }

    @JSBody(params = {"text"}, script = "console.log(text);")
    private static native void log(String text);

    @JSBody(params = {"text"}, script = "console.error(text);")
    private static native void error(String text);

    /** Подменить System.out и System.err. Звать до всего остального. */
    static void install() {
        System.setOut(new PrintStream(new LineStream(false), true));
        System.setErr(new PrintStream(new LineStream(true), true));
    }

    /** Логгер Gdx мимо System.out: та же строка в консоль, ошибки — со стеком. */
    static final class Logger implements ApplicationLogger {
        @Override
        public void log(String tag, String message) {
            WebConsole.log(tag + ": " + message);
        }

        @Override
        public void log(String tag, String message, Throwable exception) {
            WebConsole.log(tag + ": " + message + "\n" + stackTrace(exception));
        }

        @Override
        public void error(String tag, String message) {
            WebConsole.error(tag + ": " + message);
        }

        @Override
        public void error(String tag, String message, Throwable exception) {
            WebConsole.error(tag + ": " + message + "\n" + stackTrace(exception));
        }

        @Override
        public void debug(String tag, String message) {
            WebConsole.log(tag + ": " + message);
        }

        @Override
        public void debug(String tag, String message, Throwable exception) {
            WebConsole.log(tag + ": " + message + "\n" + stackTrace(exception));
        }

        private static String stackTrace(Throwable t) {
            StringBuilder sb = new StringBuilder(String.valueOf(t));
            for (StackTraceElement e : t.getStackTrace()) sb.append("\n    at ").append(e);
            Throwable cause = t.getCause();
            if (cause != null && cause != t) sb.append("\nCaused by: ").append(stackTrace(cause));
            return sb.toString();
        }
    }

    /** Байты до перевода строки; строка целиком — в консоль. */
    private static final class LineStream extends OutputStream {
        private final boolean isError;
        private final ByteArrayOutputStream line = new ByteArrayOutputStream();

        LineStream(boolean isError) {
            this.isError = isError;
        }

        @Override
        public void write(int b) {
            if (b == '\n') {
                emit();
            } else if (b != '\r') {
                line.write(b);
            }
        }

        @Override
        public void flush() {
            if (line.size() > 0) emit();
        }

        private void emit() {
            String text = new String(line.toByteArray(), StandardCharsets.UTF_8);
            line.reset();
            if (isError) error(text);
            else log(text);
        }
    }
}
