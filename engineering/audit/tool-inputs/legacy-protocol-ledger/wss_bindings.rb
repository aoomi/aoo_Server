# frozen_string_literal: true

require "digest"
require "json"
require "open3"
require "tmpdir"

# Optional per-row mappings are read by both existing ledger entry points.
# Source pins come from the business run. Specifying a digest in this file
# cannot substitute for producing the corresponding field on that run.
module WssBindings
  class Invalid < StandardError; end
  class UniqueKeys < Hash
    def []=(key, value)
      raise Invalid, "duplicate JSON key #{key}" if key?(key)
      super
    end
  end

  SPI = "modules/infrastructure/Bootstrap/src/main/resources/META-INF/services/com.aoo.bcg.gateway.GatewayRuntimeProvider"
  SCHEMA = "protocol/aoo-protocol-v2.json"
  FRAME = "com.aoo.bcg.gateway.GatewayWebSocketFrameHandler"
  TYPE = /\A[A-Za-z_]\w*(?:\.[A-Za-z_]\w*)+\z/
  module_function

  def json(path)
    JSON.parse(File.binread(path), object_class: UniqueKeys)
  end

  def digest(path)
    Digest::SHA256.file(path).hexdigest
  end

  def check(condition, message)
    raise Invalid, message unless condition
  end

  def file(root, relative)
    check(relative.is_a?(String) && relative.split("/", -1).none? { |s| ["", ".", ".."].include?(s) }, "invalid evidence path")
    full = File.join(root, relative)
    check(File.file?(full) && File.realpath(full) == full, "missing or indirect evidence: #{relative}")
    full
  end

  def load(root, directory, baseline, selections: nil)
    paths = Dir.glob(File.join(directory, "wss-bindings", "*.json")).sort
    return {} if paths.empty?
    Dir.mktmpdir("r63-wss-") do |classes|
      output, status = Open3.capture2e("javac", "--release", "25", "-proc:none", "-d", classes, File.join(directory, "WssSourceProof.java"))
      check(status.success?, "cannot compile WSS source reader: #{output}")
      web = nil
      paths.each_with_object({}) do |path, rows|
        begin
          spec = json(path)
          action = spec.fetch("legacyProtocol")
          id = spec.fetch("id")
          ix = baseline.index(action)
          check(ix && baseline.count(action) == 1 && id == format("R63-%03d", ix + 1) &&
            File.basename(path) == "#{id}.json", "wrong baseline identity")
          check(!rows.key?(action), "duplicate WSS binding")
          if spec.key?("profiles")
            require_relative "protocol_retirements"
            web ||= ProtocolRetirements.supported_web(root, directory)
            rows[action], selected = paired(root, spec, path, web, classes)
          else
            rows[action] = Binding.new(root, spec, path).verify(classes)
            selected = path
          end
          selections[id] = {"path"=>selected.delete_prefix(root+"/"),"sha256"=>digest(selected)} if selections
        rescue Invalid, SystemCallError, JSON::ParserError, KeyError, TypeError, IndexError, ArgumentError => e
          raise Invalid, "#{File.basename(path)}: #{e.message}"
        end
      end
    end
  end

  # The shared ledger pins both originals. The active source and web must
  # verify the same original. No fallback is attempted if its assembly fails.
  def paired(root, index, index_path, surface, classes)
    web, approved = surface
    fields = %w[id legacyProtocol msgId businessDomain]
    check(index.keys.sort == (fields + %w[schema profiles]).sort && index["schema"] == "source-paired-wss-v1",
          "unexpected paired binding format")
    profiles = index.fetch("profiles")
    check(profiles.keys.sort == %w[candidate reference], "incomplete source pair")
    check(profiles.transform_values { |p| p.fetch("webSha256") } == approved, "different authorized client pair")
    surfaces = approved.values
    check(surfaces.uniq.size == 2 && surfaces.all? { |s| /\A[0-9a-f]{64}\z/.match?(s) }, "duplicate or invalid client surface")
    selections = profiles.values.select { |p| p.fetch("webSha256") == web }
    check(selections.one?, "no unique binding for verified web")
    inputs = profiles.values.map do |profile|
      check(profile.keys.sort == %w[spec webSha256] && profile.fetch("spec").keys.sort == %w[path sha256], "unexpected profile input")
      ref = profile.fetch("spec")
      path = file(root, ref.fetch("path"))
      check(digest(path) == ref.fetch("sha256"), "different registered spec")
      spec = json(path)
      check(!spec.key?("profiles") && spec.values_at(*fields) == index.values_at(*fields), "different scoped action")
      [path,spec]
    end
    check(inputs.map(&:first).uniq.size == 2, "reused spec in both profiles")
    files = []
    inputs.each do |path,spec|
      files << path.delete_prefix(root+"/")
      %w[contract observation].each do |kind|
        evidence = spec.fetch(kind)
        check(digest(file(root,evidence.fetch("path"))) == evidence.fetch("sha256"), "different #{kind} in source pair")
        files << evidence.fetch("path")
      end
    end
    check(inputs.map { |_,spec| spec.fetch("observation").fetch("path") }.uniq.size == 2, "shared business observation")
    check(inputs.map { |_,spec| spec.fetch("observation").fetch("sha256") }.uniq.size == 2, "repeated observation digest")
    selected_path = file(root, selections.first.fetch("spec").fetch("path"))
    row = Binding.new(root, json(selected_path), selected_path).verify(classes)
    provider = row.fetch("evidence").last
    check(File.binread(file(root,provider)).include?(row.fetch("assemblyMarker")), "missing selected production assembly")
    row["evidence"] = [index_path.delete_prefix(root+"/"), *files.uniq.sort, provider]
    row["wssBinding"] = digest(index_path)
    [row,selected_path]
  end

  class Binding
    def initialize(root, spec, path)
      @root = File.realpath(root)
      @spec, @path, @sources = spec, path, {}
    end

    def source(relative)
      file = WssBindings.file(@root, relative)
      @sources[relative] ||= WssBindings.digest(file)
      file
    end

    def java(owner)
      WssBindings.check(TYPE.match?(owner), "invalid production owner")
      paths = Dir.glob(File.join(@root, "modules/**/src/main/java", owner.tr(".", "/") + ".java"))
      WssBindings.check(paths.one?, "missing or ambiguous production source #{owner}")
      source(paths.first.delete_prefix(@root + "/"))
    end

    def record(key)
      ref = @spec.fetch(key)
      path = WssBindings.file(@root, ref.fetch("path"))
      WssBindings.check(WssBindings.digest(path) == ref.fetch("sha256"), "#{key} evidence changed")
      keys = ref.fetch("keys", [])
      data = keys.reduce(WssBindings.json(path)) { |value, field| value.fetch(field) }
      WssBindings.check(data.values_at("id", "legacyProtocol", "msgId") == @spec.values_at("id", "legacyProtocol", "msgId"),
        "#{key} evidence belongs to a different row or request")
      data
    end

    def verify(classes)
      msg, action = @spec.values_at("msgId", "legacyProtocol")
      definitions = WssBindings.json(source(SCHEMA)).fetch("messages").select { |d| d["msgId"] == msg }
      WssBindings.check(definitions.size == 1 && definitions.first.values_at("transport", "direction", "kind") ==
        %w[WSS client_to_server req], "message is not a declared WSS request")
      providers = File.readlines(source(SPI)).map { |s| s.sub(/#.*/, "").strip }.reject(&:empty?)
      WssBindings.check(providers.one?, "ambiguous service provider")
      provider = providers.first
      selector = @spec.fetch("selector")
      args = ["selectors", java(selector.fetch("owner")), selector.fetch("owner"),
        selector.fetch("form"), selector.fetch("method"), selector.fetch("key"), action, selector.fetch("expression"), msg]
      provider_source = java(provider)
      expected = record("contract")
      actual = record("observation")
      WssBindings.check(@spec.fetch("contract").fetch("path") != @spec.fetch("observation").fetch("path"), "self-referenced readback")
      WssBindings.check(actual.fetch("status") == "PASSED", "business run incomplete")
      WssBindings.check(expected.fetch("cases").is_a?(Array) && !expected["cases"].empty? &&
        expected["cases"].all? { |c| c.is_a?(Hash) && %w[request produced response].all? { |k| c.key?(k) } } &&
        expected["cases"] == actual.fetch("cases"), "per-request business facts differ")
      # Every call is anchored to its exact class, method and normalized Java
      # invocation. The owner supplies the real producer/reader path evidence.
      calls = %w[producer reader].to_h do |role|
        route = @spec.fetch(role)
        WssBindings.check(route.is_a?(Array) && route.size >= 2, "#{role} has no production path")
        frames = route.each_with_index.map do |call, index|
          type, method, invocation = %w[owner method call].map { |key| call.fetch(key) }
          next_method = index + 1 < route.length ? route.fetch(index + 1).fetch("method") : ""
          args.concat([java(type), type, method, invocation, next_method])
          "#{type}.#{method}"
        end
        WssBindings.check(frames.uniq == frames && actual.fetch(role) == frames, "#{role} path differs from business evidence")
        [role, frames]
      end
      WssBindings.check(calls["reader"].first == "#{FRAME}.channelRead0" &&
        calls["reader"].include?("#{selector['owner']}.#{selector['method']}"), "WSS readback is missing the normal entry or selector")
      reader = @spec.fetch("reader")
      WssBindings.check(reader.size >= 2 && reader[1]["method"] == "dispatch", "missing actual non-room dispatcher")
      slot = ["slot-for", provider_source, provider, @spec.fetch("slot"), reader[1].fetch("owner"), msg, action]
      @spec.fetch("factories", []).each { |owner| slot.concat([java(owner), owner]) }
      WssBindings.check(calls["producer"].last != calls["reader"].last, "producer and reader are identical")
      WssBindings.check(actual.fetch("provider") == provider && actual.fetch("slot") == @spec.fetch("slot") &&
        actual.fetch("sourceSha256") == @sources, "different production inputs or provider in business evidence")
      [slot, args].each do |arguments|
        log, status = Open3.capture2e("java", "-cp", classes, "com.aoo.tools.ledger.WssSourceProof", *arguments)
        WssBindings.check(status.success?, "WSS production assembly differs: #{log.lines.first}")
      end
      provider_source = java(provider).delete_prefix(@root + "/")
      evidence = (@sources.keys - [provider_source]).sort + %w[contract observation].map { |k| @spec[k]["path"] }
      evidence.concat([@path.delete_prefix(@root + "/"), provider_source])
      {"id" => @spec.fetch("id"), "legacyProtocol" => action, "businessDomain" => @spec.fetch("businessDomain"),
       "newEntry" => "WSS /api/v1/gateway/ws##{msg}/#{action}", "status" => "replaced", "evidence" => evidence,
       "assemblyMarker" => "new Runtime(", "wssBinding" => WssBindings.digest(@path),
       "reason" => "按旧操作逐项核对 WSS 装配、业务来源及同输入读回"}
    end
  end
end
