#!/usr/bin/env python3
"""Activate the reviewed Chengdu XML server/client pair, retaining rollback inputs."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import runpy
import shutil
import subprocess

ROOT = Path('/opt/aoo')
SOURCE = ROOT / 'source'
WORK = ROOT / 'shared/chengdu-debug'
SERVER = ROOT / 'releases/20261207T162517Z-all-16753f30a4fb'
MANIFEST_SHA = '0d092763126be001e9f64fc7b9726ec41a39fe72f6059aece7f368c05aa4d20c'


def sql(text):
    return subprocess.check_output(['mysql', '-N', 'aoo_local_20261128', '-e', text], text=True).strip()


def link(target, current):
    temporary = current.with_name(current.name + '.chengdu-next')
    if temporary.is_symlink():
        temporary.unlink()
    temporary.symlink_to(target, target_is_directory=True)
    os.replace(temporary, current)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument('--client-release', type=Path)
    mode.add_argument('--server-only', action='store_true', help='Use the local Creator client; leave the published static client unchanged')
    args = parser.parse_args()
    client = args.client_release.resolve() if args.client_release else None
    if client:
        if not client.is_relative_to(ROOT / 'client-static/releases') or not (client / 'index.html').is_file():
            raise RuntimeError('Expected staged client release under client-static/releases')
        if not any(MANIFEST_SHA.encode() in p.read_bytes() for p in client.rglob('*.js')):
            raise RuntimeError('Client canonical manifest does not match this server release')
    manifest = SOURCE / 'release-input/runtime-metadata-chengdu-xml-20261208.json'
    if hashlib.sha256(manifest.read_bytes()).hexdigest() != MANIFEST_SHA:
        raise RuntimeError('Release input changed')
    subprocess.run(['sha256sum', '--quiet', '-c', 'MANIFEST.sha256'], cwd=SERVER, check=True)
    if sql("SELECT COUNT(*) FROM aoo_hall_room WHERE game_id IN (1001,2001) AND state IN ('CREATING','OPEN','PLAYING')") != '0':
        raise RuntimeError('Chengdu rooms must be closed before cutover')
    runtime = Path('/etc/aoo/runtime.env')
    previous_env = runtime.read_bytes()
    previous_server = (ROOT / 'current').resolve()
    previous_client = (ROOT / 'client-static/current').resolve()
    overrides = dict(line.split('=', 1) for line in (WORK / 'xml-verification.env').read_text().splitlines() if line and not line.startswith('#'))
    if not (WORK / 'before-chengdu-publication.sql').is_file():
        raise RuntimeError('Publication database backup is missing')
    record = dict(previousServer=str(previous_server), previousClient=str(previous_client), server=str(SERVER), client=str(client) if client else 'local-creator-preview', manifestSha256=MANIFEST_SHA)
    (WORK / 'runtime-env-at-cutover.env').write_bytes(previous_env)
    (WORK / 'runtime-env-at-cutover.env').chmod(0o600)
    helper = runpy.run_path(str(SOURCE / 'tools/update-server.py'), run_name='chengdu_activation')
    publication_applied = False
    try:
        migration = SOURCE / 'database/migrations/V20261208_01__publish_chengdu_xml_authority.sql'
        subprocess.run(['mysql', 'aoo_local_20261128'], input=migration.read_bytes(), check=True)
        publication_applied = True
        identity_migration = SOURCE / 'database/migrations/V20261208_02__chengdu_xml_business_fk_identity.sql'
        subprocess.run(['mysql', 'aoo_local_20261128'], input=identity_migration.read_bytes(), check=True)
        lines = previous_env.decode().splitlines()
        lines = [line for line in lines if line.partition('=')[0] not in overrides]
        lines.extend(key + '=' + value for key, value in overrides.items())
        temporary = runtime.with_name('runtime.env.chengdu-next')
        temporary.write_text('\n'.join(lines) + '\n')
        shutil.copymode(runtime, temporary)
        os.replace(temporary, runtime)
        if client:
            link(client, ROOT / 'client-static/current')
        helper['activate'](SERVER)
        helper['restart_services']('all')
        helper['health']('all')
        helper['catalog_check'](SERVER, overrides)
        record['status'] = 'verified'
        print('CHENGDU_XML_PAIR_ACTIVATED', flush=True)
    except BaseException as error:
        record.update(status='failed', error=str(error))
        active = sql("SELECT COUNT(*) FROM aoo_hall_room WHERE release_id IN (1003026120801,2003026120801) AND state IN ('CREATING','OPEN','PLAYING')")
        if active != '0':
            record['status'] = 'rollback_requires_room_review'
            raise RuntimeError('New XML rooms exist; retained their matching runtime instead of reverting their rules') from error
        runtime.write_bytes(previous_env)
        link(previous_client, ROOT / 'client-static/current')
        helper['activate'](previous_server)
        if publication_applied:
            changes = ['START TRANSACTION;']
            for game, old_release, old_generation, old_hash in [
                (1001, 1003026112606, 2026100670, 'c2ec22c31e4e965153c942f1f2f3634ce5c216e3dd4c1b971da578d060d85665'),
                (2001, 2003026112606, 2026100671, 'ca8ffd29cc851946e304a1e942725adebfe661b40323b3dc3614d9707078ac6b')]:
                for table in ['aoo_room_card_play_registry', f'aoo_room_card_price_chengdu{game}']:
                    where = f'game_id={game}' if table.endswith('registry') else f"play_code='chengdu{game}'"
                    changes.append(f"UPDATE {table} SET release_id={old_release},index_generation={old_generation},runtime_source_hash='{old_hash}' WHERE {where};")
            changes.append("UPDATE aoo_game_release SET status='RETIRED',retired_at=CURRENT_TIMESTAMP(3) WHERE release_id IN (1003026120801,2003026120801);")
            changes.append('COMMIT;')
            sql('\n'.join(changes))
        helper['restart_services']('all')
        helper['health']('all')
        record['status'] = 'rolled_back'
        raise
    finally:
        (WORK / 'paired-activation-result.json').write_text(json.dumps(record, indent=2) + '\n')


if __name__ == '__main__':
    main()
