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
 if 'up' in a and any('tms-rollback' in x for x in a): open(os.environ['FAKE_MODE'],'w').write('old')
 elif 'up' in a and 'backend' in a: open(os.environ['FAKE_MODE'],'w').write('new')
 if 'config' in a and '--format' in a:
  print(json.dumps({'services':{s:{'ports':[{'published':p}]} for s,p in [('mysql',23306),('backend',6365),('frontend',6366)]}})); raise SystemExit
 record(a[1:]); raise SystemExit(1 if os.getenv('FAIL_PULL') and 'pull' in a else 0)
if a[:2]==['info','--format']: print('amd64')
elif a and a[0]=='inspect':
 c=a[-1]; f=a[2] if len(a)>2 else ''
 if 'Health' in f: print('healthy')
 elif '.Id' in f: print({'gost-mysql':'db-id','springboot-backend':'be-id','vite-frontend':'fe-id'}.get(c,'id'))
 elif '.Config.Image' in f: print({'springboot-backend':'old/backend:1','vite-frontend':'old/frontend:1'}.get(c,'image'))
 else: print('running')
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


if __name__ == "__main__":
    unittest.main()
