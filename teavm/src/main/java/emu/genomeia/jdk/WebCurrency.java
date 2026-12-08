package emu.genomeia.jdk;

import java.util.Currency;
import java.util.Locale;
import org.teavm.classlib.impl.currency.CurrencyHelper;
import org.teavm.classlib.impl.unicode.CLDRHelper;
import org.teavm.platform.metadata.ResourceMap;
import org.teavm.platform.metadata.StringResource;

/**
 * Тело {@link CurrencyEmu}: отдельным классом, потому что gdx-teavm переносит в подменяемый класс
 * только методы с @Emulate. Повторяет TeaVM (язык → страна → код валюты), но вместо исключения
 * отдаёт null.
 */
final class WebCurrency {
    private WebCurrency() {
    }

    static Currency forLocale(Locale locale) {
        if (locale == null) throw new NullPointerException();
        String country = CLDRHelper.resolveCountry(locale.getLanguage(), locale.getCountry());
        if (country == null || country.isEmpty()) return null;
        ResourceMap<StringResource> map = CurrencyHelper.getCountryToCurrencyMap();
        if (!map.has(country)) return null;
        try {
            return Currency.getInstance(map.get(country).getValue());
        } catch (IllegalArgumentException e) {
            // Код из таблицы стран, которого нет в списке валют (отменённые CYP, BYR и т. п.).
            return null;
        }
    }
}
