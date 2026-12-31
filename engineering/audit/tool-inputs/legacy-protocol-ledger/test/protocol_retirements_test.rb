# frozen_string_literal: true
require 'minitest/autorun'
require 'fileutils'
require 'tmpdir'
require_relative '../protocol_retirements'

class ProtocolRetirementsTest < Minitest::Test
  def save(path, value)
    FileUtils.mkdir_p(File.dirname(path))
    File.binwrite(path, value.is_a?(String) ? value : JSON.generate(value))
    Digest::SHA256.file(path).hexdigest
  end

  def doc(name, content)
    {"path"=>name,"sha256"=>save(File.join(@archive,name),content)}
  end

  def setup
    @tmp=File.realpath(Dir.mktmpdir)
    @root=File.join(@tmp,'Server')
    @dir=File.join(@root,'engineering/audit/tool-inputs/legacy-protocol-ledger')
    @archive=File.join(@tmp,'archive')
    @baseline=['a.OldRecord','a.LiveRecord']+(1..281).map { |n| "z.request#{n}" }
    @policy={"decision"=>"END_OLD_CLIENT_SUPPORT_KEEP_CURRENT_FEATURES","authority"=>"synthetic fixture only","preserveHistory"=>true,
      "baselineSha256"=>Digest::SHA256.hexdigest(@baseline.join("\n")+"\n"),"clientCommit"=>"t"*40,
      "surfaces"=>{},"actions"=>[{"id"=>"R63-001","action"=>"a.OldRecord","decision"=>"RETIRE_IF_UNUSED"},
                                 {"id"=>"R63-002","action"=>"a.LiveRecord","decision"=>"KEEP"}]}
    @event={"kind"=>"http","args"=>["/history"]}
    @entry={"id"=>"R63-001","action"=>"a.OldRecord","disposition"=>"CURRENT_ENTRY","impact"=>"fixture old query retired",
            "domain"=>"history","predecessor"=>{"id"=>"R63-001","legacyProtocol"=>"a.OldRecord","status"=>"replaced"}}
    src='modules/fixture/src/main/java/History.java'
    @entry['preserved']={"event"=>@event,"assembly"=>{"path"=>src,"sha256"=>save(File.join(@root,src),'class History { }'),"marker"=>"class History"}}
    @registry={"archiveRoot"=>@archive,"builds"=>{},"retirements"=>[@entry]}
    pairs={}
    probe=[]
    %w[reference candidate].each do |role|
      folder=File.join(@archive,role)
      web=File.join(folder,'web')
      content='client implementation '+role
      files={"index.html"=>save(File.join(web,'index.html'),role),"src/chunks/bundle.js"=>save(File.join(web,'src/chunks/bundle.js'),content)}
      mf=File.join(folder,'files.json')
      websha=save(mf,files)
      sources={"assets/source.ts"=>save(File.join(folder,'source/assets/source.ts'),content)}
      srcsha=save(File.join(folder,'source-hashes.json'),sources)
      @policy['surfaces'][role]={"webSha256"=>websha,"sourceSha256"=>srcsha}
      pairs[role]={"commit"=>@policy['clientCommit'],"creatorInputsSha256"=>srcsha,"webSha256"=>websha,"files"=>2,
                   "creatorInputs"=>1,"web"=>web,"macSceneBinding"=>{"scenes"=>{}}}
      @registry['builds'][role]=doc("build-#{role}.json",{"commit"=>@policy['clientCommit'],"sourceFrozen"=>true,"checks"=>{"macOutput"=>"PASS"},
                      "webRoot"=>web,"fileManifest"=>mf})
      probe << {"web"=>websha,"manifest"=>websha,"inspected"=>2,"scan"=>{"OldRecord"=>[]},"selected"=>[@entry.slice("id","action")],"events"=>[@event]}
      save(File.join(@tmp,'Client/assets/source.ts'),content) if role=='candidate'
    end
    old=@baseline.each_with_index.map { |a,i| {"id"=>format("R63-%03d",i+1),"legacyProtocol"=>a,"status"=>"replaced"} }
    @registry["historicalLedger"]=doc("history.json",{"baselineSha256"=>@policy["baselineSha256"],"rows"=>old})
    @policy["historicalLedgerSha256"]=@registry["historicalLedger"]["sha256"]
    @entry["proofs"]=[doc("fixture-graph.txt",{"businessSites"=>[{"values"=>["a.NewRoute"]}],"compatibility"=>[{"value"=>"a.OtherAction"}]}).merge("name"=>"fixture-graph.txt")]
    @entry['finiteCalls']=@entry['proofs'][0].slice("path","sha256")
    @registry['packagePair']=doc('pair.json',pairs)
    @registry['compiled']=doc('compiled.json',probe)
    @registry['source']=doc('source.json',{"pinnedClient"=>@policy['clientCommit'],"readTrackedAssetsIncludingBinary"=>1,"matches"=>{"OldRecord"=>[]}})
    @registry['reachability']=doc('review.json',{"client"=>@policy["clientCommit"],"web"=>probe.map { |r| r["web"] },
                          "scope"=>"fixture only","rows"=>[{"id"=>"R63-001","action"=>"a.OldRecord","scope"=>"fixture only","verdict"=>"UNREACHABLE","alternative"=>@entry["impact"],"evidence"=>["fixture-graph.txt"]}]})
  end

  def receipt
    @policy['reachabilitySha256']=@registry['reachability']['sha256']
    @policy['compiledSha256']=@registry['compiled']['sha256']
    @policy['sourceReportSha256']=@registry['source']['sha256']
    @registry['authorizationSha256']=save(File.join(@dir,'lifecycle/authorization.json'),@policy)
    save(File.join(@dir,'lifecycle/registry.json'),@registry)
    ProtocolRetirements.load(@root,@dir,@baseline)
  end

  def teardown
    FileUtils.remove_entry(@tmp)
  end

  def test_retire_one_and_preserve_historical_image
    result=receipt.fetch('a.OldRecord')
    assert_equal 'deprecated',result.fetch('row').fetch('status')
    assert_equal 'replaced',result.fetch('predecessor').fetch('status')
    assert_equal @entry['predecessor'],result['predecessor']
    assert_equal result,receipt['a.OldRecord']
  end

  def test_unapproved_action_is_rejected
    @policy['actions'][0]['decision']='KEEP'
    assert_match(/protected/,assert_raises(ProtocolRetirements::Invalid){receipt}.message)
  end

  def test_drift_in_web_is_rejected
    save(File.join(@archive,'reference/web/index.html'),'different')
    assert_match(/incomplete build/,assert_raises(ProtocolRetirements::Invalid){receipt}.message)
  end

  def test_drift_in_current_client_is_rejected
    save(File.join(@tmp,'Client/assets/extra.ts'),'unexpected')
    assert_match(/approved variants/,assert_raises(ProtocolRetirements::Invalid){receipt}.message)
  end

  def test_different_preserved_action_is_rejected
    @entry['preserved']['event']={"kind"=>"http","args"=>["/unseen"]}
    assert_match(/not observed/,assert_raises(ProtocolRetirements::Invalid){receipt}.message)
  end

  def test_different_source_observation_is_rejected
    save(File.join(@archive,'review.json'),{})
    assert_match(/changed evidence/,assert_raises(ProtocolRetirements::Invalid){receipt}.message)
  end

  def test_predecessor_for_another_protocol_is_rejected
    @entry['predecessor']['legacyProtocol']='a.LiveRecord'
    assert_match(/predecessor/,assert_raises(ProtocolRetirements::Invalid){receipt}.message)
  end
end
