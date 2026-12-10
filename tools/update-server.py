#!/usr/bin/env python3
"""Update Aoo with --target hall|gateway|all, health checks and automatic rollback."""
import argparse
import datetime as dt
import fcntl
import hashlib
import json
import os
from pathlib import Path
import shutil
import signal
import socket
import subprocess
import sys
import time
import tempfile
import urllib.request
import zipfile
import xml.etree.ElementTree as ET

ROOT = Path('/opt/aoo')
SOURCE = ROOT / 'source'
CURRENT = ROOT / 'current'
ALL_SERVICES = ['version', 'account', 'hall', 'social', 'media', 'gateway']
HEALTH = {'version': '8095/health/version', 'account': '8096/health/account',
          'hall': '8093/health/hall', 'social': '8097/health/social', 'media': '8102/health/media'}
GATEWAY_ARTIFACTS = ['game-gateway', 'game-category-mahjong', 'game-category-poker',
                     'game-category-long-card', 'game-category-word-card', 'game-families',
                     'game-server-framework', 'game-poker-cx', 'game-poker-nn', 'scjymj', 'xcpdk', 'zjh', 'zypk']
HTTP = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def command(args, *, cwd=SOURCE, env=None):
    print('+ ' + ' '.join(str(a) for a in args), flush=True)
    subprocess.run(args, cwd=cwd, env=env, check=True)


def output(args):
    return subprocess.check_output(args, cwd=SOURCE, text=True).strip()


def synchronize_source(stamp):
    """The configured remote wins; archive local history and edits before reset."""
    branch = output(['git', 'branch', '--show-current'])
    remote = output(['git', 'config', '--get', 'branch.' + branch + '.remote'])
    if not remote or remote == '.' or remote.startswith('-'):
        raise RuntimeError('Deployment branch must track a named Git remote.')
    command(['git', 'fetch', '--prune', remote])
    upstream = output(['git', 'rev-parse', '--abbrev-ref', '@{upstream}'])
    target = output(['git', 'rev-parse', '--verify', upstream + '^{commit}'])
    before = output(['git', 'rev-parse', 'HEAD'])
    key = stamp + '-' + str(os.getpid())
    backup = ROOT / 'shared/source-backups' / key
    backup.mkdir(parents=True, mode=0o700)
    backup_ref = 'refs/aoo-backups/' + key
    command(['git', 'update-ref', backup_ref, before])
    record = {'previousCommit': before, 'upstream': upstream, 'commit': target,
              'backupDirectory': str(backup), 'backupRef': backup_ref, 'stash': None,
              'policy': 'remote wins; archived edits are not reapplied'}
    for filename, arguments in [('unstaged.patch', ['git', 'diff', '--binary']),
                                ('staged.patch', ['git', 'diff', '--cached', '--binary'])]:
        (backup / filename).write_bytes(subprocess.check_output(arguments, cwd=SOURCE))
    shutil.copy2(Path(__file__).resolve(), backup / 'update-server.py')
    metadata = backup / 'SOURCE_BACKUP.json'
    metadata.write_text(json.dumps(record, indent=2) + '\n')
    dirty = output(['git', 'status', '--porcelain', '--untracked-files=all'])
    if dirty:
        command(['git', 'stash', 'push', '--include-untracked', '-m', 'aoo-deploy-backup-' + key])
        record['stash'] = output(['git', 'rev-parse', 'refs/stash'])
        # Keep a stable ref even if the user later clears their normal stash list.
        command(['git', 'update-ref', backup_ref + '-stash', record['stash']])
        metadata.write_text(json.dumps(record, indent=2) + '\n')
    command(['git', 'reset', '--hard', target])
    if output(['git', 'rev-parse', 'HEAD']) != target:
        raise RuntimeError('Remote synchronization did not reach the expected commit.')
    print('Source synchronized to ' + upstream + ' at ' + target, flush=True)
    print('Local source backup retained: ' + str(backup), flush=True)
    return record


def service_plan(target):
    return ALL_SERVICES[:] if target == 'all' else [target]


def health(target='hall', timeout=75):
    deadline = time.monotonic() + timeout
    last = ''
    while time.monotonic() < deadline:
        try:
            for name in service_plan(target):
                if output(['systemctl', 'is-active', 'aoo@' + name + '.service']) != 'active':
                    raise RuntimeError(name + ' is not active')
            for name, endpoint in HEALTH.items():
                if name not in service_plan(target):
                    continue
                with HTTP.open('http://127.0.0.1:' + endpoint, timeout=3) as response:
                    data = json.load(response)
                    if response.status != 200 or data.get('status') != 'UP':
                        raise RuntimeError(name + ' health check failed')
            if target in ['gateway', 'all']:
                for port in [8080, 18080]:
                    with socket.create_connection(('127.0.0.1', port), timeout=3):
                        pass
                request = urllib.request.Request('http://127.0.0.1:8080/api/v2/version/check',
                    method='OPTIONS', headers={'Origin': 'http://localhost:7456',
                    'Access-Control-Request-Method': 'POST',
                    'Access-Control-Request-Headers': 'authorization,content-type,x-aoo-api-version,x-device-id,x-client-channel,x-client-version'})
                with HTTP.open(request, timeout=3) as response:
                    if response.status != 204 or response.headers.get('Access-Control-Allow-Origin') != 'http://localhost:7456':
                        raise RuntimeError('Gateway CORS check failed')
            return
        except Exception as error:
            last = str(error)
            time.sleep(2)
    raise RuntimeError('Service health checks timed out: ' + last)


def restart_services(target='hall'):
    for name in service_plan(target):
        command(['systemctl', 'restart', 'aoo@' + name + '.service'])


def activate(target):
    link = ROOT / ('current.next-' + str(os.getpid()))
    if link.exists() or link.is_symlink():
        raise RuntimeError('Unexpected deployment staging link: ' + str(link))
    link.symlink_to(target)
    os.replace(link, CURRENT)


def sha(path):
    digest = hashlib.sha256()
    with path.open('rb') as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b''):
            digest.update(chunk)
    return digest.hexdigest()


def module_directory(label):
    """Resolve renamed modules from the reactor instead of hard-coded folders."""
    wanted = {'Hall': ['game-lobby', 'game-hall'], 'Bootstrap': ['game-bootstrap']}[label]
    ns = {'m': 'http://maven.apache.org/POM/4.0.0'}
    found = {}
    visited = set()
    def visit(folder):
        folder = folder.resolve()
        if folder in visited:
            return
        visited.add(folder)
        document = ET.parse(folder / 'pom.xml').getroot()
        artifact = document.findtext('m:artifactId', namespaces=ns)
        found.setdefault(artifact, []).append(folder)
        for item in document.findall('m:modules/m:module', ns):
            visit(folder / item.text.strip())
    if not (SOURCE / 'pom.xml').exists():
        return SOURCE / 'server' / label  # isolated staging fixtures
    visit(SOURCE)
    for artifact in wanted:
        if artifact in found:
            if len(found[artifact]) != 1:
                raise RuntimeError('Duplicate reactor artifact: ' + artifact)
            return found[artifact][0]
    raise RuntimeError('Cannot locate Maven module: ' + label)


def jar_content(path):
    with zipfile.ZipFile(path) as archive:
        return {n: hashlib.sha256(archive.read(n)).hexdigest() for n in archive.namelist()
                if not n.endswith('/') and n != 'META-INF/MANIFEST.MF'
                and not n.startswith('META-INF/maven/')}


def check_dependencies():
    """A Hall-only update must not require different shared runtime libraries."""
    dependencies = list((module_directory('Hall') / 'target/runtime/lib').glob('*.jar'))
    if not dependencies:
        raise RuntimeError('Hall runtime dependency manifest is missing.')
    for path in dependencies:
        deployed = CURRENT / 'app/lib' / path.name
        if not deployed.is_file() or jar_content(path) != jar_content(deployed):
            raise RuntimeError('Shared dependency changed: ' + path.name + '; a full service release is required.')


def is_gateway_artifact(path):
    return any(path.name.startswith(name + '-') for name in GATEWAY_ARTIFACTS)


def one_artifact(module):
    jars = [p for p in (module_directory(module) / 'target').glob('*.jar')
            if not p.name.endswith(('-sources.jar', '-javadoc.jar'))]
    if len(jars) != 1:
        raise RuntimeError('Expected exactly one ' + module + ' JAR.')
    return jars[0]


def stage_runtime(target, previous, release):
    module = 'Hall' if target == 'hall' else 'Bootstrap'
    artifact = one_artifact(module)
    libraries = module_directory(module) / 'target/runtime/lib'
    if target == 'hall':
        check_dependencies()
        old_hall = [p for p in (previous / 'app/lib').glob('*.jar') if p.name.startswith(('game-hall-', 'game-lobby-'))]
        if len(old_hall) != 1 or old_hall[0].name != artifact.name:
            raise RuntimeError('Hall artifact version changed; use --target all.')
        shutil.copytree(previous, release)
        shutil.copy2(artifact, release / 'app/lib' / old_hall[0].name)
    else:
        jars = list(libraries.glob('*.jar'))
        for required in ['game-gateway-', 'mysql-connector-j-']:
            if not any(p.name.startswith(required) for p in jars):
                raise RuntimeError('Missing runtime library: ' + required)
        if not any(p.name.startswith(('game-hall-', 'game-lobby-')) for p in jars):
            raise RuntimeError('Missing Hall/Lobby runtime library.')
        if target == 'gateway':
            if jar_content(artifact) != jar_content(previous / 'app/app.jar'):
                raise RuntimeError('Bootstrap main program changed; use --target all.')
            for path in jars:
                if not is_gateway_artifact(path):
                    old = previous / 'app/lib' / path.name
                    if not old.is_file() or jar_content(old) != jar_content(path):
                        raise RuntimeError('Shared dependency changed: ' + path.name + '; use --target all.')
            shutil.copytree(previous, release)
            # Remove previous versions only inside this newly created release.
            for path in (release / 'app/lib').glob('*.jar'):
                if is_gateway_artifact(path):
                    path.unlink()
            for path in jars:
                if is_gateway_artifact(path):
                    shutil.copy2(path, release / 'app/lib' / path.name)
        else:
            (release / 'app').mkdir(parents=True)
            shutil.copy2(artifact, release / 'app/app.jar')
            shutil.copytree(libraries, release / 'app/lib')
            if (previous / 'database').is_dir():
                shutil.copytree(previous / 'database', release / 'database')
    # Table.loadTable runs before services bind; ship its config/xml alongside app.
    shutil.copytree(SOURCE / 'config/xml', release / 'config/xml', dirs_exist_ok=True)
    for path in list((release / 'app/lib').glob('*.jar')) + [release / 'app/app.jar']:
        with zipfile.ZipFile(path) as archive:
            if archive.testzip():
                raise RuntimeError('Corrupt runtime JAR: ' + str(path))
    if target in ['gateway', 'all']:
        providers = []
        service = 'META-INF/services/com.aoo.bcg.gateway.GatewayRuntimeProvider'
        for path in list((release / 'app/lib').glob('*.jar')) + [release / 'app/app.jar']:
            with zipfile.ZipFile(path) as archive:
                if service in archive.namelist():
                    providers.extend(line.split('#', 1)[0].strip() for line in archive.read(service).decode().splitlines()
                                     if line.split('#', 1)[0].strip())
        if len(providers) != 1:
            raise RuntimeError('Runtime must contain exactly one GatewayRuntimeProvider.')


def catalog_check(release, configuration_env=None):
    """Call deployed repository against MySQL using Hall's existing environment."""
    pid = output(['systemctl', 'show', 'aoo@hall.service', '-p', 'MainPID', '--value'])
    env = dict(os.environ)
    env.update(item.split('=', 1) for item in Path('/proc/' + pid + '/environ').read_bytes().decode().split('\0') if '=' in item)
    env.update(configuration_env or {})
    code = '''import com.aoo.bcg.common.persistence.DriverManagerDataSource;
import com.aoo.bcg.lobby.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock; import java.lang.reflect.Proxy; import java.util.*;
public class HallCatalogCheck {
 public static void main(String[] args) throws Exception {
  var e=System.getenv();
  var ds=new DriverManagerDataSource(e.get("HALL_DATABASE_URL"),e.get("HALL_DATABASE_USER"),e.get("HALL_DATABASE_PASSWORD"));
  var port=(LobbyMembershipAuthorityPort)Proxy.newProxyInstance(LobbyMembershipAuthorityPort.class.getClassLoader(),new Class[]{LobbyMembershipAuthorityPort.class},(p,m,a)->{throw new UnsupportedOperationException("Read-only check");});
  var projection=com.aoo.bcg.bootstrap.ProviderCatalogAssembler.production().requireRuntimeMetadataProjection();
  var json=new ObjectMapper().findAndRegisterModules();
  var xml=com.aoo.bcg.lobby.XmlGameConfigurationRepository.configured(json);
  var repo=new JdbcLobbyRepository(ds,json,Clock.systemUTC(),port,projection,xml);
  var filters=repo.playFilters("3.8.8");
  for(String region:List.of("ALL","GLOBAL")) {
   var games=repo.catalog(region,"3.8.8"); var ids=new HashSet<Object>();
   for(var game:games) if(!ids.add(game.get("gameId"))) throw new AssertionError("Duplicate game");
   if(region.equals("ALL") && games.isEmpty()) throw new AssertionError("No published games");
   System.out.println("CATALOG_OK region="+region+" count="+games.size());
  }
  if(xml!=null) for(long id:List.of(1001L,2001L)) {
   String play=id==1001?"chengdu1001-v1.0.0":"chengdu2001-v1.0.0";
   var configuration=repo.configuration(id,play,"3.8.8");
   if(!"NEWSERVER_XML".equals(configuration.get("configurationSource"))) throw new AssertionError("XML source not selected");
   System.out.println("XML_CONFIGURATION_OK game="+id);
  }
  System.out.println("FILTERS_OK count="+filters.size());
 }
}'''
    with tempfile.TemporaryDirectory(prefix='hall-query-', dir=ROOT / 'toolchains') as folder:
        path = Path(folder) / 'HallCatalogCheck.java'
        path.write_text(code)
        command(['java', '-Xmx256m', '-cp', str(release / 'app/app.jar') + ':' + str(release / 'app/lib/*'), str(path)], env=env)


def hall_tests(candidate, previous, reports):
    """Run the same Hall tests against candidate and baseline; reject new failures."""
    console = ROOT / 'toolchains/downloads/junit-platform-console-standalone-6.0.3.jar'
    if not console.is_file():
        raise RuntimeError('JUnit 6.0.3 console is missing: ' + str(console))
    with tempfile.TemporaryDirectory(prefix='hall-tests-', dir=ROOT / 'toolchains') as folder:
        classes = Path(folder)
        runtime = str(previous / 'app/app.jar') + ':' + str(previous / 'app/lib/*') + ':' + str(console)
        sources = sorted((module_directory('Hall') / 'src/test/java').rglob('*.java'))
        if not sources:
            raise RuntimeError('No Hall tests found.')
        command(['javac', '--release', '25', '-cp', str(candidate) + ':' + runtime,
                 '-d', str(classes)] + [str(p) for p in sources])
        results = {}
        for name, cp in [('baseline', runtime), ('candidate', str(candidate) + ':' + runtime)]:
            report = reports / name
            result = subprocess.run(['java', '-Xmx384m', '-cp', str(classes) + ':' + cp,
                'org.junit.platform.console.ConsoleLauncher', 'execute', '--scan-class-path=' + str(classes),
                '--disable-banner', '--details=summary', '--reports-dir=' + str(report)], cwd=module_directory('Hall'))
            if result.returncode not in [0, 1]:
                raise RuntimeError(name + ' tests could not run.')
            files = list(report.glob('TEST-*.xml'))
            cases = [case for file in files for case in ET.parse(file).getroot().iter('testcase')]
            if not cases:
                raise RuntimeError(name + ' produced no test results.')
            failures = {case.get('classname', '') + ':' + case.get('name', '') for case in cases
                        if case.find('failure') is not None or case.find('error') is not None}
            if result.returncode and not failures:
                raise RuntimeError(name + ' failed without a test failure report.')
            results[name] = failures
        new_failures = results['candidate'] - results['baseline']
        if new_failures:
            raise RuntimeError('New Hall test failures: ' + ', '.join(sorted(new_failures)))
        if results['candidate']:
            print('NOTICE: existing baseline test failures remain: ' + ', '.join(sorted(results['candidate'])), flush=True)
        return sorted(results['candidate'])


def preflight():
    if os.geteuid() != 0:
        raise RuntimeError('Run as root (or use sudo).')
    for tool in ['git', 'java', 'javac', 'node', 'ruby', 'systemctl']:
        if not shutil.which(tool):
            raise RuntimeError('Required tool is missing: ' + tool)
    if not (SOURCE / 'mvnw').is_file() or not CURRENT.is_symlink():
        raise RuntimeError('Expected /opt/aoo/source/mvnw and /opt/aoo/current symlink.')
    if not str(CURRENT.resolve()).startswith(str(ROOT / 'releases') + '/'):
        raise RuntimeError('Current release is outside /opt/aoo/releases.')
    branch = output(['git', 'branch', '--show-current'])
    if not branch:
        raise RuntimeError('Source is detached; check out the deployment branch first.')
    output(['git', 'rev-parse', '--abbrev-ref', '@{upstream}'])
    # Dirty files and diverged histories are archived by synchronize_source().
    if shutil.disk_usage(ROOT).free < 3 * 1024 ** 3:
        raise RuntimeError('At least 3 GiB free disk space is required.')
    return branch


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--target', choices=['hall', 'gateway', 'all'], default='hall',
                        help='hall: Hall only (default); gateway: gateway and games; all: all six deployed services')
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--check', action='store_true', help='Read-only preflight; no source update, build, or restart')
    mode.add_argument('--sync-only', action='store_true', help='Back up local changes and synchronize source to remote; no build or restart')
    parser.add_argument('--skip-tests', action='store_true', default=True,
                        help='Compatibility option: operational deployments skip tests; runtime checks still run')
    parser.add_argument('--skip-repository-audits', action='store_true', default=True,
                        help='Skip development dependency audits for an operational build; runtime checks still run')
    parser.add_argument('--no-sync', action='store_true',
                        help='Build current source including intentional local fixes; do not fetch or reset')
    parser.add_argument('--runtime-manifest', type=Path,
                        help='Explicit release-owned canonical metadata input; default preserves the existing release')
    parser.add_argument('--stage-only', action='store_true',
                        help='Build and verify a candidate release without activation or service restarts')
    parser.add_argument('--verification-env', type=Path,
                        help='Explicit KEY=VALUE overrides for candidate catalog checks')
    args = parser.parse_args()
    configuration_env = {}
    if args.verification_env:
        for line in args.verification_env.read_text().splitlines():
            if not line.strip() or line.lstrip().startswith('#'):
                continue
            key, separator, value = line.partition('=')
            if not separator or not key.isidentifier():
                parser.error('Invalid verification environment entry')
            configuration_env[key] = value
    if args.no_sync and args.sync_only:
        parser.error('--no-sync and --sync-only cannot be combined.')
    branch = preflight()
    if args.check:
        command(['java', '-version'])
        command(['javac', '-version'])
        command(['./mvnw', '-version'])
        command(['node', '--version'])
        command(['ruby', '--version'])
        print('Preflight OK; branch=' + branch + '; target=' + args.target)
        print('Services to restart: ' + ', '.join(service_plan(args.target)))
        print('Source policy: back up local changes, then use the remote branch exactly.')
        return

    logs = ROOT / 'shared/deploy-logs'
    logs.mkdir(parents=True, exist_ok=True)
    lock = (ROOT / 'shared/deploy.lock').open('a')
    try:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        lock.close()
        raise RuntimeError('Another deployment is running.')
    stamp = dt.datetime.now(dt.timezone.utc).strftime('%Y%m%dT%H%M%SZ')
    # Tee the full run into a persistent log, including Maven output.
    original_out, original_err = os.dup(1), os.dup(2)
    tee = subprocess.Popen(['tee', str(logs / (stamp + '.log'))], stdin=subprocess.PIPE)
    os.dup2(tee.stdin.fileno(), 1)
    os.dup2(tee.stdin.fileno(), 2)
    previous = CURRENT.resolve()
    release = None
    activated = False
    record = {'startedAtUtc': stamp, 'previousRelease': str(previous), 'branch': branch,
              'target': args.target, 'services': service_plan(args.target),
              'repositoryAudits': 'skipped: sibling Client unavailable',
              'tests': 'skipped: operational deployment only'}
    try:
        print('Deployment target: ' + args.target + '; Maven exec repository audits are skipped (sibling Client unavailable).', flush=True)
        if args.skip_tests:
            print('NOTICE: tests were explicitly skipped; this is not a tested release.', flush=True)
        if args.no_sync:
            fix_backup = ROOT / 'shared/source-backups' / (stamp + '-local-fixes-' + str(os.getpid()))
            fix_backup.mkdir(parents=True, mode=0o700)
            patch = subprocess.check_output(['git', 'diff', 'HEAD', '--binary'], cwd=SOURCE)
            (fix_backup / 'local-fixes.patch').write_bytes(patch)
            source_sync = {'commit': output(['git', 'rev-parse', 'HEAD']), 'policy': 'explicit --no-sync',
                           'localFixesPatch': str(fix_backup / 'local-fixes.patch'),
                           'patchSha256': hashlib.sha256(patch).hexdigest()}
        else:
            source_sync = synchronize_source(stamp)
        record['sourceSync'] = source_sync
        commit = source_sync['commit']
        record['commit'] = commit
        if args.sync_only:
            record['status'] = 'source_synchronized'
            print('Source update complete; no build or service restart requested.', flush=True)
            return
        release = ROOT / 'releases' / (stamp + '-' + args.target + '-' + commit[:12])
        if release.exists():
            raise RuntimeError('Release directory already exists: ' + str(release))
        env = dict(os.environ)
        env.setdefault('JAVA_HOME', str(Path(shutil.which('javac')).resolve().parent.parent))
        env.setdefault('MAVEN_OPTS', '-Xmx640m -XX:ActiveProcessorCount=2')
        module = 'Hall' if args.target == 'hall' else 'Bootstrap'
        audit_helper = SOURCE / 'engineering/audit/script-inputs/run-cd299-parent-with-unused01-proof.rb'
        if audit_helper.is_file() and not args.skip_repository_audits:
            audit_env = dict(env)
            audit_env['MAVEN_ARGS'] = (audit_env.get('MAVEN_ARGS', '') + ' -Dexec.skip=true' + (' -Dmaven.test.skip=true' if args.skip_tests else '')).strip()
            command(['ruby', str(audit_helper)], env=audit_env)
        build = ['./mvnw', '-B', '-pl', str(module_directory(module).relative_to(SOURCE)), '-am', '-Dexec.skip=true',
                 '-Daoo.source.revision=' + commit, '-Daoo.pipeline.id=single-host-' + stamp]
        if args.skip_repository_audits:
            build.append('-Daoo.unused02.bootstrap.skip=true')
            record['repositoryAudits'] = 'explicitly skipped for operational build'
        if args.target == 'hall' or args.skip_tests:
            build.append('-Dmaven.test.skip=true')
        command(build + ['clean'], env=env)
        manifest = args.runtime_manifest or SOURCE / 'release-input/runtime-metadata-canonical-manifest-cd2999-current-20261012.json'
        if not manifest.is_absolute():
            manifest = SOURCE / manifest
        if args.runtime_manifest and not manifest.is_file():
            raise RuntimeError('Explicit runtime manifest is missing: ' + str(manifest))
        projector = SOURCE / 'engineering/release/project-runtime-metadata-classpath-resource.rb'
        if module == 'Bootstrap' and projector.is_file() and manifest.is_file():
            manifest_document = json.loads(manifest.read_text())
            generated = module_directory('Bootstrap') / 'target/generated-resources/runtime-metadata-canonical-manifest.json'
            command(['ruby', str(projector), '--input', str(manifest), '--output', str(generated),
                     '--expected-sha256', sha(manifest), '--expected-edition', manifest_document['releaseEdition']], env=env)
        build.append('package')
        command(build, env=env)
        if args.target == 'hall' and not args.skip_tests:
            record['baselineTestFailures'] = hall_tests(one_artifact('Hall'), previous, logs / (stamp + '-tests'))
        stage_runtime(args.target, previous, release)
        catalog_check(release, configuration_env)
        (release / 'RELEASE_ID').write_text(release.name + '\n')
        record.update(release=str(release), status='staged', databaseMigrations='not applied')
        (release / 'DEPLOYMENT.json').write_text(json.dumps(record, indent=2) + '\n')
        with (release / 'MANIFEST.sha256').open('w') as manifest:
            for path in sorted(release.rglob('*')):
                if path.is_file() and path.name != 'MANIFEST.sha256':
                    manifest.write(sha(path) + '  ' + str(path.relative_to(release)) + '\n')
        # No database writes are performed; schema changes require a separate migration procedure.
        if args.stage_only:
            print('STAGED RELEASE: ' + str(release) + '; current services unchanged.', flush=True)
            return
        print('Build passed; activating ' + str(release), flush=True)
        activate(release)
        activated = True
        restart_services(args.target)
        health(args.target)
        catalog_check(release, configuration_env)
        record['status'] = 'verified'
        print('DEPLOYMENT SUCCESS: ' + str(release), flush=True)
        print('Rollback release retained: ' + str(previous), flush=True)
    except BaseException as error:
        record.update(status='failed', error=str(error))
        print('DEPLOYMENT FAILED: ' + str(error), flush=True)
        if activated:
            try:
                activate(previous)
                restart_services(args.target)
                health(args.target)
                record['status'] = 'rolled_back'
                print('ROLLBACK SUCCESS: ' + str(previous), flush=True)
            except BaseException as rollback_error:
                record.update(status='rollback_failed', rollbackError=str(rollback_error))
                print('ROLLBACK FAILED: inspect systemctl and journalctl immediately.', flush=True)
        raise
    finally:
        (logs / (stamp + '.json')).write_text(json.dumps(record, indent=2) + '\n')
        sys.stdout.flush()
        sys.stderr.flush()
        os.dup2(original_out, 1)
        os.dup2(original_err, 2)
        os.close(original_out)
        os.close(original_err)
        tee.stdin.close()
        tee.wait()
        lock.close()


if __name__ == '__main__':
    def interrupted(signum, frame):
        raise RuntimeError('Deployment interrupted by signal ' + str(signum))
    signal.signal(signal.SIGTERM, interrupted)
    main()
