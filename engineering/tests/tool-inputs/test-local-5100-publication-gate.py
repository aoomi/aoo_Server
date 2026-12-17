#!/usr/bin/env python3
"""Negative gate controls. Synthetic adapter envelopes never claim a signed or running release."""
import contextlib
from copy import deepcopy
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

server=Path(__file__).resolve().parents[3]
f=server/'engineering/local-dev/tool-inputs/local-5100-publication-gate.py'
spec=importlib.util.spec_from_file_location('gate',f)
g=importlib.util.module_from_spec(spec)
spec.loader.exec_module(g)
digest='a'*64
old_digest='b'*64
new_digest='c'*64
identity={'gameId':1001,'gameCode':'chengdu1001','playVersion':'chengdu1001-v1.0.0','regionCode':'CN-51-01'}
old=dict(identity,sourceHash=old_digest,releaseId=101,indexGeneration=102)
new=dict(identity,sourceHash=new_digest,releaseId=201,indexGeneration=202)
others=[dict(old,gameId=2000+i,gameCode=f'fixture{i}') for i in range(31)]
proof={'inputDigests':{'chessRule_5100_mahjong.xml':digest},'consumers':[identity]}
compiled={'inputDigests':proof['inputDigests']}
compiled.update({name:{'kind':'JAVA_XML_CONSUMER','artifactSha256':digest,'sourceHashes':{'1001':new_digest}}
                 for name in ('hall','gateway')})
room_inventory={'testAccountsOnly':True,'mutationFenceHeld':True,'runtimeDatabase':'DISPOSABLE_LOCAL',
                'inFlightPlayingOrCreating':0,'oldRoomLockDigests':[old_digest],'current32Bindings':[old,*others]}
manifest={'manifestStatus':'SIGNED_CANONICAL_INPUT','consumable':True,'rows':[new,*others]}


def issued_fixture(document):
    return {'runtimeManifest':document,'runtimeManifestSha256':g.sha((json.dumps(document,ensure_ascii=False,
            sort_keys=True,indent=2)+'\n').encode())}


def canary(manifest_sha):
    rooms=[{'deckSuitCount':deck,'hallLockedBinding':deepcopy(new),'gatewayLockedBinding':deepcopy(new),
            'newRoomInstanceDigest':str(deck)*64,'createdByHall':True,'attachedByGatewayWss':True,'nativePhaseObserved':True,
            'requestedDeckSuitCount':deck,'submittedDeckSuitCount':deck,'lockedDeckSuitCount':deck,
            'normalizedRuleId':51001003 if deck==3 else 51001001,
            'nativeAfterOpeningActions':'DINGQUE' if deck==3 else 'PLAYING','dingqueObserved':deck==3}
           for deck in (1,2,3)]
    return {'isolated':True,'testAccountsOnly':True,'testLedgerOnly':True,'manifestSha256':manifest_sha,'rooms':rooms,
            'oldRoomReconnected':True,'oldRoomLockDigests':[old_digest],'mutationFenceStillHeld':True}


class Gates(unittest.TestCase):
    def rejects(self,code, fn):
        with self.assertRaisesRegex(g.Refused,code):
            fn()

    def test_consumer_digest_mismatch(self):
        result=deepcopy(compiled)
        result['gateway']['sourceHashes']['1001']=digest
        self.rejects('HALL_GATEWAY_NORMALIZED_DIGEST_MISMATCH', lambda:g.validate_compiled(proof,result))

    def test_actual_playing_room_rejects_before_issuer(self):
        receipt={'runId':'fixture'}
        with tempfile.TemporaryDirectory() as tmp:
            with patch.object(g,'source',return_value=proof), patch.object(g,'installed',return_value=(
                    {'expectedInputDigests':proof['inputDigests']},Path(tmp))),patch.object(g,'allowance',
                    return_value=lambda phase: compiled if phase=='compile' else dict(room_inventory,inFlightPlayingOrCreating=1)),patch.object(g,'issuer') as issuer:
                self.rejects('PLAYING_OR_CREATING_ROOMS_PRESENT',lambda:g.run(server,Path(tmp),receipt))
                issuer.assert_not_called()
                self.assertEqual('ROOM_FENCE',receipt['phase'])

    def test_no_retained_baseline_evidence_blocks(self):
        self.rejects('OLD_ROOM_LOCK_SAMPLES_MISSING',lambda:g.validate_inventory(dict(room_inventory,oldRoomLockDigests=[])))

    def test_unsigned_issuer_cannot_advance(self):
        # Reaches the gate preceding the actual source issuer; it never touches the network.
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp).resolve()
            raw=b'{"mode":"PREPARE_CURRENT32"}'
            (root/'packet.json').write_bytes(raw)
            self.rejects('UNSIGNED_PREPARATION_IS_NOT_ISSUANCE', lambda:g.issuer(server,root,
                {'issuerPacket':{'path':'packet.json','sha256':g.sha(raw)}},'f'))

    def test_supplied_bytes_wrong_pin_rejected(self):
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp).resolve()
            (root/'packet.json').write_bytes(b'{"mode":"ISSUE_CURRENT32"}')
            self.rejects('APPROVED_RELEASE_BYTES_CHANGED',lambda:g.issuer(server,root,
                {'issuerPacket':{'path':'packet.json','sha256':digest}},'wrong'))

    def test_real_existing_issuer_rejects_unapproved_contract(self):
        import os
        installed_issuer=os.environ.get('AOO_TEST_EXISTING_CURRENT32_TOOL')
        if not installed_issuer:
            self.skipTest('set exact existing current32 source script for the CLI refusal test')
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp).resolve()
            source_server=root/'staged-server'
            tool=source_server/g.ISSUER
            tool.parent.mkdir(parents=True)
            tool.write_bytes(Path(installed_issuer).read_bytes())
            staged=root/'inputs'
            evidence=staged/'docs/05-当前状态/evidence';evidence.mkdir(parents=True)
            authority=b'{"rows":[]}'
            (staged/'authority.json').write_bytes(authority)
            packet=json.dumps({'mode':'ISSUE_CURRENT32','contractVersion':'invalid-proof-fixture',
                'materials':{'identityAuthority':{'path':'authority.json','sha256':g.sha(authority)}}}).encode()
            (staged/'packet.json').write_bytes(packet)
            self.rejects('CURRENT32_ISSUER_REJECTED',lambda:g.issuer(source_server,staged,
                {'issuerPacket':{'path':'packet.json','sha256':g.sha(packet)},
                 'issuerToolSha256':g.sha(tool.read_bytes())},'real-issuer-negative'))
            self.assertEqual([],list(evidence.iterdir()))

    def test_missing_or_wrongly_attested_manifest_stops(self):
        proved=issued_fixture(manifest)
        self.rejects('CURRENT32_MANIFEST_BYTES_CHANGED',lambda:g.verify_projection(
            dict(proved,runtimeManifestSha256=digest),proof,{1001:new_digest},room_inventory))
        altered=deepcopy(manifest)
        altered['rows'][1]['sourceHash']=digest
        self.rejects('PUBLICATION_CHANGES_OUTSIDE_5100',lambda:g.verify_projection(
            issued_fixture(altered),proof,{1001:new_digest},room_inventory))

    def test_old_release_numbers_not_reused(self):
        changed=deepcopy(manifest)
        changed['rows'][0]['releaseId']=old['releaseId']
        self.rejects('REISSUE_REUSES_OLD_ROOM_LOCK',lambda:g.verify_projection(issued_fixture(changed),
            proof,{1001:new_digest},room_inventory))

    def test_gateway_old_even_when_hall_new_rejected(self):
        active={'isolated':True,'activeReadbackFromProcess':True}
        for i,service in enumerate(('hall','gateway')):
            active[service]={'pid':600+i,'artifactSha256':digest,'trust':'SIGNED_CANONICAL',
                             'manifestSha256':digest,'roomBindings':[new if i==0 else old]}
        self.rejects('HALL_GATEWAY_ACTIVE_BINDING_MISMATCH',lambda:g.verify_active(active,{1001:new},digest))
        active['gateway']['roomBindings']=[new]
        active['gateway']['trust']='UNVERIFIED'
        self.rejects('HALL_GATEWAY_ACTIVE_BINDING_MISMATCH',lambda:g.verify_active(active,{1001:new},digest))

    def test_hall_old_even_when_gateway_new_rejected(self):
        active={'isolated':True,'activeReadbackFromProcess':True}
        for i,name in enumerate(('hall','gateway')):
            active[name]={'pid':650+i,'artifactSha256':digest,'trust':'SIGNED_CANONICAL',
                          'manifestSha256':digest,'roomBindings':[old if i==0 else new]}
        self.rejects('HALL_GATEWAY_ACTIVE_BINDING_MISMATCH',lambda:g.verify_active(active,{1001:new},digest))

    def test_requested_two_suits_must_be_submitted_and_locked_as_two(self):
        for field in ('requestedDeckSuitCount','submittedDeckSuitCount','lockedDeckSuitCount'):
            with self.subTest(field=field):
                sample=canary(digest)
                sample['rooms'][1][field]=3
                self.rejects('NEW_ROOM_DECK_SUIT_ROUNDTRIP_MISMATCH',
                             lambda:g.verify_canary(sample,room_inventory,{1001:new},digest))

    def test_new_room_gateway_lock_not_matched(self):
        data=canary(digest)
        data['rooms'][2]['gatewayLockedBinding']['indexGeneration']-=1
        self.rejects('NEW_ROOM_RULE_LOCK_MISMATCH',lambda:g.verify_canary(data,room_inventory,{1001:new},digest))

    def test_wrong_native_phase_rejected(self):
        data=canary(digest)
        data['rooms'][0]['nativeAfterOpeningActions']='DINGQUE'
        self.rejects('NEW_ROOM_DINGQUE_PROBE_FAILED',lambda:g.verify_canary(data,room_inventory,{1001:new},digest))

    def test_old_lock_changed_rejected(self):
        data=canary(digest)
        data['oldRoomLockDigests']=[new_digest]
        self.rejects('OLD_ROOM_LOCK_CHANGED_OR_NOT_RECHECKED',lambda:g.verify_canary(data,room_inventory,{1001:new},digest))

    def test_new_room_requires_native_wss_boundary(self):
        data=canary(digest)
        data['rooms'][1]['attachedByGatewayWss']=False
        self.rejects('NEW_ROOM_CANARY_NOT_REAL_OR_DUPLICATE',lambda:g.verify_canary(data,room_inventory,{1001:new},digest))

    def test_synthetic_envelopes_validate_only_logic(self):
        targets,manifest_sha=g.verify_projection(issued_fixture(manifest),proof,{1001:new_digest},room_inventory)
        self.assertEqual({1001:new},targets)
        g.verify_canary(canary(manifest_sha),room_inventory,targets,manifest_sha)

    def test_same_workspace_rejects_a_second_issuer(self):
        with tempfile.TemporaryDirectory() as tmp:
            with g.receipt_lock(Path(tmp),'.shared'):
                self.rejects('PUBLICATION_GATE_ALREADY_RUNNING',lambda:self.enter_again(Path(tmp)))

    @staticmethod
    def enter_again(path):
        with g.receipt_lock(path,'.shared'):
            raise AssertionError('acquired twice')


if __name__=='__main__':
    unittest.main(verbosity=2)
