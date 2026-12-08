#!/usr/bin/env python3
"""
Выкладка веб-версии Genomeia на сервер отчётов: https://199.189.252.141/play/

Только стандартная библиотека Python 3 и системные ssh/scp (OpenSSH есть в Windows 10+).
Пароль сервера скрипт не читает и не хранит: его спрашивают ssh и scp, вводит человек.
Запросов пароля два: загрузка архива и установка.

Что делается на сервере (остальное там не трогается):
  1. Файлы игры — в новый каталог /var/www/genomeia-web/releases/<время>/play/, затем ссылка
     /var/www/genomeia-web/current переключается на него (старая версия работает до
     переключения). Хранятся три последние версии — откат: перевести ссылку current.
  2. В файл сайта, который nginx действительно загрузил (ищется по nginx -T: server_name
     199.189.252.141, listen 443, /upload; обычно /etc/nginx/sites-available/genomeia, но в
     sites-enabled может лежать копия), добавляется то, чего там ещё нет: location /play/
     (перед «location / { return 404; }» сервера на 443) и заголовок Access-Control-Allow-Origin
     у /upload — чтобы отчёт о баге уходил и из игры на itch.io (из /play/ на этом сервере он
     уходит и так: тот же адрес). Перед правкой — копия в /root/genomeia-nginx-backups/; если nginx -t не
     проходит, копия возвращается и nginx не перезагружается. Сервис отчётов (Gunicorn),
     сертификаты и пароли не трогаются.
  3. Проверка: /play/ отвечает 200, app.wasm отдаётся как application/wasm, /api/status — 200,
     у /upload есть заголовок CORS.

Запуск из корня проекта (сначала собрать релиз БЕЗ -Pnames):
  gradlew :teavm:buildRelease
  python server/web/deploy_web.py            # выложить
  python server/web/deploy_web.py --dry-run  # только собрать архив и показать, что будет сделано
"""
import argparse
import os
import subprocess
import sys
import tarfile
import tempfile
import time

HOST = "199.189.252.141"
USER = "root"
WEB_ROOT = "/var/www/genomeia-web"
SITE = "/etc/nginx/sites-available/genomeia"
MARKER = "# genomeia-web: веб-версия игры (server/web/deploy_web.py)"

# Блок для сервера на 443. Файлы лежат в <current>/play/, поэтому root, а не alias: так
# вложенная location для .wasm наследует путь. types внутри вложенной location касается только
# .wasm (без application/wasm браузер не скомпилирует модуль потоково). add_header в location
# отменяет унаследованные с уровня server, поэтому nosniff повторён.
NGINX_BLOCK = f"""    {MARKER}
    location = /play {{ return 301 /play/; }}
    location ^~ /play/ {{
        root {WEB_ROOT}/current;
        index index.html;
        gzip on;
        gzip_types application/wasm application/javascript text/css application/json text/plain;
        add_header Cache-Control "no-cache" always;
        add_header X-Content-Type-Options nosniff always;
        location ~* \\.wasm$ {{
            types {{ application/wasm wasm; }}
            add_header Cache-Control "no-cache" always;
            add_header X-Content-Type-Options nosniff always;
        }}
    }}
"""


# Отчёт о баге из браузера с другого сайта (itch.io): без этого заголовка браузер не отдаёт игре
# ответ /upload, и отправка считается неудачной. С /play/ на этом же сервере он не нужен (тот же
# адрес), но игра выкладывается и на itch.io. add_header в location отменяет унаследованные с
# уровня server, поэтому nosniff повторён. Текст — как в server/bug-reports/nginx.conf.
UPLOAD_CORS = """        # Веб-версия (itch.io и свой хостинг) шлёт отчёт из браузера: без этого заголовка браузер
        # не отдаёт игре ответ сервера, и отправка выглядит неудачной. Запрос «простой»
        # (multipart/form-data без своих заголовков), поэтому OPTIONS не нужен. add_header здесь
        # отменяет унаследованные с уровня server — X-Content-Type-Options повторён.
        add_header Access-Control-Allow-Origin "*" always;
        add_header X-Content-Type-Options nosniff always;
"""


def patch_conf(text: str) -> str:
    """Конфиг nginx с блоком игры и заголовком CORS у /upload. Что уже есть — не повторяется
    (повторный запуск ничего не меняет). Не нашлось места вставки — ValueError: конфиг не тот,
    что ждём, и лучше ничего не трогать."""
    if MARKER not in text:
        anchor = "location / { return 404; }"
        pos = text.rfind(anchor)
        if pos < 0:
            raise ValueError("в конфиге nginx нет строки '" + anchor + "' — правка не сделана")
        line_start = text.rfind("\n", 0, pos) + 1
        text = text[:line_start] + NGINX_BLOCK + text[line_start:]
    upload = text.find("location = /upload {")
    if upload < 0:
        raise ValueError("в конфиге nginx нет 'location = /upload {' — правка не сделана")
    upload_end = text.find("}", upload)
    if "Access-Control-Allow-Origin" not in text[upload:upload_end]:
        line_end = text.find("\n", upload) + 1
        text = text[:line_end] + UPLOAD_CORS + text[line_end:]
    return text


REMOTE_SCRIPT = r"""
set -euo pipefail
trap 'echo "ОШИБКА: строка $LINENO скрипта установки" >&2' ERR
TS="__TS__"
TAR="/tmp/genomeia-web-$TS.tar.gz"
WEB="__WEB__"
REL="$WEB/releases/$TS"
BACKUPS="/root/genomeia-nginx-backups"

# Какой файл nginx на самом деле читает для сайта: по nginx -T (загруженная конфигурация), а не
# по пути из README — в sites-enabled может лежать копия, а не ссылка на sites-available.
SITE=$(nginx -T 2>/dev/null | python3 -c '
import sys
cur, files = None, {}
for line in sys.stdin:
    if line.startswith("# configuration file ") and line.rstrip().endswith(":"):
        cur = line[len("# configuration file "):].rstrip()[:-1]
        files[cur] = ""
    elif cur:
        files[cur] += line
hits = [p for p, t in files.items() if "server_name __HOST__" in t and "listen 443" in t and "location = /upload" in t]
print(hits[0] if len(hits) == 1 else "")
')
if [ -z "$SITE" ]; then
  echo "Не найден единственный файл nginx с сайтом __HOST__ (listen 443 и /upload) — ничего не меняю" >&2
  ls -la /etc/nginx/sites-enabled/ >&2 || true
  exit 1
fi
SITE=$(readlink -f "$SITE")
echo "== конфиг сайта, который читает nginx: $SITE"

echo "== файлы игры -> $REL"
mkdir -p "$REL"
tar -xzf "$TAR" -C "$REL"
test -f "$REL/play/index.html" && test -f "$REL/play/app.wasm"
chmod -R a+rX "$WEB"
ln -sfn "releases/$TS" "$WEB/current.new"
mv -Tf "$WEB/current.new" "$WEB/current"
rm -f "$TAR"
# Оставить три последние версии.
ls -1dt "$WEB"/releases/*/ | tail -n +4 | xargs -r rm -rf

echo "== nginx: $SITE"
# Копия — вне каталогов nginx: копия в sites-enabled стала бы вторым сайтом.
mkdir -p "$BACKUPS"
BAK="$BACKUPS/$(basename "$SITE").bak-$TS"
cp -p "$SITE" "$BAK"
python3 - "$SITE" > "/tmp/genomeia-web-$TS.patch" <<'PY'
import sys
MARKER = __MARKER_REPR__
NGINX_BLOCK = __BLOCK_REPR__
UPLOAD_CORS = __CORS_REPR__
__PATCH_FN__
path = sys.argv[1]
with open(path, encoding="utf-8") as f:
    text = f.read()
patched = patch_conf(text)
if patched != text:
    with open(path, "w", encoding="utf-8") as f:
        f.write(patched)
print("changed" if patched != text else "unchanged")
PY
if [ "$(cat /tmp/genomeia-web-$TS.patch)" = "unchanged" ]; then
  rm -f "$BAK" "/tmp/genomeia-web-$TS.patch"
  echo "конфиг уже содержит игру и CORS у /upload — не меняется"
else
  rm -f "/tmp/genomeia-web-$TS.patch"
  if nginx -t; then
    systemctl reload nginx
    sleep 1
    echo "nginx перезагружен, копия прежнего конфига: $BAK"
  else
    cp -p "$BAK" "$SITE"
    echo "nginx -t не прошёл: прежний конфиг возвращён, nginx не перезагружался" >&2
    exit 1
  fi
fi

echo "== проверка"
code=$(curl -sk -o /dev/null -w '%{http_code}' --resolve "__HOST__:443:127.0.0.1" "https://__HOST__/play/")
ctype=$(curl -sk -o /dev/null -w '%{content_type}' --resolve "__HOST__:443:127.0.0.1" "https://__HOST__/play/app.wasm")
status=$(curl -sk -o /dev/null -w '%{http_code}' --resolve "__HOST__:443:127.0.0.1" "https://__HOST__/api/status")
# Пустой POST на /upload: сервис ответит 400, но заголовок CORS должен быть (always).
cors=$(curl -sk -D - -o /dev/null -X POST --resolve "__HOST__:443:127.0.0.1" "https://__HOST__/upload" | grep -ci '^access-control-allow-origin: \*' || true)
echo "/play/ -> $code; app.wasm -> $ctype; /api/status (отчёты) -> $status; CORS у /upload -> $cors"
test "$code" = "200" && test "$ctype" = "application/wasm" && test "$status" = "200" && test "$cors" = "1"
echo "ГОТОВО: https://__HOST__/play/"
"""


def remote_script(ts: str) -> str:
    import inspect
    fn = inspect.getsource(patch_conf)
    return (REMOTE_SCRIPT
            .replace("__PATCH_FN__", fn)
            .replace("__MARKER_REPR__", repr(MARKER))
            .replace("__BLOCK_REPR__", repr(NGINX_BLOCK))
            .replace("__CORS_REPR__", repr(UPLOAD_CORS))
            .replace("__TS__", ts)
            .replace("__WEB__", WEB_ROOT)
            .replace("__SITE__", SITE)
            .replace("__HOST__", HOST))


def make_archive(webapp: str, out: str) -> int:
    """webapp/* -> play/* в tar.gz. Не кладутся: WEB-INF (служебный файл Jetty), replays (.bug для
    проверок) и src, .wasm.map/.js.map, .teadbg — исходники и отладка от сборки buildDebug, которые
    buildRelease не удаляет. Просто «.map» отсекать нельзя: это и карта мира игры —
    assets/menu/scene.map (фон меню); без неё на itch.io 07.12 был чёрный экран."""
    count = 0
    with tarfile.open(out, "w:gz") as tar:
        for root, dirs, files in os.walk(webapp):
            dirs[:] = [d for d in dirs if not (root == webapp and d in ("WEB-INF", "replays", "src"))]
            for name in files:
                full = os.path.join(root, name)
                rel = os.path.relpath(full, webapp).replace(os.sep, "/")
                if name.endswith((".teadbg", ".wasm.map", ".js.map")):
                    continue
                tar.add(full, arcname="play/" + rel)
                count += 1
    return count


def main() -> int:
    ap = argparse.ArgumentParser(description="Выкладка веб-версии Genomeia на сервер")
    ap.add_argument("--webapp", default=os.path.join("teavm", "build", "dist", "webapp"))
    ap.add_argument("--dry-run", action="store_true", help="собрать архив и показать скрипт сервера, без ssh")
    args = ap.parse_args()

    wasm = os.path.join(args.webapp, "app.wasm")
    if not (os.path.isfile(os.path.join(args.webapp, "index.html")) and os.path.isfile(wasm)):
        print("Нет сборки в", args.webapp, "— сначала: gradlew :teavm:buildRelease", file=sys.stderr)
        return 1
    size_mb = os.path.getsize(wasm) / 1048576
    if size_mb > 8:
        print(f"app.wasm {size_mb:.1f} МБ — похоже на отладочную сборку или сборку с -Pnames.\n"
              "Игрокам: gradlew :teavm:buildRelease (без -Pnames).", file=sys.stderr)
        return 1

    ts = time.strftime("%Y%m%d-%H%M%S")
    archive = os.path.join(tempfile.gettempdir(), f"genomeia-web-{ts}.tar.gz")
    n = make_archive(args.webapp, archive)
    print(f"Архив: {archive} ({n} файлов, {os.path.getsize(archive) / 1048576:.1f} МБ, app.wasm {size_mb:.1f} МБ)")
    script = remote_script(ts)

    if args.dry_run:
        print("--- скрипт для сервера ---")
        print(script)
        return 0

    target = f"{USER}@{HOST}"
    print(f"\n1/2 Загрузка архива на {HOST} (ssh спросит пароль)")
    subprocess.run(["scp", archive, f"{target}:/tmp/genomeia-web-{ts}.tar.gz"], check=True)
    print(f"\n2/2 Установка на {HOST} (ssh спросит пароль ещё раз)")
    result = subprocess.run(["ssh", target, "bash -s"], input=script.encode("utf-8"))
    os.remove(archive)
    if result.returncode != 0:
        print("\nУстановка не завершилась — см. вывод выше. Работавшая версия сайта не тронута,"
              " если ошибка случилась до строки «== nginx».", file=sys.stderr)
        return result.returncode
    print(f"\nИгра: https://{HOST}/play/")
    return 0


if __name__ == "__main__":
    sys.exit(main())
