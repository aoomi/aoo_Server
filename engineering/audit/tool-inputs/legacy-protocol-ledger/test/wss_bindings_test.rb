# frozen_string_literal: true

require "fileutils"
require "minitest/autorun"
require_relative "../wss_bindings"

# Entirely synthetic repo. Both real Ruby entry points operate only in its tmpdir.
class WssBindingsTest < Minitest::Test
  TOOL = "engineering/audit/tool-inputs/legacy-protocol-ledger"
  TYPE = "com.aoo.bcg.gateway.GatewayWebSocketFrameHandler"
  ACTION = "club.CFixtureRecord"
  MSG = "club.dispatch"

  def setup
    @root = Dir.mktmpdir("ledger-test-")
    @dir = File.join(@root, TOOL)
    FileUtils.mkdir_p(@dir)
    Dir.glob(File.join(__dir__, "..", "*.{rb,java}")).each { |p| FileUtils.cp(p, @dir) }
    @classes = File.join(@root, "classes")
    FileUtils.mkdir_p(@classes)
    assert system("javac", "--release", "25", "-proc:none", "-d", @classes, File.join(@dir, "WssSourceProof.java"))
    @pins = {}
    prod(WssBindings::SCHEMA, JSON.generate("messages" => [{"msgId" => MSG, "transport" => "WSS", "direction" => "client_to_server", "kind" => "req"}]))
    prod(WssBindings::SPI, "example.Provider\n")
    java("example.Provider", "class Provider { Runtime create(int a,int b,int c,int d,int e) { return new Runtime(a,b,c,new Dispatcher()); } }")
    java("example.Dispatcher", <<~JAVA)
      class Dispatcher {
        Object dispatch(String action) {
          return switch (action) { case "#{ACTION}" -> records.read(); default -> missing(); };
        }
      }
    JAVA
    java("example.Journal", "class Journal { void store() { db.append(); } }")
    java("example.Finish", "class Finish { void commit() { journal.store(); } }")
    java(TYPE, "class GatewayWebSocketFrameHandler { void channelRead0() { nonRoom.dispatch(action); } }")
    @spec = {"id" => "R63-001", "legacyProtocol" => ACTION, "businessDomain" => "Fixture", "msgId" => MSG,
      "slot" => "new Dispatcher()", "selector" => {"owner" => "example.Dispatcher", "method" => "dispatch", "form" => "switch",
        "key" => "action", "expression" => "records.read()"}, "producer" => [call("example.Finish", "commit", "journal.store()"), call("example.Journal", "store", "db.append()")],
      "reader" => [call(TYPE, "channelRead0", "nonRoom.dispatch(action)"), call("example.Dispatcher", "dispatch", "records.read()")]}
    id = @spec.slice("id", "msgId", "legacyProtocol")
    @expected = id.merge("cases" => [{"request" => {"fixture" => 43}, "produced" => {"score" => -3}, "response" => {"result" => -3}}])
    @observed = @expected.merge("provider" => "example.Provider", "slot" => @spec["slot"], "status" => "PASSED",
      "producer" => ["example.Finish.commit", "example.Journal.store"], "reader" => ["#{TYPE}.channelRead0", "example.Dispatcher.dispatch"])
  end

  def teardown
    FileUtils.remove_entry(@root)
  end

  def write(relative, bytes)
    path = File.join(@root, relative)
    FileUtils.mkdir_p(File.dirname(path))
    File.binwrite(path, bytes)
    path
  end

  def prod(relative, body)
    @pins[relative] = WssBindings.digest(write(relative, body))
  end

  def java(type, body)
    parts = type.split(".")
    prod("modules/synthetic/src/main/java/#{parts.join('/')}.java", "package #{parts[0...-1].join('.')};\n#{body}")
  end

  def call(owner, method, expression)
    {"owner" => owner, "method" => method, "call" => expression}
  end

  def bind
    @observed["sourceSha256"] = @pins.dup
    {"contract" => @expected, "observation" => @observed}.each do |key, record|
      path = "owner-evidence/#{key}.json"
      @spec[key] = {"path" => path, "sha256" => WssBindings.digest(write(path, JSON.generate([record]))), "keys" => [0]}
    end
    @binding = write("#{TOOL}/wss-bindings/R63-001.json", JSON.pretty_generate(@spec))
  end

  def verify
    WssBindings::Binding.new(@root, @spec, @binding).verify(@classes)
  end

  def test_original_writer_and_verifier_and_removed_binding
    bind
    # Fill out the existing count contract using unrelated synthetic commands.
    protocols = [ACTION] + (1..282).map { |n| "zzz.fixture#{n}" }
    write("old/calls.js", protocols.map { |a| "SendPack('#{a}')" }.join("\n"))
    base = "modules/infrastructure/Gateway/src/main/java/com/aoo/bcg/gateway/"
    write(base + "GameWebSocketRouter.java", "class GameWebSocketRouter {}")
    write(base + "UnifiedGameRuntime.java", "class UnifiedGameRuntime { GameWebSocketRouter router; }")
    env = {"LEGACY_CLIENT_ROOT" => File.join(@root, "old")}
    out, status = Open3.capture2e(env, "ruby", File.join(@dir, "build_ledger.rb"))
    assert status.success?, out
    ledger = File.join(@dir, "ledger.json")
    data = JSON.parse(File.read(ledger))
    assert_equal "WSS /api/v1/gateway/ws#club.dispatch/#{ACTION}", data.fetch("rows").first["newEntry"]
    out, status = Open3.capture2e("ruby", File.join(@dir, "verify_ledger.rb"))
    assert status.success?, out
    data["rows"].first["businessDomain"] = "other"
    File.write(ledger, JSON.generate(data))
    out, status = Open3.capture2e("ruby", File.join(@dir, "verify_ledger.rb"))
    refute status.success?
    assert_includes out, "verified WSS binding differs"
    preserved = File.binread(ledger)
    list = File.join(@dir, "legacy_protocols.txt")
    original_list = File.binread(list)
    writer = File.join(@dir, "build_ledger.rb")
    out, status = Open3.capture2e(env, "ruby", writer)
    refute status.success?, out
    assert_equal "EXISTING_OUTPUT_DIFFERS", JSON.parse(out)["status"]
    assert_equal preserved, File.binread(ledger)
    proposal = File.join(@root, "new.json")
    out, status = Open3.capture2e(env, "ruby", writer, "--output", proposal)
    assert status.success?, out
    assert_equal preserved, File.binread(ledger)
    out, status = Open3.capture2e({"R63_LEDGER" => proposal}, "ruby", File.join(@dir, "verify_ledger.rb"))
    assert status.success?, out
    identity = File.stat(proposal)
    out, status = Open3.capture2e(env, "ruby", writer, "--output", proposal)
    assert status.success?, out
    assert_equal [identity.ino, identity.mtime], [File.stat(proposal).ino, File.mtime(proposal)]

    File.unlink(@binding)
    missing = File.join(@root, "missing.json")
    out, status = Open3.capture2e(env, "ruby", writer, "--output", missing)
    refute status.success?, out
    report = JSON.parse(out)
    assert_equal "PENDING_BUSINESS_BINDINGS", report.fetch("status")
    assert_equal [{"id" => "R63-001", "legacyProtocol" => ACTION}], report.fetch("pending")
    refute File.exist?(missing)
    assert_equal original_list, File.binread(list)
    assert_equal preserved, File.binread(ledger)
    out, status = Open3.capture2e("ruby", File.join(@dir, "verify_ledger.rb"))
    refute status.success?
    assert_includes out, "unregistered WSS mapping"
  end

  def test_factory_chain_to_instantiated_dispatcher
    java("example.Provider", "class Provider { Runtime create(int a,int b,int c,int d,int e) { return new Runtime(a,b,c,Factory.route()); } }")
    java("example.Factory", "class Factory { static Dispatcher route(){ return new Dispatcher(); } }")
    @spec["factories"] = ["example.Factory"]
    @spec["slot"] = @observed["slot"] = "Factory.route()"
    bind
    assert_equal ACTION, verify.fetch("legacyProtocol")
    java("example.Factory", "class Factory { static Dispatcher route(){ return new Unrelated(); } }")
    bind
    assert_match(/unassembled reader/, assert_raises(WssBindings::Invalid) { verify }.message)
  end

  def test_single_action_decorator_and_inner_dispatcher
    java("example.Provider", "class Provider { Runtime create(int a,int b,int c,int d,int e) { return new Runtime(a,b,c,Factory.route(new Dispatcher())); } }")
    decorator = <<~JAVA
      class Factory {
        static Dispatcher route(Dispatcher next) {
          return (identity,frame) -> {
            if (!"club.dispatch".equals(frame.msgId()) || !"local.action".equals(frame.body().get("action")))
              return next.dispatch(identity, frame);
            return records.local();
          };
        }
      }
    JAVA
    java("example.Factory", decorator)
    @spec["factories"] = ["example.Factory"]
    @spec["slot"] = @observed["slot"] = "Factory.route(new Dispatcher())"
    bind
    assert_equal ACTION, verify.fetch("legacyProtocol")
    java("example.Factory", decorator.sub("local.action", ACTION))
    bind
    assert_match(/outer dispatcher/, assert_raises(WssBindings::Invalid) { verify }.message)
    java("example.Factory", decorator.sub("dispatch(identity, frame)", "dispatch(identity, differentFrame)"))
    bind
    assert_match(/different forwarded frame/, assert_raises(WssBindings::Invalid) { verify }.message)
  end

  def test_rejects_stale_input_neighbor_and_incomplete_business
    bind
    path = @pins.keys.find { |name| name.end_with?("/Journal.java") }
    File.open(File.join(@root, path), "a") { |f| f.puts "// post-run change" }
    assert_match(/different production inputs/, assert_raises(WssBindings::Invalid) { verify }.message)
    @observed["id"] = "R63-002"
    bind
    assert_match(/different row/, assert_raises(WssBindings::Invalid) { verify }.message)
    @observed["id"] = @spec["id"]
    @observed["status"] = "PARTIAL"
    bind
    assert_match(/incomplete/, assert_raises(WssBindings::Invalid) { verify }.message)
    @observed["status"] = "PASSED"
    @observed["cases"] = []
    bind
    assert_match(/facts differ/, assert_raises(WssBindings::Invalid) { verify }.message)
  end

  def test_unrelated_calls_are_not_a_producer_chain
    java("example.Finish", "class Finish { void commit() { unrelated.roll(); } }")
    @spec["producer"].first["call"] = "unrelated.roll()"
    bind
    assert_match(/production call/, assert_raises(WssBindings::Invalid) { verify }.message)
  end

  def test_set_membership_and_current_request
    java("example.Dispatcher", <<~JAVA)
      class Dispatcher {
        static final Set<String> ACTIONS = Set.of("#{ACTION}");
        Object dispatch(Frame frame) {
          if (!frame.msgId().equals("#{MSG}") || !(frame.body().get("action") instanceof String action)
              || !ACTIONS.contains(action)) return next.dispatch(frame);
          return records.read();
        }
      }
    JAVA
    @spec["selector"].merge!("form" => "set", "key" => "ACTIONS", "expression" => "ACTIONS.contains(action)")
    bind
    assert_equal ACTION, verify["legacyProtocol"]
    @spec["selector"]["expression"] = "ACTIONS.contains(other)"
    bind
    assert_raises(WssBindings::Invalid) { verify }
  end

  def test_rejects_comment_only_call_and_wrong_switch_target
    java("example.Journal", "class Journal { void store() { /* db.append(); */ } }")
    bind
    assert_match(/production call/, assert_raises(WssBindings::Invalid) { verify }.message)
    java("example.Journal", "class Journal { void store() { db.append(); } }")
    @spec["selector"]["expression"] = "records.count()"
    bind
    assert_match(/action switch/, assert_raises(WssBindings::Invalid) { verify }.message)
  end
end
