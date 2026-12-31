# frozen_string_literal: true

def target(protocol)
  namespace, command = protocol.split(".", 2)
  key = "#{namespace}.#{command}".downcase
  case key
  when /luckdraw/
    ["LuckDraw", "HTTP /api/v1/luck-draw/#{command}", "modules/social-ops/LuckDraw/src/main/java/com/aoo/bcg/luckdraw/LuckDrawHttpRoutes.java", "startLuckDraw"]
  when /task|sign|receive(?:share|list)/
    ["Activity", "HTTP /v1/activities/#{command}", "modules/social-ops/Activity/src/main/java/com/aoo/bcg/activity/ActivityHttpRoutes.java", "startActivity"]
  when /rank/
    ["Ranking", "HTTP /api/v1/ranking/#{command}", "modules/social-ops/Ranking/src/main/java/com/aoo/bcg/ranking/RankingAchievementHttpRoutes.java", "startRanking"]
  when /helproom|feedback|report/
    ["Support", "HTTP /api/v1/support/#{command}", "modules/social-ops/Support/src/main/java/com/aoo/bcg/support/SupportHttpRoutes.java", "startSupport"]
  when /location|address/
    ["Location", "HTTP /api/v1/location/#{command}", "modules/user-domain/Location/src/main/java/com/aoo/bcg/location/LocationHttpRoutes.java", "ExternalPlatformBootstrap"]
  when /playback|record/
    # The operation name supplies no route. Its verified per-action binding takes precedence.
    nil
  when /real.*auth|phone/
    ["Identity", "HTTP /api/v1/identity/#{command}", "modules/user-domain/IdentityVerification/src/main/java/com/aoo/bcg/identity/IdentityVerificationHttpRoutes.java", "startIdentityVerification"]
  when /playerinfo|changename|headimg/
    ["Profile", "HTTP /api/v1/profile/#{command}", "modules/user-domain/PlayerProfile/src/main/java/com/aoo/bcg/profile/PlayerProfileHttpRoutes.java", "startAccount"]
  when /exchange|prize|gift/
    ["Inventory", "HTTP /api/v1/inventory/#{command}", "modules/user-domain/Inventory/src/main/java/com/aoo/bcg/inventory/InventoryHttpRoutes.java", "startInventory"]
  when /club|union/
    ["Club", "HTTP /v1/clubs/legacy-operations/#{command}", "modules/social-ops/Club/src/main/java/com/aoo/bcg/club/ClubHttpRoutes.java", "startClub"]
  when /family/
    ["Social", "HTTP /api/v1/social/legacy-operations/#{command}", "modules/social-ops/Social/src/main/java/com/aoo/bcg/social/SocialHttpRoutes.java", "startSocial"]
  when /login|createrole|uuid/
    ["Account", "HTTP /api/v1/account/legacy-operations/#{command}", "modules/user-domain/Account/src/main/java/com/aoo/bcg/account/AccountHttpRoutes.java", "startAccount"]
  when /heartbeat/
    ["Gateway", "WSS /api/v1/gateway/ws#heartbeat/#{command}", "modules/infrastructure/Gateway/src/main/java/com/aoo/bcg/gateway/GatewayApplication.java", "WS_PATH"]
  else
    ["Room", "WSS /api/v1/gateway/ws#command/#{protocol}", "modules/infrastructure/Gateway/src/main/java/com/aoo/bcg/gateway/GameWebSocketRouter.java", "GameWebSocketRouter"]
  end
end

def legacy_row(protocol, index)
  mapping = target(protocol)
  return unless mapping

  domain, entry, evidence, assembly = mapping
  assembly_path = case assembly
                  when "GameWebSocketRouter" then "modules/infrastructure/Gateway/src/main/java/com/aoo/bcg/gateway/UnifiedGameRuntime.java"
                  when "WS_PATH" then "modules/infrastructure/Gateway/src/main/java/com/aoo/bcg/gateway/GatewayApplication.java"
                  when "ExternalPlatformBootstrap" then "modules/infrastructure/Bootstrap/src/main/java/com/aoo/bcg/bootstrap/ExternalPlatformBootstrap.java"
                  else "modules/infrastructure/Bootstrap/src/main/java/com/aoo/bcg/bootstrap/BootstrapAPP.java"
                  end
  {
    "id" => format("R63-%03d", index + 1), "legacyProtocol" => protocol,
    "businessDomain" => domain, "newEntry" => entry, "status" => "replaced",
    "evidence" => [evidence, assembly_path],
    "assemblyMarker" => assembly,
    "reason" => "旧 SendPack 由当前 #{domain} HTTP/WSS 生产入口承接；保留逐协议 operation 键以防合并时静默丢失"
  }
end

def pending_binding(protocol, index)
  {"id" => format("R63-%03d", index + 1), "legacyProtocol" => protocol}
end

def assembly_errors(root, row)
  evidence = row.fetch("evidence", [])
  errors = []
  evidence.each do |relative|
    errors << "#{row['id']}: evidence missing: #{relative}" unless File.file?(File.join(root, relative))
  end
  assembly = File.join(root, evidence.last.to_s)
  marker = row["assemblyMarker"].to_s
  unless File.file?(assembly) && File.read(assembly).include?(marker)
    errors << "#{row['id']}: no production assembly marker #{marker.inspect} in #{evidence.last}"
  end
  errors
end
