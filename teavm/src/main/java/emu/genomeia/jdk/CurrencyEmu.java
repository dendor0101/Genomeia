package emu.genomeia.jdk;

import com.github.xpenatan.gdx.teavm.backends.web.gen.Emulate;
import java.util.Currency;
import java.util.Locale;

/**
 * ВЕБ: java.util.Currency.getInstance(Locale) без падения на языке без валюты.
 *
 * ЗАЧЕМ. Каждый NumberFormat в TeaVM (а через него String.format с %f — даже с Locale.ROOT) в
 * конструкторе берёт валюту языка ПО УМОЛЧАНИЮ. Страну для языка без страны («ru» из браузера)
 * TeaVM ищет в данных CLDR, а их в сборку кладёт только для английского; страна выходит пустой,
 * в его таблице стран пустому коду соответствует «British Sovereign Base Areas» с валютой CYP,
 * а CYP (кипрский фунт, отменён в 2008) в списке валют нет — IllegalArgumentException
 * «Currency not found: CYP» на каждом кадре с числом. В браузере с русским языком игра вставала
 * сразу после входа в мир (28.11); с английским — нет, поэтому безголовый Chrome это не ловил.
 *
 * Язык по умолчанию подменять нельзя: по нему игра выбирает язык интерфейса, а смена языка в
 * настройках делает Locale.setDefault. Поэтому здесь: страна не определилась или её валюты нет в
 * списке — null, как TeaVM и так отдаёт для неизвестной страны. Валюта игре не нужна (денежных
 * форматов нет), на мир это не влияет.
 */
@Emulate(value = Currency.class, updateCode = true)
public class CurrencyEmu {
    @Emulate
    public static Currency getInstance(Locale locale) {
        return WebCurrency.forLocale(locale);
    }
}
