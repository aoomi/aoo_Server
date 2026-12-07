"""Isolated deployment planning, staging and rollback tests; no real services."""
import importlib.util
import os
from pathlib import Path
import tempfile
import subprocess
import unittest
from unittest.mock import patch
import zipfile


class DeploymentTests(unittest.TestCase):
    def setUp(self):
        spec = importlib.util.spec_from_file_location('deploy', os.environ.get('DEPLOY_SCRIPT', str(Path(__file__).resolve().parents[1] / 'update-server.py')))
        self.m = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(self.m)
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.m.ROOT = Path(self.temp.name)
        self.m.SOURCE = self.m.ROOT / 'source'
        self.m.CURRENT = self.m.ROOT / 'current'
        self.old = self.m.ROOT / 'releases/old'
        self.old.mkdir(parents=True)
        self.m.CURRENT.symlink_to(self.old)
        self.jar(self.old / 'app/app.jar', 'bootstrap', provider=True)
        for name in ['game-hall', 'game-gateway', 'mysql-connector-j', 'game-common', 'game-category-poker']:
            self.jar(self.old / ('app/lib/' + name + '-1.jar'), name)
        self.new = self.m.ROOT / 'releases/new'

    def jar(self, path, value, provider=False):
        path.parent.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(path, 'w') as archive:
            archive.writestr('example.class', value)
            if provider:
                archive.writestr('META-INF/services/com.aoo.bcg.gateway.GatewayRuntimeProvider', 'example.Provider\n')

    def bootstrap(self, shared='game-common', main='bootstrap'):
        target = self.m.SOURCE / 'server/Bootstrap/target'
        self.jar(target / 'game-bootstrap-1.jar', main, provider=True)
        for name in ['game-hall', 'game-gateway', 'mysql-connector-j', 'game-common', 'game-category-poker']:
            value = shared if name == 'game-common' else ('new-game' if name == 'game-category-poker' else name)
            self.jar(target / ('runtime/lib/' + name + '-1.jar'), value)

    def test_service_plans(self):
        self.assertEqual(self.m.service_plan('hall'), ['hall'])
        self.assertEqual(self.m.service_plan('gateway'), ['gateway'])
        self.assertEqual(self.m.service_plan('all'), ['version', 'account', 'hall', 'social', 'media', 'gateway'])

    def test_hall_stages_only_hall(self):
        self.jar(self.m.SOURCE / 'server/Hall/target/game-hall-1.jar', 'fixed-hall')
        self.m.check_dependencies = lambda: None
        self.m.stage_runtime('hall', self.old, self.new)
        self.assertEqual(self.m.jar_content(self.old / 'app/app.jar'), self.m.jar_content(self.new / 'app/app.jar'))
        self.assertNotEqual(self.m.jar_content(self.old / 'app/lib/game-hall-1.jar'), self.m.jar_content(self.new / 'app/lib/game-hall-1.jar'))

    def test_gateway_updates_game_but_preserves_hall(self):
        self.bootstrap()
        self.m.stage_runtime('gateway', self.old, self.new)
        self.assertEqual(self.m.jar_content(self.old / 'app/lib/game-hall-1.jar'), self.m.jar_content(self.new / 'app/lib/game-hall-1.jar'))
        self.assertNotEqual(self.m.jar_content(self.old / 'app/lib/game-category-poker-1.jar'), self.m.jar_content(self.new / 'app/lib/game-category-poker-1.jar'))

    def test_gateway_rejects_shared_dependency_change(self):
        self.bootstrap(shared='changed')
        with self.assertRaisesRegex(RuntimeError, '--target all'):
            self.m.stage_runtime('gateway', self.old, self.new)
        self.assertFalse(self.new.exists())

    def test_gateway_rejects_bootstrap_change(self):
        self.bootstrap(main='changed')
        with self.assertRaisesRegex(RuntimeError, '--target all'):
            self.m.stage_runtime('gateway', self.old, self.new)

    def test_all_stages_complete_new_runtime(self):
        self.bootstrap(shared='changed', main='new-bootstrap')
        self.jar(self.old / 'app/lib/obsolete-1.jar', 'obsolete')
        self.m.stage_runtime('all', self.old, self.new)
        self.assertFalse((self.new / 'app/lib/obsolete-1.jar').exists())
        self.assertNotEqual(self.m.jar_content(self.old / 'app/app.jar'), self.m.jar_content(self.new / 'app/app.jar'))

    def test_failed_health_rolls_back_and_restarts_same_target(self):
        calls = []
        self.m.preflight = lambda: 'main'
        self.m.command = lambda *a, **k: None
        self.m.output = lambda *a: 'abcd1234'
        self.m.synchronize_source = lambda *a: {'commit': 'abcd1234'}
        self.m.hall_tests = lambda *a: []
        self.m.one_artifact = lambda *a: Path('/unused')
        self.m.catalog_check = lambda *a: None
        self.m.stage_runtime = lambda target, previous, release: release.mkdir(parents=True)
        self.m.restart_services = lambda target: calls.append(target)
        checks = [False, True]
        def health(target):
            if not checks.pop(0):
                raise RuntimeError('simulated health failure')
        self.m.health = health
        with patch('sys.argv', ['update-server.py', '--target', 'hall']):
            with self.assertRaisesRegex(RuntimeError, 'simulated'):
                self.m.main()
        self.assertEqual(self.m.CURRENT.resolve(), self.old)
        self.assertEqual(calls, ['hall', 'hall'])

    def git(self, *args, cwd=None):
        return subprocess.check_output(['git', *args], cwd=cwd or self.m.SOURCE,
                                       stderr=subprocess.DEVNULL, text=True).strip()

    def setup_git(self):
        self.m.SOURCE.mkdir(parents=True)
        remote = self.m.ROOT / 'remote.git'
        self.git('init', '--bare', str(remote))
        self.git('init', '-b', 'main')
        self.git('config', 'user.name', 'Deployment Test')
        self.git('config', 'user.email', 'test@example.invalid')
        (self.m.SOURCE / 'tracked.txt').write_text('base')
        self.git('add', '.')
        self.git('commit', '-m', 'base')
        self.git('remote', 'add', 'origin', str(remote))
        self.git('push', '-u', 'origin', 'main')
        self.m.command = lambda args, **kwargs: subprocess.run(args, cwd=self.m.SOURCE,
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=True)
        self.m.output = lambda args: subprocess.check_output(args, cwd=self.m.SOURCE, text=True).strip()
        return remote

    def test_remote_wins_and_archives_diverged_history_and_uncommitted_files(self):
        remote = self.setup_git()
        publisher = self.m.ROOT / 'publisher'
        self.git('clone', '--branch', 'main', str(remote), str(publisher))
        self.git('config', 'user.name', 'Deployment Test', cwd=publisher)
        self.git('config', 'user.email', 'test@example.invalid', cwd=publisher)
        (publisher / 'tracked.txt').write_text('remote latest')
        (publisher / 'collision.txt').write_text('remote collision')
        self.git('add', '.', cwd=publisher)
        self.git('commit', '-m', 'remote version', cwd=publisher)
        self.git('push', cwd=publisher)
        (self.m.SOURCE / 'tracked.txt').write_text('local committed')
        self.git('add', '.')
        self.git('commit', '-m', 'server-only commit')
        old_head = self.git('rev-parse', 'HEAD')
        (self.m.SOURCE / 'tracked.txt').write_text('local staged')
        self.git('add', 'tracked.txt')
        (self.m.SOURCE / 'tracked.txt').write_text('local unstaged')
        (self.m.SOURCE / 'collision.txt').write_text('local untracked')
        (self.m.SOURCE / '.git/info/exclude').write_text('/update-server.py\n')
        (self.m.SOURCE / 'update-server.py').write_text('preserved deployment entry')
        result = self.m.synchronize_source('fixture')
        self.assertEqual(self.git('rev-parse', 'HEAD'), self.git('rev-parse', 'origin/main'))
        self.assertEqual((self.m.SOURCE / 'tracked.txt').read_text(), 'remote latest')
        self.assertEqual((self.m.SOURCE / 'collision.txt').read_text(), 'remote collision')
        self.assertEqual((self.m.SOURCE / 'update-server.py').read_text(), 'preserved deployment entry')
        self.assertEqual(self.git('rev-parse', result['backupRef']), old_head)
        self.assertEqual(self.git('show', result['stash'] + ':tracked.txt'), 'local unstaged')
        self.assertEqual(self.git('show', result['stash'] + '^2:tracked.txt'), 'local staged')
        self.assertEqual(self.git('show', result['stash'] + '^3:collision.txt'), 'local untracked')
        self.assertEqual(self.git('status', '--porcelain'), '')

    def test_fetch_failure_preserves_working_tree_and_head(self):
        self.setup_git()
        before = self.git('rev-parse', 'HEAD')
        (self.m.SOURCE / 'tracked.txt').write_text('must stay')
        self.git('remote', 'set-url', 'origin', str(self.m.ROOT / 'missing.git'))
        with self.assertRaises(subprocess.CalledProcessError):
            self.m.synchronize_source('fetch-failure')
        self.assertEqual(self.git('rev-parse', 'HEAD'), before)
        self.assertEqual((self.m.SOURCE / 'tracked.txt').read_text(), 'must stay')


if __name__ == '__main__':
    unittest.main()
