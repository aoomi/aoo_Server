# frozen_string_literal: true

require "find"
require_relative "wss_bindings"

# Retire a request only within the supported client release pair. Keep its
# historical ledger row as the immutable predecessor.
module ProtocolRetirements
  class Invalid < StandardError; end
  module_function

  def check(ok, message)
    raise Invalid, message unless ok
  end

  def pinned(root, ref)
    path = WssBindings.file(root, ref.fetch("path"))
    check(WssBindings.digest(path) == ref.fetch("sha256"), "changed evidence: #{ref['path']}")
    path
  end

  def read(root, ref)
    WssBindings.json(pinned(root,ref))
  end

  def unique(rows, criteria)
    matches = rows.select { |r| criteria.all? { |k,v| r[k] == v } }
    check(matches.one?, "missing or ambiguous evidence: #{criteria.values.join(' ')}")
    matches.first
  end

  def scan(root, pattern = nil)
    check(File.directory?(root) && File.realpath(root) == root, "missing frozen input")
    files, hits = {}, []
    Find.find(root) do |path|
      check(!File.symlink?(path), "indirect source or web file")
      next unless File.file?(path)
      bytes=File.binread(path)
      files[path.delete_prefix(root+"/")] = Digest::SHA256.hexdigest(bytes)
      bytes.scan(pattern) { |m| hits << m.downcase } if pattern
    end
    [files,hits.uniq]
  end

  def inspect_pair(server, archive, batch, approval, tokens)
    pair = read(archive,batch.fetch("packagePair"))
    reports = read(archive,batch.fetch("compiled"))
    source = read(archive,batch.fetch("source"))
    surfaces=approval.fetch("surfaces")
    check(pair.keys.sort==%w[candidate reference] && surfaces.keys.sort==pair.keys.sort && reports.size==2 &&
          source.fetch("pinnedClient")==approval.fetch("clientCommit"), "wrong supported client set")
    pattern = Regexp.union(tokens.map { |t| /\b#{Regexp.escape(t)}\b/in }) unless tokens.empty?
    blocked, accepted = [], []
    surfaces.each do |role,surface|
      binding = pair.fetch(role)
      source_sha,web_sha=surface.values_at("sourceSha256","webSha256")
      check(binding.values_at("commit","creatorInputsSha256","webSha256")==[approval["clientCommit"],source_sha,web_sha],"unapproved release pair")
      build=read(archive,batch.fetch("builds").fetch(role))
      web=build.fetch("webRoot")
      manifest=build.fetch("fileManifest")
      source_mf=File.join(File.dirname(manifest),"source-hashes.json")
      root=File.join(File.dirname(manifest),"source")
      check([web,root,manifest,source_mf].all? { |p| File.realpath(p).start_with?(archive+"/") } &&
            build.fetch("commit")==approval["clientCommit"] && build.fetch("sourceFrozen") && build.fetch("checks").fetch("macOutput")=="PASS" &&
            web==binding.fetch("web") && WssBindings.digest(manifest)==web_sha && WssBindings.digest(source_mf)==source_sha,"unbound build")
      web_files,events=scan(web,pattern)
      blocked.concat(events)
      inputs=WssBindings.json(source_mf)
      check(web_files==WssBindings.json(manifest) && web_files.size==binding.fetch("files") &&
            web_files.key?("index.html") && web_files.key?("src/chunks/bundle.js") && inputs.size==binding.fetch("creatorInputs"),"incomplete build")
      assets,hits=scan(File.join(root,"assets"),pattern)
      blocked.concat(hits)
      wanted=inputs.select { |k,_| k.start_with?("assets/") }.transform_keys { |k| k.delete_prefix("assets/") }
      check(assets==wanted && (role!="reference" || assets.size==source.fetch("readTrackedAssetsIncludingBinary")),"different frozen assets")
      inputs.each do |name,sha|
        check(WssBindings.digest(WssBindings.file(root,name))==sha,"different Creator input") unless name.start_with?("assets/")
      end
      binding.fetch("macSceneBinding").fetch("scenes").each do |name, values|
        rel=name.delete_prefix("assets/")
        check(assets.fetch(rel)==values.fetch("macSha256"),"different scene binding")
        assets[rel]=values.fetch("gitSha256")
      end
      r=unique(reports, "web"=>web_sha,"manifest"=>web_sha)
      check(r.fetch("inspected")==web_files.keys.count { |f| /\.(js|json|html|xml|txt|map)$/i.match?(f) },"incomplete web observations")
      r["verifiedWebRoot"] = web
      accepted << [assets,web_files,web_sha]
    end
    check(accepted.map { |_,files,_| files }.uniq.size==2,"two independent client outputs required")
    client=File.expand_path("../Client",server)
    actual=scan(File.join(client,"assets")).first
    sides=accepted.select { |files,_| files==actual }
    check(!sides.empty?,"current Client/assets differs from both approved variants")
    stage=File.join(client,"build/web-desktop")
    if File.directory?(stage)
      compiled=scan(stage).first
      sides = sides.select { |_,web,_| web==compiled }
      check(!sides.empty?,"staged web does not match source")
    end
    [source,reports,blocked.uniq,sides.map(&:last)]
  end

  # Selection uses the independently rebuilt archive corresponding to the actual
  # Client assets. If the staged web exists its complete manifest must match too.
  def supported_web(root, directory)
    registry = WssBindings.json(WssBindings.file(root,File.join(directory,"lifecycle/registry.json").delete_prefix(root+"/")))
    approval = read(root,{"path"=>File.join(directory,"lifecycle/authorization.json").delete_prefix(root+"/"),
                          "sha256"=>registry.fetch("authorizationSha256")})
    _, _, _, matches = inspect_pair(root,File.realpath(registry.fetch("archiveRoot")),registry,approval,[])
    check(matches.one?, "ambiguous client surface for WSS evidence")
    [matches.first,approval.fetch("surfaces").transform_values { |surface| surface.fetch("webSha256") }]
  rescue Invalid, KeyError, TypeError, SystemCallError, JSON::ParserError => e
    raise WssBindings::Invalid, e.message
  end

  def check_inactive_body(archive, normal, source, report, action)
    raw=read(archive,normal.fetch("observations"))
    check(raw.size==2, "incomplete normal entry proof")
    probe=unique(raw, "web"=>report.fetch("web"))
    token=action.split(".").last
    check(!source.fetch("matches").fetch(token).empty? && !report.fetch("scan").fetch(token).empty? &&
          report.fetch("events").any? { |e| e["kind"]=="wire" && e.fetch("args").first==action },
          "missing conditional-body positive control")
    case normal.fetch("kind")
    when "MISSING_FORM"
      attempts=probe.fetch("oldAttempts")
      controls=probe.fetch("positiveControl")
      check(probe.fetch("oldForm")==normal.fetch("form") && !attempts.empty? &&
            attempts.all? { |r| r.fetch("present")==false } && controls.any? { |r| r.fetch("present")==true },
            "form can open or control failed")
      (attempts+controls).each do |lookup|
        bundle=lookup.fetch("bundle")
        check(/\A[[:alnum:]_-]+\z/.match?(bundle), "invalid registered bundle")
        config=File.join(report.fetch("verifiedWebRoot"),"assets",bundle,"config.json")
        manifest=probe.fetch("paths").fetch(bundle)
        check(WssBindings.digest(config)==manifest.fetch("sha256"), "different native form asset index")
        entries=WssBindings.json(config).fetch("paths").values.map(&:first).uniq
        check(entries.size==manifest.fetch("indexed") && entries.include?(lookup.fetch("asset"))==lookup.fetch("present"),
              "native prefab result differs from supported web")
      end
    when "UNBOUND_METHOD"
      buttons=probe.fetch(normal.fetch("boundControlsField"))
      calls=probe.fetch(normal.fetch("requestsField"))
      check(!buttons.empty? && buttons.uniq==buttons && !calls.empty? && !calls.include?(action) &&
            !probe.fetch(normal.fetch("localEventsField")).empty?, "normal controls can request retired method")
    else
      raise Invalid, "unknown inactive-body proof"
    end
  end

  def retire(root,dir,archive,item,source,reports,blocked,observation,registry_sha)
    id,action=item.values_at("id","action")
    token=action.split(".").last
    normal=item["normalProof"]
    check(normal || (!blocked.include?(token.downcase) && source.fetch("matches").fetch(token).empty?), "source still references #{action}")
    check(observation.fetch("verdict")=="UNREACHABLE" && !observation.fetch("evidence").empty?,"no reviewed unreachable path for #{action}")
    finite = read(archive,item.fetch("finiteCalls"))
    business=finite.fetch("businessSites")
    joined=finite.fetch("compatibility")
    check(!business.empty? && !joined.empty? && joined.all? { |c| c.key?("value") ? c["value"] != action : !c.fetch("uninstantiated").empty? },"action reachable through constructed request")
    callers=business.select { |site| site.fetch("values").include?(action) }
    allowed=normal && normal["dormantCaller"]
    check(callers.all? { |site| allowed && site.values_at("file","method")==allowed.values_at("file","method") },
          "action still has a current compiled request caller")
    check(item.fetch("proofs").any? { |r| r.slice("path","sha256")==item.fetch("finiteCalls") },"finite call inventory outside row evidence")
    if normal
      check(item.fetch("proofs").any? { |r| r.slice("path","sha256")==normal.fetch("observations") },"entry probe outside row evidence")
    end
    check(observation.fetch("alternative")==item.fetch("impact"), "wrong scope of preserved behavior")
    check(observation.fetch("evidence").size == item.fetch("proofs").size, "incomplete row evidence")
    item.fetch("proofs").zip(observation.fetch("evidence")).each do |ref,path|
      check(ref.fetch("name")==path,"different independently reviewed input")
      pinned(archive,ref)
    end
    preserved=item.fetch("preserved")
    reports.each do |r|
      check(r.fetch("selected").count { |x| x.values_at("id","action")==[id,action] }==1, "wrong client action")
      if normal
        check_inactive_body(archive,normal,source,r,action)
      else
        check(r.fetch("scan").fetch(token).empty? && r.fetch("events").none? { |e| e["kind"]=="wire" && e.fetch("args").first==action },
              "current client can send #{action}")
      end
      events = r.fetch("events")
      if preserved.key?("observations")
        observed=unique(read(archive,preserved.fetch("observations")), "web"=>r.fetch("web"))
        events=observed.fetch("events")
      end
      check(events.include?(preserved.fetch("event")), "preserved client action not observed for #{id}")
    end
    check(%w[CURRENT_ENTRY LEGACY_ONLY].include?(item.fetch("disposition")) && !item.fetch("impact").empty?,"missing scope of retirement")
    assembly=preserved.fetch("assembly")
    file=pinned(root,assembly)
    marker=assembly.fetch("marker")
    check(!marker.empty? && File.binread(file).include?(marker.b),"missing preserved production route")
    prior=item.fetch("predecessor")
    check(prior.values_at("id","legacyProtocol")==[id,action],"wrong historical predecessor")
    folder=File.join(dir,"lifecycle").delete_prefix(root+"/")
    {"id"=>id,"legacyProtocol"=>action,"businessDomain"=>item.fetch("domain"),"newEntry"=>"RETIRED #{action}",
     "status"=>"deprecated","reason"=>item.fetch("impact"),"retirementSha256"=>registry_sha,
     "assemblyMarker"=>marker,"evidence"=>[folder+"/authorization.json",folder+"/registry.json",assembly.fetch("path")]}
  end

  def load(root, dir, baseline, bindings = {})
    file=File.join(dir,"lifecycle/registry.json")
    return {} unless File.file?(file)
    registry=WssBindings.json(file)
    policy=read(root,{"path"=>File.join(dir,"lifecycle/authorization.json").delete_prefix(root+"/"),
                      "sha256"=>registry.fetch("authorizationSha256")})
    check(policy.fetch("decision")=="END_OLD_CLIENT_SUPPORT_KEEP_CURRENT_FEATURES" && !policy.fetch("authority").empty? &&
          policy.fetch("preserveHistory")==true && policy.fetch("baselineSha256")==Digest::SHA256.hexdigest(baseline.join("\n")+"\n"),
          "different authorization or historical inventory")
    items=registry.fetch("retirements")
    return {} if items.empty?
    archive=File.realpath(registry.fetch("archiveRoot"))
    archive_ledger = read(archive,registry.fetch("historicalLedger"))
    check(registry.fetch("historicalLedger").fetch("sha256")==policy.fetch("historicalLedgerSha256") &&
          archive_ledger.fetch("baselineSha256")==policy.fetch("baselineSha256") &&
          archive_ledger.fetch("rows").map { |x| x.fetch("legacyProtocol") }==baseline, "different historical ledger")
    source,reports,blocked=inspect_pair(root,archive,registry,policy,items.map { |r| r.fetch("action").split(".").last })
    review=read(archive,registry.fetch("reachability"))
    check(review.fetch("client")==policy.fetch("clientCommit") && review.fetch("web").sort==reports.map { |r| r.fetch("web") }.sort,
          "reachability evidence for a different release pair")
    check(registry.fetch("reachability").fetch("sha256")==policy.fetch("reachabilitySha256") &&
          registry.fetch("compiled").fetch("sha256")==policy.fetch("compiledSha256") &&
          registry.fetch("source").fetch("sha256")==policy.fetch("sourceReportSha256"), "different decision evidence")
    registry_sha=WssBindings.digest(file)
    items.each_with_object({}) do |r,found|
      id,action=r.values_at("id","action")
      i=baseline.index(action)
      check(i && baseline.count(action)==1 && id==format("R63-%03d",i+1) && !found.key?(action) && !bindings.key?(action),
            "conflicting lifecycle identity: #{id}")
      check(archive_ledger.fetch("rows").fetch(i) == r.fetch("predecessor"), "different historical predecessor")
      decision=unique(policy.fetch("actions"), "id"=>id,"action"=>action)
      check(decision.fetch("decision")=="RETIRE_IF_UNUSED","protected action: #{id}")
      obs=unique(review.fetch("rows"), "id"=>id,"action"=>action)
      check(obs.fetch("scope")==review.fetch("scope"),"row outside reviewed release scope")
      review_dir = File.dirname(File.join(archive, registry.fetch("reachability").fetch("path")))
      r.fetch("proofs").each do |ref|
        check(File.expand_path(ref.fetch("name"),review_dir)==File.join(archive,ref.fetch("path")), "substituted row evidence")
      end
      resolved=retire(root,dir,archive,r,source,reports,blocked,obs,registry_sha)
      found[action]={"predecessor"=>r.fetch("predecessor"),"row"=>resolved}
    end
  rescue WssBindings::Invalid, KeyError, TypeError, ArgumentError, SystemCallError, JSON::ParserError => e
    raise Invalid, "invalid lifecycle evidence: #{e.message}"
  end
end
