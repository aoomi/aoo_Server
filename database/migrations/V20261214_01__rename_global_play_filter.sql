-- Display label only. Keep GLOBAL classification, slug, game mappings, and published rules.
UPDATE aoo_region
SET display_name = '公共玩法'
WHERE region_code = 'GLOBAL' AND region_type = 'GLOBAL'
  AND HEX(display_name) = 'E585A8E59BBD2FE585A8E79083';
