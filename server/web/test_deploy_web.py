"""Проверки выкладки веба без сети: python -m unittest server/web/test_deploy_web.py (из корня)."""
import os
import re
import subprocess
import sys
import tarfile
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(__file__))
import deploy_web  # noqa: E402

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
REPO_CONF = os.path.join(ROOT, "server", "bug-reports", "nginx.conf")


def repo_conf():
    with open(REPO_CONF, encoding="utf-8") as f:
        return f.read()


def server_conf():
    """Конфиг, который сейчас на сервере: как в проекте, но без игры и без CORS у /upload."""
    return repo_conf().replace(deploy_web.NGINX_BLOCK, "").replace(deploy_web.UPLOAD_CORS, "")


class PatchConfTest(unittest.TestCase):
    def test_repo_conf_contains_both_patches(self):
        conf = repo_conf()
        self.assertIn(deploy_web.NGINX_BLOCK, conf, "блок игры в nginx.conf проекта разошёлся со скриптом")
        self.assertIn(deploy_web.UPLOAD_CORS, conf, "CORS у /upload в nginx.conf проекта разошёлся со скриптом")

    def test_server_conf_becomes_repo_conf(self):
        self.assertEqual(repo_conf(), deploy_web.patch_conf(server_conf()))

    def test_each_patch_alone(self):
        no_game = repo_conf().replace(deploy_web.NGINX_BLOCK, "")
        self.assertEqual(repo_conf(), deploy_web.patch_conf(no_game))
        no_cors = repo_conf().replace(deploy_web.UPLOAD_CORS, "")
        self.assertEqual(repo_conf(), deploy_web.patch_conf(no_cors))

    def test_idempotent(self):
        self.assertEqual(repo_conf(), deploy_web.patch_conf(repo_conf()))

    def test_game_in_https_server_before_404_and_reports_kept(self):
        conf = deploy_web.patch_conf(server_conf())
        self.assertLess(conf.index("listen 443"), conf.index(deploy_web.MARKER))
        self.assertLess(conf.index(deploy_web.MARKER), conf.rindex("location / { return 404; }"))
        upload = conf.index("location = /upload {")
        self.assertIn("Access-Control-Allow-Origin", conf[upload:conf.index("}", upload)])
        for loc in ("location = /upload", "location = /reports", "location ^~ /reports/",
                    "location = /api/status", "auth_basic_user_file /etc/nginx/genomeia.htpasswd"):
            self.assertIn(loc, conf)
        # Кроме двух вставок — ни одного изменённого символа.
        self.assertEqual(server_conf(), conf.replace(deploy_web.NGINX_BLOCK, "").replace(deploy_web.UPLOAD_CORS, ""))

    def test_unknown_conf_untouched(self):
        with self.assertRaises(ValueError):
            deploy_web.patch_conf("server { listen 443; }")


class RemoteScriptTest(unittest.TestCase):
    def test_embedded_python_patches_file(self):
        script = deploy_web.remote_script("20990101-000000")
        py = re.search(r"<<'PY'\n(.*?)\nPY\n", script, re.S).group(1)
        with tempfile.TemporaryDirectory() as d:
            path = os.path.join(d, "genomeia")
            with open(path, "w", encoding="utf-8", newline="\n") as f:
                f.write(server_conf())
            out = subprocess.run([sys.executable, "-c", py, path], check=True, capture_output=True, text=True)
            self.assertEqual("changed", out.stdout.strip())
            with open(path, encoding="utf-8") as f:
                self.assertEqual(repo_conf(), f.read())
            out = subprocess.run([sys.executable, "-c", py, path], check=True, capture_output=True, text=True)
            self.assertEqual("unchanged", out.stdout.strip())

    def test_finds_loaded_site_file(self):
        script = deploy_web.remote_script("20990101-000000")
        finder = re.search(r"python3 -c '\n(.*?)\n'\)", script, re.S).group(1)
        site = repo_conf()
        dump = ("# configuration file /etc/nginx/nginx.conf:\nhttp { include /etc/nginx/sites-enabled/*; }\n\n"
                "# configuration file /etc/nginx/mime.types:\ntypes { text/html html; }\n\n"
                "# configuration file /etc/nginx/sites-enabled/genomeia:\n" + site + "\n"
                "# configuration file /etc/nginx/sites-enabled/default:\nserver { listen 80 default_server; }\n")
        out = subprocess.run([sys.executable, "-c", finder], input=dump, check=True, capture_output=True, text=True)
        self.assertEqual("/etc/nginx/sites-enabled/genomeia", out.stdout.strip())
        # Два подходящих файла — неоднозначно, ничего не выбирается.
        twice = dump + "# configuration file /etc/nginx/sites-enabled/genomeia.copy:\n" + site
        out = subprocess.run([sys.executable, "-c", finder], input=twice, check=True, capture_output=True, text=True)
        self.assertEqual("", out.stdout.strip())

    def test_no_placeholders_left(self):
        self.assertIsNone(re.search(r"__[A-Z_]+__", deploy_web.remote_script("20990101-000000")))


class ArchiveTest(unittest.TestCase):
    def test_layout(self):
        with tempfile.TemporaryDirectory() as d:
            web = os.path.join(d, "webapp")
            for rel in ("index.html", "app.wasm", "assets/a.txt", "WEB-INF/web.xml", "replays/x.bug", "app.wasm.teadbg",
                        "app.wasm.map", "src/emu/X.java", "assets/menu/scene.map"):
                p = os.path.join(web, rel)
                os.makedirs(os.path.dirname(p), exist_ok=True)
                open(p, "w").close()
            out = os.path.join(d, "a.tar.gz")
            deploy_web.make_archive(web, out)
            with tarfile.open(out) as t:
                names = sorted(t.getnames())
            # Карта мира игры (фон меню) — не карта исходников: без неё меню в браузере падало.
            self.assertEqual(["play/app.wasm", "play/assets/a.txt", "play/assets/menu/scene.map", "play/index.html"], names)


if __name__ == "__main__":
    unittest.main()
