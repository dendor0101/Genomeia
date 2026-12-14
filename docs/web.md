# Веб-версия (TeaVM → WebAssembly)

Игра в браузере — тот же `:core`, собранный TeaVM (gdx-teavm 1.5.6, TeaVM 0.14) в WebAssembly.
Мир в браузере считается в одном потоке и **побитово так же, как на ПК**: `.bug`, записанный на ПК,
повторяется в браузере с совпавшими хэшами мира (28.11: обычный сценарий `bugReplayCheck` и старт
уровнем на lua — «сверок 53, все совпали»).

## Сборка и запуск

```
gradlew :teavm:buildRelease        # teavm/build/dist/webapp — WebAssembly, для игроков
gradlew :teavm:clean :teavm:webZip # teavm/build/genomeia-web.zip — архив для itch.io без ресурсов старых сборок
gradlew :teavm:runRelease          # сборка и Jetty на http://localhost:8080/
gradlew :teavm:buildDebug          # отладочный wasm: имена методов в стеке
gradlew :teavm:buildRelease -Pjs   # JavaScript вместо wasm — только для отладки, НЕ побитово (см. ниже)
gradlew :teavm:test                # сверка fdlibm со StrictMath и сохранения файлов — на JVM
gradlew :teavm:buildRelease -Pnames # релиз с именами функций: стек ошибки читается (wasm вдвое больше, игрокам — без -Pnames)
```

Готовую папку можно отдать любым статическим сервером, например `jwebserver -d teavm/build/dist/webapp -p 8092`.

## Фон меню

В браузере меню открывается в Debug. После первых кадров `WebShaderWarmup` по одной передаёт
тяжёлые программы микроскопа в WebGL. Скрипт `menu-warmup.js` опрашивает `COMPLETION_STATUS_KHR`
и читает результат компоновки только после готовности. После успешной подготовки меню переходит
на микроскоп с обычной проверкой времени кадра. Без расширения, при сбое или тайм-ауте остаётся
Debug. Выбор шейдера в самой симуляции от этого не меняется.

Для проверки очереди запустить `node teavm/src/test/web/menu-warmup.cjs`. В новом профиле
браузера проверить первый кадр, работу кнопок до смены фона и переход на микроскоп.
Повторный запуск в том же профиле может использовать кэш уже скомпилированных шейдеров.

## Выкладка на свой сервер (https://199.189.252.141/play/)

```
gradlew :teavm:buildRelease                 # без -Pnames
python server/web/deploy_web.py --dry-run   # собрать архив и показать скрипт для сервера
python server/web/deploy_web.py             # выложить: ssh и scp дважды спросят пароль сервера
```

Скрипт (`server/web/deploy_web.py`, только стандартная библиотека и OpenSSH) кладёт игру в
`/var/www/genomeia-web/releases/<время>/play/` и переключает ссылку `current`; в nginx добавляет то,
чего нет: `location /play/` и CORS у `/upload` (копия конфига до правки, откат при неудачном
`nginx -t`). Сервис отчётов, сертификат и пароли не трогает. Откат игры — перевести ссылку `current`
на прежний каталог в `releases/`. Отчёт о баге из `/play/` уходит на тот же адрес — CORS для него не
нужен, он для itch.io. Проверки без сети: `python -m unittest server/web/test_deploy_web.py`.

## Замеры в браузере

Безголовый Chrome по CDP (`Profiler` — профиль процессора, сводка по функциям). Сборка `-Pnames`,
иначе в профиле `wasm-function[N]`. **Кэш браузера выключать** (`Network.setCacheDisabled`):
`app.wasm` всегда по одному адресу, и Chrome без этого отдаёт прежнюю сборку — 29.11 так полдня
сравнивались одинаковые файлы. Проверять, что загружено: `performance.getEntriesByType('resource')`
(`transferSize` 0 — из кэша). Шум прогонов на ПК с параллельными сессиями — до ±20%.

## Параметры адреса страницы

- `?replay=replays/x.bug` — скачать `.bug` с того же сайта и повторить его (тот же `BugReplay`, что
  на ПК). Итог — в консоли браузера и на экране: «Состояние мира: сверок N, все совпали» или
  «РАЗОШЛОСЬ — …». Так проверяется, что браузер считает мир как ПК.
- `?sys=имя=значение,имя2=значение2` — системные свойства до старта, как `-D` на ПК
  (например `genomeia.stateHashPeriod=1` для `.bug`, записанного с хэшем на каждом тике).
- `?mem=1` — занятая память страницы в консоль раз в 3 с.
- `?physics=ISLANDS=0` — ключи исполнения мира физики, как `--es physics` у стенда на телефоне
  (`PlatformTuning.physicsExecutionKeys`): биты не меняют, только скорость — для замеров.
- `?selftest=buffers` — проверка правки кучи direct-буферов (`HeapAllocFixPlugin`): в консоли
  «selftest buffers: OK» или «FAIL на буфере N». Занимает ~560 МБ, только для проверки.
- `?touch=1` / `?touch=0` — интерфейс телефона или ПК принудительно. Без параметра решает устройство:
  есть мышь (`(any-pointer: fine)`) — ПК, нет — телефон.

## Проверка побитовости с ПК

1. На ПК: `gradlew :lwjgl3:bugReplayCheck` (или `-Plevel` — со стартом уровнем на lua). `.bug` записи
   лежит в `bugs/`, путь — в `lwjgl3/build/bugReplayCheck/last-bug.txt`.
2. Положить его в `teavm/build/dist/webapp/replays/` и открыть `?replay=replays/<имя>.bug`.
3. Без видимого окна — безголовый Chrome со своим профилем, консоль страницы пишется в лог:
   `chrome --headless=new --user-data-dir=<пустая папка> --enable-logging=stderr "http://localhost:8092/?replay=replays/x.bug"`.
   Скрытая вкладка браузера не годится: без кадров (requestAnimationFrame) тики в вебе не идут.

## Как устроено

**Потоки.** Многопоточность — в модуле `:threads` (пул воркеров `ParallelExecutor`, поток симуляции
`ThreadedSimulationLoop`, межпоточная очередь команд); его подключают лаунчеры ПК, Android и iOS
(`Threads.install()`, на ПК — `DesktopPlatform.install()`). В `:core` только договоры `core/threads`
(`StageExecutor`, `SimulationLoop`, `Threading`) и однопоточные версии. Веб модуль `:threads` не
подключает: тики идут в кадре экрана симуляции (`FrameSimulationLoop`), стадии — по порядку в одном
потоке (`SerialExecutor`). Мир от этого не меняется — это и сверяет `bugReplayCheck -PreplayWorkers=1`.

**Окно уровня (lua `popup`).** С потоком симуляции скрипт ждёт закрытия окна посреди тика. В кадре
ждать негде: тик доходит до конца, а следующих тиков нет, пока окно открыто. Ожидание — это время,
а не тики, поэтому мир тот же (повтор `.bug` не ждёт вовсе и сходится по хэшам).

**Файлы.** Ядро работает с файлами через `FileHandle.file()`/`java.io.File`, а у gdx-teavm их нет.
`WebGameFiles` подменяет `Gdx.files`: local/absolute — обычные `FileHandle` поверх `java.io.File` TeaVM
(файловая система в памяти страницы). `PersistentFileSystem` копирует файлы игрока (геномы, миры,
уровни, настройки среды) в IndexedDB и при старте страницы возвращает их обратно. `local(...)` даёт
относительный `File`, поэтому рабочий каталог файловой системы — сам корень хранимых файлов
`/genomeia/local` (`PersistentFileSystem.getUserDir`); с каталогом «/» геномы ложились мимо него и
пропадали после перезагрузки (найдено 28.11).

**ПК или телефон.** `Gdx.app.type` в браузере всегда `WebGL`, поэтому интерфейс выбирает `FormFactor`
(`:core`): `isDesktopLike` — правая кнопка мыши как «последнее действие», Ctrl, горячие клавиши;
`isAndroidLike` — кнопки «нейросвязи» и «последнее действие» в редакторе, шрифты телефона. Проверки
самой ОС (пути файлов, версия шейдера, экспорт на Android) остаются на `Gdx.app.type`.

**Отчёт о баге.** `Gdx.net` браузера портит двоичное тело, поэтому лаунчер ставит
`HostServices.postBytes` (свой `fetch`). Запрос из браузера — кросс-доменный: сервер отчётов обязан
отвечать `Access-Control-Allow-Origin` на `/upload` (`server/bug-reports/nginx.conf`), иначе браузер
не отдаст ответ, и отчёт считается неотправленным.

**При закрытии или перезагрузке страницы** в консоли бывает `dereferencing a null pointer` из
`wasm-gc-runtime` — это выгрузка старой страницы, на игру не влияет.

**Чего нет в браузере и как обойдено** (подмены механизмом gdx-teavm `@Emulate` — `teavm/src/main/java/emu/genomeia`):

| Что | Почему ломало | Решение |
| --- | --- | --- |
| `float` в JavaScript | TeaVM считает float как double JS — мир расходится с первых тиков | сборка в WebAssembly (по умолчанию) |
| `StrictMath`/`Math` | TeaVM отдаёт их Math движка JS; V8 даёт другой последний бит double в 3–24% случаев (и браузеры различаются между собой) | `FdLibm` — fdlibm 5.3 на Java, побитово как StrictMath JDK (тест `FdLibmTest`) |
| `-x` у float/double | TeaVM генерирует `0 - x`: +0.0 вместо -0.0 | плагин компилятора `ExactNegationPlugin`: переворот знакового бита на месте (reinterpret + xor, без вызова функции) |
| `Math.round` | в TeaVM половина округляется от нуля | `MathEmu.round` по определению JDK |
| `toRadians` | в TeaVM `x·π/180` (два округления) | формула JDK |
| `Random.nextInt(bound)` | в TeaVM другой алгоритм | `PortableRandom` в `:core` (тест `PortableRandomTest`) |
| `Locale.forLanguageTag` | нет в TeaVM | `localeOfTag` в `:core` (тест `LanguageTagsTest`) |
| Rust, JNI, Cleaner, StackWalker | нет в браузере | заглушки `RustPhysicsEmu`, `RustShadowEmu`, `RustEngineEmu` |
| пул стендов `PhysicsWorkers.shared` | потоки | `SerialPhysicsWorkers` |
| `ThreadLocalRandom` (Kotlin `Random.Default`) | падает в TeaVM при создании | `PlatformThreadLocalRandomEmu` |
| `isGL30Available()` | в gdx-teavm всегда false | `WebGraphicsEmu` |
| текстуры `UNSIGNED_INT` | WebGL2 требует `Uint32Array` | `WebGL20Emu` |
| рисование во float-текстуры | нужны расширения WebGL2 | `WebGlExtensions` |
| `System.out` в wasm | портит строки после первой кириллицы | `WebConsole` |
| `String.format` с `%n`, `%e`, `%g` | `Formatter` TeaVM знает только `% b c d f h o s x` (и заглавные) — остальное бросает `UnknownFormatConversionException` («Сохранить и тестировать», вкладка «Формулы») | `%n` → `System.lineSeparator()`, `%e` → `formatScientific` (`FormulaGraph.kt`, тест сверки с JDK) |
| `Currency.getInstance(Locale)` | любой `NumberFormat` (и `String.format` с `%f`, даже с `Locale.ROOT`) берёт валюту языка по умолчанию; для языка без страны (`ru` из браузера) TeaVM не находит страну (данные CLDR в сборке только для английского), попадает на отменённую валюту CYP и бросает исключение — с русским браузером игра вставала сразу после входа в мир | `CurrencyEmu`: нет страны или валюты — `null` |
| `ByteBuffer.allocateDirect` | куча direct-буферов TeaVM (`Heap.alloc`) при занятом хвосте растёт ровно на размер данных, без заголовка блока: запрос, кратный 64 КБ, падал с `OutOfMemoryError` при почти пустой памяти — текстуры микроскопа по 4 МБ давали чёрный экран при возврате в меню (не каждый раз) | плагин компилятора `HeapAllocFixPlugin` (+64 байта к росту), проверка `?selftest=buffers` |
| `br_on_cast` / `br_on_cast_fail` в wasm | Safari (iOS 18.7, 08.12) их не знает — модуль не разбирается («invalid extended GC op 24»), чёрный экран до загрузки; TeaVM ставит их в каждый `catch` по типу и в проверяемое приведение, настройки нет | `BrOnCastLowering` после сборки заменяет их на `ref.test`/`ref.cast`/`if`/`br`; ошибку запуска видно на экране (`startup-diag.js`, `?diag=1`) |
| ввод текста | у gdx-teavm пустой `setOnscreenKeyboardVisible` — на телефоне клавиатура не открывалась; во фрейме itch.io клавиши уходили странице | `WebTextInput`: скрытое поле браузера в фокусе, пока в сцене фокус на текстовом поле; знаки — через `beforeinput` |
| исключение в кадре | gdx-teavm ловит его сам (`WebApplication.onError`) и останавливает игру — мимо `CrashHandler` | `onError` лаунчера → `CrashHandler.reportStoppedGame` (отправка сразу), проверка `?selftest=crash` |
| недостижимый код в wasm | Safari разбирает его упрощённо и у `call_ref` не пропускает номер типа — разбор съезжает («can't get inline type for If in unreachable context») | тот же `BrOnCastLowering` вырезает код после `unreachable`/`br`/`return`/`throw` до конца блока |
| `FrameBuffer` с глубиной и трафаретом | WebGL2 не принимает их раздельно, а запасной совмещённый вариант libGDX ищет расширение `GL_OES_packed_depth_stencil` (в WebGL2 это ядро) — Nostalgic ронял игру | в вебе `WorldRenderer.createSceneFbo` строит совмещённый DEPTH24_STENCIL8 |
| `Locale.getDisplayName`, язык по умолчанию | в TeaVM нет названий языков («Ru / Es / Id»), а язык по умолчанию всегда «en» | самоназвания строками в `GameLanguages` (с 04.12, вместо прежней `languageName`); лаунчер ставит язык браузера |
| `glBufferData` / `glBufferSubData` | gdx-teavm заливает всю ёмкость буфера, а не данные: каждый сброс пачки SpriteBatch — 80 КБ (4000 раз в секунду в меню), а `bufferSubData` длиннее буфера WebGL отвергает целиком | `WebGL20Emu`: `bufferData` — элементы `[0, limit)`, `bufferSubData` — `size` байт; заливка буферов в профиле меню 2.9% → 0.34% |
| плотность экрана, `viewport` | gdx-teavm считает плотность 0.6 × DPR, а страница без `<meta viewport>` на телефоне шириной ~980 CSS-пикселей — интерфейс в разы мельче приложения | `WebGraphicsEmu.getDensity` = пикселей холста на CSS-пиксель; `TeaVMBuilder` дописывает viewport и `touch-action: none` |
| позиция `ByteBuffer`/`IntBuffer` в `glBufferSubData`/`glTexSubImage2D` | `TypedArrays` gdx-teavm в wasm берёт буфер с нуля, позицию не видит: хвост заливки брал чужие данные — полигоны микроскопа тянулись через весь экран | `GlTail` (`:render`) копирует хвост в отдельный буфер с нуля |

Новая функция `StrictMath`/`Math` в симуляции — добавить её в `FdLibm`, `StrictMathEmu`/`MathEmu` и в
`FdLibmTest`. Новый код симуляции не должен брать `java.util.Random` (только `PortableRandom` или
генераторы libGDX/Kotlin с сидом) и `Locale.forLanguageTag`. В `String.format` кода, который идёт в
браузер, — только `% b c d f h o s x`. Заливка в GL с ненулевой позиции буфера — через `GlTail`.

**JavaScript-сборка (`-Pjs`)** не побитова: float там — double JS, а `Math.max(double, double)` в TeaVM
для JS ещё и округляет ответ до float. Годится только для отладки (source maps).
