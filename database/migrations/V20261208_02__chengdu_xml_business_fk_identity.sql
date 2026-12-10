-- Legacy room/rule-lock foreign keys require a publication identity in this table.
-- These two STAGED rows contain no UI or rule configuration and are never activated
-- as SQL configuration. Both games continue to read their complete rules from XML.
START TRANSACTION;
INSERT INTO aoo_game_release_region(release_id,region_code,rollout_percent,status)
SELECT release_id,'CN-51-01',100,'ACTIVE' FROM aoo_game_release
 WHERE release_id IN (1003026120801,2003026120801);
INSERT INTO aoo_compiled_room_create_index(
 game_id,region_code,play_version,index_generation,release_id,
 component_chain,rule_validator,ui_schema,lookup_hash,bundle_hash,lifecycle_state)
SELECT game_id,'CN-51-01',play_version,
 CASE game_id WHEN 1001 THEN 2026120801 WHEN 2001 THEN 2026120802 END,
 release_id,JSON_ARRAY(),JSON_OBJECT(),JSON_OBJECT(),
 SHA2(CONCAT('XML_PUBLICATION_IDENTITY:',release_id,':CN-51-01'),256),bundle_hash,'STAGED'
 FROM aoo_game_release WHERE release_id IN (1003026120801,2003026120801);
COMMIT;
