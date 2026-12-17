-- Read-only receipt. Run against the local Mac database after the STAGED transaction.
SET time_zone='+00:00';
SELECT JSON_OBJECT(
  'kind','CHENGDU_1000_STAGED',
  'database',DATABASE(),
  'status',r.status,
  'gameId',r.game_id,
  'gameCode',g.game_code,
  'playVersion',r.play_version,
  'releaseId',r.release_id,
  'indexGeneration',i.index_generation,
  'releaseVersion',r.release_version,
  'sourceHash',r.source_hash,
  'proposalSha256','01d61646c735fde39c09bb4657da420bb75457d308da725581b791da687005d8',
  'transactionId',SUBSTRING_INDEX(r.reason,'txn=',-1),
  'registeredAt',DATE_FORMAT(r.created_at,'%Y-%m-%dT%H:%i:%s.%fZ')
) AS registration_receipt
FROM aoo_game_release r
JOIN aoo_game_catalog g ON g.game_id=r.game_id
JOIN aoo_play_version p ON p.game_id=r.game_id AND p.play_version=r.play_version
JOIN aoo_game_release_region rr ON rr.release_id=r.release_id
JOIN aoo_compiled_room_create_index i ON i.release_id=r.release_id
WHERE DATABASE()='aoo_login_local_xml_20261210'
  AND r.game_id=1000 AND g.game_code='mahjong1000'
  AND g.provider_key='catalog.mahjong1000' AND g.status='DRAFT'
  AND r.play_version='mahjong1000-v1.0.0' AND p.status='DRAFT'
  AND r.release_id=1002026121701 AND r.release_version=2026121701
  AND r.source_hash='3cc64465d3543b019307d33176af4983598003816a7fd1207993c63653962bb0'
  AND r.status='STAGED' AND r.rollout_percent=0
  AND r.reason REGEXP '^LOCAL_1000_REGISTRATION proposal=01d61646c735fde39c09bb4657da420bb75457d308da725581b791da687005d8 txn=[0-9a-f-]{36}$'
  AND rr.region_code='CN-51-01' AND rr.status='STAGED' AND rr.rollout_percent=0
  AND i.game_id=1000 AND i.region_code='CN-51-01'
  AND i.play_version='mahjong1000-v1.0.0'
  AND i.index_generation=2026121701 AND i.lifecycle_state='STAGED';
