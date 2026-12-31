# frozen_string_literal: true

require 'digest'
require 'fileutils'
require 'json'
require 'minitest/autorun'
require 'open3'
require 'rbconfig'
require 'tmpdir'
require_relative '../current_reactor_inventory'

class CurrentReactorInventoryTest < Minitest::Test
  SIZE = 'engineering/audit/tool-inputs/audit_dependency_size_contribution.rb'
  STARTUP = 'engineering/benchmark/tool-inputs/measure_startup_class_memory_baseline.rb'
  COMPARE = 'engineering/audit/script-inputs/audit-unused27-artifact-comparison.rb'
  HELPER = 'engineering/audit/tool-inputs/current_reactor_inventory.rb'
  DEP = 'dependency-size-contribution.json'
  CLASSES = 'startup-class-memory-baseline.json'

  def put(relative, content)
    path = File.expand_path(relative, @root)
    FileUtils.mkdir_p(File.dirname(path))
    File.binwrite(path, content)
    path
  end

  def pom(dir, id, children = nil)
    packaging = children ? "<packaging>pom</packaging><modules>#{children.map { |m| "<module>#{m}</module>" }.join}</modules>" : ''
    put("#{dir}/pom.xml", "<project xmlns='http://maven.apache.org/POM/4.0.0'><artifactId>#{id}</artifactId>#{packaging}<dependencies><dependency><artifactId>sample-lib</artifactId></dependency></dependencies></project>")
  end

  def setup
    @tmp = Dir.mktmpdir('reactor-inventory-')
    @root = File.join(@tmp, 'Server')
    orig = File.expand_path('../../../..', __dir__)
    [SIZE, STARTUP, COMPARE, HELPER].each { |file| put(file, File.binread(File.join(orig, file))) }
    pom('.', 'sample', ['aoo', 'modules/group'])
    pom('aoo', 'tables')
    pom('modules/group', 'group', %w[game game/region])
    pom('modules/group/game', 'game')
    pom('modules/group/game/region', 'region')
    pom('modules/group/game/unlisted', 'retired')
    pom('server/Previous', 'old')
    put('server/Previous/src/Before.java', 'class Before {}')
    put('modules/group/game/unlisted/src/Retired.java', 'class Retired {}')
    put('modules/group/game/unlisted/target/retired-1.jar', 'retired')
    put('modules/group/game/src/main/java/ExampleGameProvider.java', 'class ExampleGameProvider {}')
    put('modules/group/game/region/src/Region.kt', 'class Region')
    put('aoo/table/Entry.java', 'class Entry {}')
    put('aoo/target/generated/Generated.java', 'class Generated {}')
    put('modules/group/game/target/test-classes/Unrelated.class', 'test')
    put('modules/group/game/target/classes/ExampleGameProvider.class', 'example')
    put('aoo/target/classes/Entry.class', 'table code')
    put('aoo/target/tables-1.jar', 'table archive')
    put('aoo/target/tables-1-sources.jar', 'sources')
    put('modules/group/game/target/maven-archiver/pom.properties', "artifactId=game\nversion=2.1\n")
    put('modules/group/game/target/game-2.1.jar', 'game archive')
    put('modules/group/game/target/game-1.0.jar', 'stale archive')
    @library = 'modules/group/game/target/runtime/lib/sample-lib-1.0.jar'
    put(@library, 'library')
    put('aoo/target/runtime/lib/sample-lib-1.0.jar', 'library')
    put('server/Previous/target/runtime/lib/inactive-1.jar', 'old')
    put('../Client/assets/example/a', 'asset')
    put('deploy/ops/Dockerfile', 'COPY --chown=aoo:aoo runtime/ /app/')
    put('build-only/audit/.keep', '')
  end

  def teardown
    FileUtils.remove_entry(@tmp)
  end

  def run_tool(tool, env = {})
    Open3.capture2e(env, RbConfig.ruby, File.join(@root, tool))
  end

  def read(report, current: true)
    JSON.parse(File.read(File.join(@root, 'build-only/audit', current ? 'current' : '.', report)))
  end

  def test_declared_reactor_nested_sources_and_materialized_outputs_only
    old = [DEP, CLASSES].map { |name| put("build-only/audit/#{name}", JSON.generate('original' => name)) }
    original_bytes = old.map { |p| File.binread(p) }
    out, status = run_tool(SIZE, 'AOO_ENFORCE_DEPENDENCY_SIZE_GATE' => '1')
    assert_equal 2, status.exitstatus, out
    dep = read(DEP)
    assert_equal 'current-reactor', dep.fetch('baselineKind')
    assert_equal %w[aoo modules/group/game modules/group/game/region], dep.fetch('reactorModules')
    assert_equal 1, dep.dig('summary', 'directArtifactIds')
    assert_equal 1, dep.dig('summary', 'resolvedJarsObserved')
    assert_equal 7, dep.dig('summary', 'resolvedJarBytes')
    assert_equal %w[aoo modules/group/game], dep.fetch('serverJars').first.fetch('consumers')
    assert_equal ['aoo/target/tables-1.jar', 'modules/group/game/target/game-2.1.jar'],
      dep.fetch('moduleArtifacts').map { |item| item.fetch('path') }
    assert_equal Digest::SHA256.hexdigest('table archive'), dep.fetch('moduleArtifacts').first.fetch('sha256')
    out, status = run_tool(STARTUP, 'AOO_ENFORCE_RUNTIME_BASELINE_GATE' => '1', 'AOO_RUNTIME_METRICS_JSON' => nil)
    assert_equal 2, status.exitstatus, out
    startup = read(CLASSES)
    assert_equal dep.fetch('reactorPomSha256'), startup.fetch('reactorPomSha256')
    assert_equal [3, 1, 3, 2, false], startup.fetch('summary').values_at('modules', 'providerSources', 'sourceClassFiles', 'compiledClassFiles', 'runtimeMetricsPresent')
    assert_equal ['modules/group/game/src/main/java/ExampleGameProvider.java'], startup.fetch('providers')
    assert_equal original_bytes, old.map { |p| File.binread(p) }
  end

  def test_comparison_counts_true_current_outputs_and_still_requires_originals_and_runtime
    out, status = run_tool(COMPARE)
    refute status.success?
    expected = ['pre-cleanup dependency baseline missing', 'pre-cleanup class baseline missing',
      'current frontend package missing', 'current startup/memory sample incomplete', 'catalog startup loaded 0 games instead of 533']
    report = read('unused27-artifact-comparison.json', current: false)
    assert_equal expected, report.fetch('errors'), out
    assert_equal [2, 2, 1, 7], report.fetch('currentArtifacts').values_at('moduleJarCount', 'compiledClassFiles', 'resolvedRuntimeJars', 'resolvedRuntimeJarBytes')
  end

  def test_real_jdk_class_and_archive
    src = put('aoo/table/Entry.java', 'package table; public final class Entry {}')
    classes = File.join(@root, 'aoo/target/classes')
    FileUtils.rm_f(File.join(classes, 'Entry.class'))
    out, status = Open3.capture2e('javac', '--release', '25', '-proc:none', '-d', classes, src)
    assert status.success?, out
    jar = File.join(@root, 'aoo/target/tables-1.jar')
    out, status = Open3.capture2e('jar', '--create', '--file', jar, '-C', classes, '.')
    assert status.success?, out
    inventory = CurrentReactorInventory.new(@root)
    assert_includes inventory.compiled_classes, File.realpath(File.join(classes, 'table/Entry.class'))
    artifact = inventory.artifacts(inventory.module_jars).find { |a| a[:path] == 'aoo/target/tables-1.jar' }
    assert_equal Digest::SHA256.file(jar).hexdigest, artifact.fetch(:sha256)
    assert_equal File.size(jar), artifact.fetch(:bytes)
    listing, status = Open3.capture2e('jar', '--list', '--file', jar)
    assert status.success?, listing
    assert_includes listing.lines.map(&:strip), 'table/Entry.class'
  end

  def test_current_measurements_cannot_supply_either_historical_input
    [DEP, CLASSES].each do |name|
      path = put("build-only/audit/#{name}", JSON.generate('baselineKind' => 'current-reactor', 'summary' => {'passed' => true}))
      out, status = run_tool(COMPARE)
      refute status.success?, out
      assert_includes out, 'cannot serve as a pre-cleanup baseline'
      File.unlink(path)
    end
  end
end
