#!/usr/bin/env python3
"""Command-double tests for updater fail-closed and paired rollback behavior."""
import json
import os
import pathlib
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent
SCRIPT = ROOT / "tools/safe-panel-update.sh"


class SafePanelUpdateTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self.tmp.name)
        self.bin = self.root / "bin"
        self.bin.mkdir()
        self.state = self.root / "state"
        self.state.mkdir()
        self.log = self.root / "commands.jsonl"
        (self.root / "compose.yml").write_text("services: {}\n")
        (self.root / ".env").write_text("\n")
        images = {}
        for name, repo, letter in (("backend", "springboot-backend", "b"), ("frontend", "vite-frontend", "c")):
            digest = "sha256:" + letter * 64
            repository = f"ghcr.io/cat-s-n/{repo}"
            images[name] = {"repository": repository, "digest": digest, "reference": repository + "@" + digest}
        self.manifest = {"schemaVersion": 1, "sourceCommit": "a" * 40,
                         "platforms": ["linux/amd64", "linux/arm64"], "images": images}
        (self.root / "manifest.json").write_text(json.dumps(self.manifest))
        self.executable("docker", r'''#!/usr/bin/env python3
import json,os,sys
a=sys.argv[1:]
log=os.environ['FAKE_LOG']
def record(x):
 with open(log,'a') as f: f.write(json.dumps(x)+'\n')
if a and a[0]=='compose':
 if 'up' in a and any('.tms-rollback-' in x for x in a): open(os.environ['FAKE_MODE'],'w').write('old')
 elif 'up' in a and 'backend' in a: open(os.environ['FAKE_MODE'],'w').write('new')
 if 'config' in a and '--format' in a:
  print(json.dumps({'services':{s:{'ports':[{'published':p}]} for s,p in [('mysql',23306),('backend',6365),('frontend',6366)]}})); raise SystemExit
 record(a[1:]); raise SystemExit(1 if os.getenv('FAIL_PULL') and 'pull' in a else 0)
if a[:2]==['info','--format']: print(os.getenv('FAKE_ARCH','amd64'))
elif a and a[0]=='image' and a[1]=='tag': raise SystemExit
if a and a[0]=='image' and a[1]=='inspect':
 print('sha256:old'+('b'*61 if 'backend' in a[-1] or a[-1].startswith('old/backend') else 'f'*61)); raise SystemExit
if a and a[0]=='inspect':
 c=a[-1]; f=a[2] if len(a)>2 else ''
 if 'Health' in f: print('healthy')
 elif '.Id' in f: print({'gost-mysql':'db-id','springboot-backend':'be-id','vite-frontend':'fe-id'}.get(c,'id'))
 elif '.Image' in f: print('sha256:old'+('b'*61 if c=='springboot-backend' else 'f'*61))
 elif '.Config.Image' in f: print({'springboot-backend':'old/backend:1','vite-frontend':'old/frontend:1'}.get(c,'image'))
 else: print(('running' if os.path.exists(os.environ['FAKE_MODE']) and open(os.environ['FAKE_MODE']).read()=='old' else os.getenv('BACKEND_STATE','running')) if c=='springboot-backend' else os.getenv('FRONTEND_STATE','running') if c=='vite-frontend' else 'running')
elif a and a[0]=='exec':
 if 'printenv' in a: print({'DB_NAME':'testdb','DB_USER':'testuser','DB_PASSWORD':'testpass'}.get(a[-1],''))
 else: print('1')
else: record(a)
''')
        self.executable("curl", r'''#!/usr/bin/env python3
import os,sys
a=sys.argv[1:]
if '-o' in a:
 p=a[a.index('-o')+1]
 open(p,'w').write('{}' if os.getenv('INVALID_MANIFEST') else open(os.environ['FAKE_MANIFEST']).read())
elif '127.0.0.1:6365' in ' '.join(a):
 if os.getenv('FAIL_NEW_HTTP') and open(os.environ['FAKE_MODE']).read()=='new': print('unavailable'); raise SystemExit(22)
 if os.getenv('FAIL_HTTP_ALWAYS') and os.getenv('FAKE_MODE') and open(os.environ['FAKE_MODE']).read()=='new': raise SystemExit(22)
 print('test')
elif '127.0.0.1:6366' in ' '.join(a): print('<html>')
''')
        self.executable("flock", "#!/bin/sh\nexit 0\n")
        self.env = os.environ | {
            "PATH": str(self.bin) + ":" + os.environ["PATH"], "FAKE_LOG": str(self.log),
            "FAKE_MODE": str(self.root / "mode"), "FAKE_MANIFEST": str(self.root / "manifest.json"),
            "TMS_COMPOSE_FILE": str(self.root / "compose.yml"), "TMS_ENV_FILE": str(self.root / ".env"),
            "TMS_UPDATE_STATE_DIR": str(self.state), "TMS_UPDATE_LOCK": str(self.root / "lock"),
            "TMS_MANIFEST_URL": "fixture", "DOCKER_COMPOSE_COMMAND": "docker compose", "TMS_UPDATE_TIMEOUT": "1",
        }

    def executable(self, name, content):
        path = self.bin / name
        path.write_text(content)
        path.chmod(0o755)

    def tearDown(self):
        self.tmp.cleanup()

    def test_existing_management_dispatches_remain_present(self):
        script = (ROOT / "panel_install.sh").read_text()
        for dispatch in (
            "install)   install_panel; delete_self ;;",
            "update)    if update_panel; then delete_self; else exit $?; fi ;;",
            "uninstall) uninstall_panel; delete_self ;;",
            "purge)     purge_panel; delete_self ;;",
            "export)    export_migration_sql; delete_self ;;",
            'restore)   restore_migration_sql "$2" "$3" ;;',
            "status)    show_status ;;",
            'domain)    setup_domain "$2" ;;',
            "menu)      menu_loop ;;",
            "2) if update_panel; then break; else echo \"❌ 更新失败；旧服务已保留或已尝试恢复\"; return 1; fi ;;",
        ):
            with self.subTest(dispatch=dispatch):
                self.assertIn(dispatch, script)

    def test_menu_update_preserves_menu_directory_for_compose_project(self):
        script = (ROOT / "panel_install.sh").read_text()
        menu = script[script.index('menu_loop() {'):]
        self.assertIn('2) if update_panel; then break;', menu)

    def run_update(self, extra=None):
        return subprocess.run(["bash", str(SCRIPT)], cwd=self.root, env=self.env | (extra or {}),
                              text=True, capture_output=True, timeout=8)

    def calls(self):
        return [json.loads(line) for line in self.log.read_text().splitlines()] if self.log.exists() else []

    def test_invalid_manifest_and_pull_failure_do_not_switch(self):
        result = self.run_update({"INVALID_MANIFEST": "1"})
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(any("up" in call for call in self.calls()))
        self.log.write_text("")
        result = self.run_update({"FAIL_PULL": "1"})
        self.assertNotEqual(result.returncode, 0)
        self.assertFalse(any("up" in call for call in self.calls()))

    def test_pull_failure_does_not_create_or_change_rollback_state(self):
        state = self.state / "rollback.env"
        state.write_text("previous-state\n")
        result = self.run_update({"FAIL_PULL": "1"})
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(state.read_text(), "previous-state\n")
        self.assertFalse(any("up" in call for call in self.calls()))

    def test_backend_readiness_failure_rolls_back_both_apps_and_fails(self):
        result = self.run_update({"FAIL_NEW_HTTP": "1"})
        self.assertNotEqual(result.returncode, 0, result.stderr)
        ups = [call for call in self.calls() if "up" in call]
        self.assertEqual(len(ups), 2, ups)
        self.assertIn("backend", ups[0])
        self.assertIn("backend", ups[1])
        self.assertIn("frontend", ups[1])
        self.assertIn("restoring recorded app images", result.stderr)

    def test_success_switches_backend_then_frontend(self):
        result = self.run_update()
        self.assertEqual(result.returncode, 0, result.stderr)
        ups = [call for call in self.calls() if "up" in call]
        self.assertEqual([call[-1] for call in ups], ["backend", "frontend"])

    def test_engine_architecture_aliases_are_accepted(self):
        for architecture in ("x86_64", "aarch64", "armv8"):
            with self.subTest(architecture=architecture):
                result = self.run_update({"FAKE_ARCH": architecture})
                self.assertEqual(result.returncode, 0, result.stderr)

    def test_existing_compose_and_volume_definition_are_not_rewritten(self):
        compose = self.root / "compose.yml"
        original = "services:\n  mysql:\n    volumes: [panel-db:/var/lib/mysql]\n  backend: {}\n  frontend: {}\nvolumes:\n  panel-db: {}\n"
        compose.write_text(original)
        result = self.run_update()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(compose.read_text(), original)

    def test_interrupted_update_restores_recorded_pair_before_new_pull(self):
        state = self.state / "rollback.env"
        state.write_text("source_commit=" + "d" * 40 + "\nbackend_image=sha256:old" + "b" * 61 + "\n"
                         "frontend_image=sha256:old" + "f" * 61 + "\n"
                         "backend_tag=local/cat-tunnel-panel-backend:rollback-test\n"
                         "frontend_tag=local/cat-tunnel-panel-frontend:rollback-test\n"
                         "database_container_id=db-id\n")
        result = self.run_update({"BACKEND_STATE": "exited"})
        self.assertEqual(result.returncode, 0, result.stderr)
        commands = self.calls()
        restore = next(i for i, call in enumerate(commands)
                       if "up" in call and any(".tms-rollback-" in arg for arg in call))
        self.assertEqual(len([call for call in commands if "up" in call]), 1)
        self.assertIn("Previous app images restored", result.stdout)
        self.assertFalse(state.exists())

    def test_real_command_and_menu_dispatch_reach_installed_helper(self):
        install = self.root / "install"
        (install / "tools").mkdir(parents=True)
        (install / "panel_install.sh").write_bytes((ROOT / "panel_install.sh").read_bytes())
        helper = install / "tools/safe-panel-update.sh"
        helper.write_text("#!/bin/sh\necho helper-reached\n")
        helper.chmod(0o755)
        fake_docker = self.bin / "docker"
        real_docker = fake_docker.read_text()
        fake_docker.write_text("#!/bin/sh\nif [ \"$1 $2 $3\" = 'compose version ' ]; then exit 0; fi\n" +
                               "if [ \"$1\" = info ]; then echo amd64; exit 0; fi\n" +
                               "exit 0\n")
        direct = subprocess.run(["bash", str(install / "panel_install.sh"), "update"],
                                cwd=self.root, env=self.env | {"TMS_SOURCE_COMMIT": "e" * 40},
                                text=True, capture_output=True, timeout=5)
        self.assertEqual(direct.returncode, 0, direct.stderr)
        self.assertIn("helper-reached", direct.stdout)
        menu_install = self.root / "menu-install"
        (menu_install / "tools").mkdir(parents=True)
        (menu_install / "panel_install.sh").write_bytes((ROOT / "panel_install.sh").read_bytes())
        menu_helper = menu_install / "tools/safe-panel-update.sh"
        menu_helper.write_text("#!/bin/sh\necho helper-reached\n")
        menu_helper.chmod(0o755)
        menu = subprocess.run(["bash", str(menu_install / "panel_install.sh"), "menu"], input="2\n",
                              cwd=self.root, env=self.env | {"UPDATE_MENU_TEST": "1", "TMS_SOURCE_COMMIT": "e" * 40},
                              text=True, capture_output=True, timeout=5)
        self.assertEqual(menu.returncode, 0, menu.stderr)
        self.assertIn("helper-reached", menu.stdout)

    def test_command_and_menu_propagate_helper_failure(self):
        for entry in ("update", "menu"):
            with self.subTest(entry=entry):
                install = self.root / ("install-" + entry)
                (install / "tools").mkdir(parents=True)
                (install / "panel_install.sh").write_bytes((ROOT / "panel_install.sh").read_bytes())
                helper = install / "tools/safe-panel-update.sh"
                helper.write_text("#!/bin/sh\necho helper-failed >&2\nexit 42\n")
                helper.chmod(0o755)
                args = ["bash", str(install / "panel_install.sh"), entry]
                kwargs = {}
                if entry == "menu":
                    kwargs["input"] = "2\n"
                result = subprocess.run(args, cwd=self.root,
                                        env=self.env | {"UPDATE_MENU_TEST": "1", "TMS_SOURCE_COMMIT": "e" * 40},
                                        text=True, capture_output=True, timeout=5, **kwargs)
                self.assertNotEqual(result.returncode, 0, result.stdout)
                self.assertIn("helper-failed", result.stderr)


if __name__ == "__main__":
    unittest.main()
