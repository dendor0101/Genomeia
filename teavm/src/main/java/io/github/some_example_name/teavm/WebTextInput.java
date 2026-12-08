package io.github.some_example_name.teavm;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.InputProcessor;
import io.github.some_example_name.old.core.PlatformTuning;
import io.github.some_example_name.old.core.ui.KeyboardFocus;
import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;

/**
 * ВВОД ТЕКСТА В БРАУЗЕРЕ: скрытое поле ввода вместо «клавиатура прямо в холст».
 *
 * ЗАЧЕМ (08.12, жалобы автора: «не могу писать ни в отчёт, ни в редакторе генома — на ПК и на
 * телефоне»).
 *  - Телефон: экранную клавиатуру браузер показывает только для поля ввода в фокусе, а у
 *    gdx-teavm setOnscreenKeyboardVisible пустой — печатать на телефоне было нельзя вовсе.
 *  - itch.io: игра во фрейме, а фокус клавиатуры у фрейма с холстом ненадёжен — нажатия уходили
 *    странице itch.io (пробел прокручивал её). Поле ввода в фокусе держит клавиатуру во фрейме.
 *  - Ввод через браузер (beforeinput) — это и раскладки с составными знаками, и автозамена, и
 *    китайский/японский ввод (compositionend), чего события клавиш не дают.
 *
 * КАК. Пока в сцене фокус на текстовом поле (KeyboardFocus.textFieldFocused), в фокусе невидимое
 * &lt;textarea&gt;. Набранное браузер не вставляет в него (preventDefault у beforeinput), а знаками
 * отдаёт игре через keyTyped — как раньше keypress. Клавиши без знака (стрелки, Backspace, Enter,
 * Ctrl+…) по-прежнему идут в WebInput gdx-teavm всплытием keydown; keypress из поля дальше не
 * пускается, иначе буква пришла бы дважды. Фокус ставится в обработчике отпускания пальца или
 * кнопки мыши — синхронно с жестом, иначе iOS клавиатуру не покажет; на ПК ещё и раз в кадр.
 *
 * Заодно колесо мыши и пробел/стрелки вне поля больше не прокручивают страницу, в которую встроена
 * игра (жалоба 08.12: «при скролле колесиком в игре начинает скроллиться страница»).
 */
final class WebTextInput {
    private WebTextInput() {
    }

    @JSFunctor
    interface TextSink extends JSObject {
        void accept(String text);
    }

    @JSFunctor
    interface FocusQuery extends JSObject {
        boolean textFieldFocused();
    }

    static void install() {
        installNative(WebTextInput::deliver, () -> KeyboardFocus.INSTANCE.textFieldFocused(Gdx.input.getInputProcessor()));
    }

    /** Раз в кадр: поле ушло из фокуса — убрать клавиатуру; на ПК — и поставить фокус без жеста. */
    static void sync() {
        boolean focused = KeyboardFocus.INSTANCE.textFieldFocused(Gdx.input.getInputProcessor());
        syncNative(focused, !PlatformTuning.INSTANCE.isTouchUi());
    }

    private static void deliver(String text) {
        InputProcessor processor = Gdx.input.getInputProcessor();
        if (processor == null) return;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            processor.keyTyped(c == '\r' ? '\n' : c);
        }
    }

    @JSBody(params = {"sink", "query"}, script = ""
        + "var ta = document.createElement('textarea');"
        + "ta.id = 'genomeia-text-input';"
        + "['autocomplete','autocorrect','autocapitalize'].forEach(function(a){ ta.setAttribute(a, 'off'); });"
        + "ta.setAttribute('spellcheck', 'false'); ta.setAttribute('aria-hidden', 'true'); ta.tabIndex = -1;"
        // 16px — иначе iOS увеличивает страницу при фокусе; у края и прозрачное — не видно и не прыгает.
        + "ta.style.cssText = 'position:fixed;left:0;top:0;width:1px;height:1px;opacity:0;border:0;padding:0;"
        + "margin:0;font-size:16px;resize:none;pointer-events:none;overflow:hidden;';"
        + "document.body.appendChild(ta);"
        + "window.__genomeiaTextInput = ta;"
        + "ta.addEventListener('keypress', function(e){ e.stopPropagation(); });"
        + "ta.addEventListener('beforeinput', function(e){"
        + "  if (e.isComposing) return;"
        + "  var t = e.inputType;"
        + "  if (t === 'insertText' || t === 'insertReplacementText') { if (e.data) sink(e.data); e.preventDefault(); }"
        + "  else if (t === 'insertLineBreak' || t === 'insertParagraph') { sink('\\n'); e.preventDefault(); }"
        + "  else if (t === 'deleteContentBackward') { sink('\\b'); e.preventDefault(); }"
        + "  else if (t === 'deleteContentForward') { sink('\\u007f'); e.preventDefault(); }"
        + "});"
        + "ta.addEventListener('compositionend', function(e){ if (e.data) sink(e.data); ta.value = ''; });"
        + "ta.addEventListener('input', function(e){ if (!e.isComposing) ta.value = ''; });"
        + "function follow(){"
        + "  if (query()) { if (document.activeElement !== ta) ta.focus({preventScroll: true}); }"
        + "  else if (document.activeElement === ta) ta.blur();"
        + "}"
        + "document.addEventListener('touchend', follow, false);"
        + "document.addEventListener('mouseup', follow, false);"
        + "document.addEventListener('wheel', function(e){ e.preventDefault(); }, {passive: false});"
        + "document.addEventListener('keydown', function(e){"
        + "  if (e.target === ta) return;"
        + "  var k = e.key;"
        + "  if (k === ' ' || k === 'ArrowUp' || k === 'ArrowDown' || k === 'ArrowLeft' || k === 'ArrowRight'"
        + "      || k === 'PageUp' || k === 'PageDown' || k === 'Home' || k === 'End') e.preventDefault();"
        + "}, false);")
    private static native void installNative(TextSink sink, FocusQuery query);

    @JSBody(params = {"focused", "focusWithoutGesture"}, script = ""
        + "var ta = window.__genomeiaTextInput; if (!ta) return;"
        + "if (!focused) { if (document.activeElement === ta) ta.blur(); }"
        + "else if (focusWithoutGesture && document.activeElement !== ta) ta.focus({preventScroll: true});")
    private static native void syncNative(boolean focused, boolean focusWithoutGesture);
}
