-- Exact candidate Mac SELECT projection only. A qualified role and parent approval are required; no connection is made by this tool.
-- This script does not connect itself. Run only in a separately approved existing read-only session.
-- Witness only: never turns pricing, STAGED, signing or activation on. No archived tables.
SET TRANSACTION ISOLATION LEVEL REPEATABLE READ;
START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY;
SELECT 'DATASTORE_WITNESS',DATABASE(),@@server_uuid,@@port,CURRENT_USER();
SELECT SHA2(CAST(JSON_ARRAY(a.game_id,a.region_code,a.play_version,a.release_id,a.index_generation,a.cache_epoch,r.source_hash,r.catalog_hash,r.rule_hash,r.ui_hash,r.component_hash,r.bundle_hash,r.status,r.rollout_percent,r.release_scope,r.release_version,r.snapshot_schema_version,r.card_codec_version,r.event_interpreter_version,r.protocol_version,g.status,g.rollout_percent,i.lifecycle_state,i.lookup_hash,i.bundle_hash,b.play_code,b.status,b.release_id,b.index_generation,b.runtime_source_hash,b.table_name,x.release_id,x.release_version,x.source_hash,x.bundle_hash,x.status,x.rollout_percent,x.release_scope,x.snapshot_schema_version,x.card_codec_version,x.event_interpreter_version,x.protocol_version,x.catalog_hash,x.rule_hash,x.ui_hash,x.component_hash,SHA2(CAST(x.catalog_snapshot AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(x.rule_snapshot AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(x.ui_snapshot AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(x.component_snapshot AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(r.catalog_snapshot AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(r.rule_snapshot AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(r.ui_snapshot AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(r.component_snapshot AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(i.component_chain AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(i.rule_validator AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(i.ui_schema AS CHAR CHARACTER SET utf8mb4),256)) AS CHAR CHARACTER SET utf8mb4),256),a.game_id,a.region_code,a.play_version,a.release_id,a.index_generation,a.cache_epoch,r.source_hash,r.catalog_hash,r.rule_hash,r.ui_hash,r.component_hash,r.bundle_hash,r.status,r.rollout_percent,r.release_scope,r.release_version,r.snapshot_schema_version,r.card_codec_version,r.event_interpreter_version,r.protocol_version,g.status,g.rollout_percent,i.lifecycle_state,i.lookup_hash,i.bundle_hash,b.play_code,b.status,b.release_id,b.index_generation,b.runtime_source_hash,b.table_name,x.release_id,x.release_version,x.source_hash,x.bundle_hash,x.status,x.rollout_percent,x.release_scope,x.snapshot_schema_version,x.card_codec_version,x.event_interpreter_version,x.protocol_version,x.catalog_hash,x.rule_hash,x.ui_hash,x.component_hash,SHA2(CAST(x.catalog_snapshot AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(x.rule_snapshot AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(x.ui_snapshot AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(x.component_snapshot AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(r.catalog_snapshot AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(r.rule_snapshot AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(r.ui_snapshot AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(r.component_snapshot AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(i.component_chain AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(i.rule_validator AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(i.ui_schema AS CHAR CHARACTER SET utf8mb4),256) FROM aoo_compiled_index_active a
JOIN aoo_game_release r ON r.release_id=a.release_id AND r.game_id=a.game_id
 AND BINARY r.play_version=BINARY a.play_version
JOIN aoo_game_release_region g ON g.release_id=r.release_id AND BINARY g.region_code=BINARY a.region_code
JOIN aoo_compiled_room_create_index i ON (i.game_id,i.region_code,i.play_version,i.index_generation,i.release_id)
=(a.game_id,a.region_code,a.play_version,a.index_generation,a.release_id)
JOIN aoo_room_card_play_registry b ON b.game_id=a.game_id AND BINARY b.play_version=BINARY a.play_version
JOIN aoo_game_release x ON x.release_id=b.release_id AND x.game_id=a.game_id
 AND BINARY x.play_version=BINARY a.play_version AND BINARY x.source_hash=BINARY b.runtime_source_hash
WHERE a.game_id=2001 AND BINARY a.region_code=BINARY 'CN-51-01' AND BINARY a.play_version=BINARY 'chengdu2001-v1.0.0';
SELECT SHA2(CAST(JSON_ARRAY(a.game_id,a.region_code,a.play_version,a.release_id,a.index_generation,a.cache_epoch,r.source_hash,r.catalog_hash,r.rule_hash,r.ui_hash,r.component_hash,r.bundle_hash,r.status,r.rollout_percent,r.release_scope,r.release_version,r.snapshot_schema_version,r.card_codec_version,r.event_interpreter_version,r.protocol_version,g.status,g.rollout_percent,i.lifecycle_state,i.lookup_hash,i.bundle_hash,b.play_code,b.status,b.release_id,b.index_generation,b.runtime_source_hash,b.table_name,x.release_id,x.release_version,x.source_hash,x.bundle_hash,x.status,x.rollout_percent,x.release_scope,x.snapshot_schema_version,x.card_codec_version,x.event_interpreter_version,x.protocol_version,x.catalog_hash,x.rule_hash,x.ui_hash,x.component_hash,SHA2(CAST(x.catalog_snapshot AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(x.rule_snapshot AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(x.ui_snapshot AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(x.component_snapshot AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(r.catalog_snapshot AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(r.rule_snapshot AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(r.ui_snapshot AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(r.component_snapshot AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(i.component_chain AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(i.rule_validator AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(i.ui_schema AS CHAR CHARACTER SET utf8mb4),256)) AS CHAR CHARACTER SET utf8mb4),256),a.game_id,a.region_code,a.play_version,a.release_id,a.index_generation,a.cache_epoch,r.source_hash,r.catalog_hash,r.rule_hash,r.ui_hash,r.component_hash,r.bundle_hash,r.status,r.rollout_percent,r.release_scope,r.release_version,r.snapshot_schema_version,r.card_codec_version,r.event_interpreter_version,r.protocol_version,g.status,g.rollout_percent,i.lifecycle_state,i.lookup_hash,i.bundle_hash,b.play_code,b.status,b.release_id,b.index_generation,b.runtime_source_hash,b.table_name,x.release_id,x.release_version,x.source_hash,x.bundle_hash,x.status,x.rollout_percent,x.release_scope,x.snapshot_schema_version,x.card_codec_version,x.event_interpreter_version,x.protocol_version,x.catalog_hash,x.rule_hash,x.ui_hash,x.component_hash,SHA2(CAST(x.catalog_snapshot AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(x.rule_snapshot AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(x.ui_snapshot AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(x.component_snapshot AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(r.catalog_snapshot AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(r.rule_snapshot AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(r.ui_snapshot AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(r.component_snapshot AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(i.component_chain AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(i.rule_validator AS CHAR CHARACTER SET utf8mb4),256),SHA2(CAST(i.ui_schema AS CHAR CHARACTER SET utf8mb4),256) FROM aoo_compiled_index_active a
JOIN aoo_game_release r ON r.release_id=a.release_id AND r.game_id=a.game_id
 AND BINARY r.play_version=BINARY a.play_version
JOIN aoo_game_release_region g ON g.release_id=r.release_id AND BINARY g.region_code=BINARY a.region_code
JOIN aoo_compiled_room_create_index i ON (i.game_id,i.region_code,i.play_version,i.index_generation,i.release_id)
=(a.game_id,a.region_code,a.play_version,a.index_generation,a.release_id)
JOIN aoo_room_card_play_registry b ON b.game_id=a.game_id AND BINARY b.play_version=BINARY a.play_version
JOIN aoo_game_release x ON x.release_id=b.release_id AND x.game_id=a.game_id
 AND BINARY x.play_version=BINARY a.play_version AND BINARY x.source_hash=BINARY b.runtime_source_hash
WHERE a.game_id=2003 AND BINARY a.region_code=BINARY 'CN-51-34' AND BINARY a.play_version=BINARY 'liangshan2003-v1.0.0';

-- Scope is based on two literal current service identities, never a dynamic or historical 7000 table.
SELECT 'PRICING_BINDING' AS type,2001 AS game_id,r.play_code,r.table_name,r.status AS registry_state,
       r.release_id AS registry_release,r.index_generation AS registry_generation,r.runtime_source_hash AS registry_source,
       p.release_id AS policy_release,p.index_generation AS policy_generation,p.runtime_source_hash AS policy_source,
       p.billing_context,p.player_count,p.measure_kind,p.measure_value,
       (r.release_id=p.release_id AND r.index_generation=p.index_generation AND
          BINARY r.runtime_source_hash=BINARY p.runtime_source_hash) AS exact_registry_policy_binding,
       SHA2(CAST(JSON_ARRAY(p.play_code,p.play_version,p.policy_uid,p.policy_key,p.match_scope,p.player_count,p.measure_kind,p.measure_value,
 p.payer_mode,p.billing_kind,p.billing_context,p.currency_code,p.amount_minor,p.policy_version,p.content_hash,
 p.status,p.confirmation_status,p.free_policy_ref,p.refund_policy_ref) AS CHAR CHARACTER SET utf8mb4),256) AS unchanged_price_cell_sha256
FROM aoo_room_card_play_registry r
JOIN aoo_room_card_price_chengdu2001 p ON BINARY p.play_code=BINARY r.play_code AND BINARY p.play_version=BINARY r.play_version
WHERE DATABASE()='aoo_login_local_xml_20261210'
 AND r.game_id=2001 AND BINARY r.play_code=BINARY 'chengdu2001' AND BINARY r.play_version=BINARY 'chengdu2001-v1.0.0'
 AND BINARY r.table_name=BINARY 'aoo_room_card_price_chengdu2001' AND r.status='ACTIVE'
 AND p.status='ACTIVE' AND p.confirmation_status='CONFIRMED'
ORDER BY p.billing_context,p.player_count,p.measure_kind,p.measure_value,p.policy_uid;

-- Scope is based on two literal current service identities, never a dynamic or historical 7000 table.
SELECT 'PRICING_BINDING' AS type,2003 AS game_id,r.play_code,r.table_name,r.status AS registry_state,
       r.release_id AS registry_release,r.index_generation AS registry_generation,r.runtime_source_hash AS registry_source,
       p.release_id AS policy_release,p.index_generation AS policy_generation,p.runtime_source_hash AS policy_source,
       p.billing_context,p.player_count,p.measure_kind,p.measure_value,
       (r.release_id=p.release_id AND r.index_generation=p.index_generation AND
          BINARY r.runtime_source_hash=BINARY p.runtime_source_hash) AS exact_registry_policy_binding,
       SHA2(CAST(JSON_ARRAY(p.play_code,p.play_version,p.policy_uid,p.policy_key,p.match_scope,p.player_count,p.measure_kind,p.measure_value,
 p.payer_mode,p.billing_kind,p.billing_context,p.currency_code,p.amount_minor,p.policy_version,p.content_hash,
 p.status,p.confirmation_status,p.free_policy_ref,p.refund_policy_ref) AS CHAR CHARACTER SET utf8mb4),256) AS unchanged_price_cell_sha256
FROM aoo_room_card_play_registry r
JOIN aoo_room_card_price_liangshan2003 p ON BINARY p.play_code=BINARY r.play_code AND BINARY p.play_version=BINARY r.play_version
WHERE DATABASE()='aoo_login_local_xml_20261210'
 AND r.game_id=2003 AND BINARY r.play_code=BINARY 'liangshan2003' AND BINARY r.play_version=BINARY 'liangshan2003-v1.0.0'
 AND BINARY r.table_name=BINARY 'aoo_room_card_price_liangshan2003' AND r.status='ACTIVE'
 AND p.status='ACTIVE' AND p.confirmation_status='CONFIRMED'
ORDER BY p.billing_context,p.player_count,p.measure_kind,p.measure_value,p.policy_uid;

COMMIT;
