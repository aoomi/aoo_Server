#!/usr/bin/env ruby
# frozen_string_literal: true

require 'fileutils'
require 'json'
require 'minitest/autorun'
require 'open3'
require 'rbconfig'
require 'tmpdir'

class Unused21ResourceToolingTest < Minitest::Test
  SCRIPT = File.expand_path('../../audit/script-inputs/audit-unused21-resource-tooling.rb', __dir__)
  POLICY = { 'resourcePipeline' => { 'packAutoAtlas' => true, 'skipCompressTexture' => false, 'genMipmaps' => false } }.freeze

  def run_fixture(tasks)
    Dir.mktmpdir('unused21-') do |root|
      server = File.join(root, 'Server')
      client = File.join(root, 'Client')
      FileUtils.mkdir_p(File.join(server, 'engineering/audit/script-inputs'))
      FileUtils.mkdir_p(File.join(server, 'config'))
      FileUtils.mkdir_p(File.join(client, 'profiles/v2/packages'))
      FileUtils.mkdir_p(File.join(client, 'assets'))
      FileUtils.cp(SCRIPT, File.join(server, 'engineering/audit/script-inputs/audit-unused21-resource-tooling.rb'))
      File.write(File.join(server, 'config/client-profile-allowlist.json'), JSON.generate(POLICY))
      task_list = tasks.nil? ? [] : (tasks.is_a?(Array) ? tasks : [tasks])
      task_map = task_list.each_with_index.to_h do |options, index|
        ["task-#{index + 1}", { 'options' => options }]
      end
      File.write(File.join(client, 'profiles/v2/packages/builder.json'), JSON.generate('BuildTaskManager' => { 'taskMap' => task_map }))
      File.write(File.join(client, 'package.json'), JSON.generate({}))
      stdout, stderr, status = Open3.capture3(RbConfig.ruby,
        File.join(server, 'engineering/audit/script-inputs/audit-unused21-resource-tooling.rb'), chdir: server)
      report = JSON.parse(File.read(File.join(server, 'build-only/audit/unused21-resource-tooling.json')))
      yield report, stderr, status
    end
  end

  def test_empty_editor_task_map_uses_controlled_pipeline
    run_fixture(nil) do |report, stderr, status|
      assert status.success?, stderr
      assert_equal [], report['editorPipelines']
      assert_equal 'config/client-profile-allowlist.json', report.dig('creatorPipeline', 'authority')
    end
  end

  def test_matching_editor_options_pass
    run_fixture(POLICY.fetch('resourcePipeline')) do |report, stderr, status|
      assert status.success?, stderr
      assert_empty report['errors']
    end
  end

  def test_nonempty_editor_conflict_fails_closed
    run_fixture('packAutoAtlas' => false, 'skipCompressTexture' => false, 'genMipmaps' => false) do |report, _stderr, status|
      refute status.success?
      assert_includes report['errors'], 'Creator editor resource pipeline conflicts with controlled policy'
    end
  end

  def test_nonempty_editor_task_missing_pipeline_key_fails_closed
    run_fixture('packAutoAtlas' => true, 'skipCompressTexture' => false) do |report, _stderr, status|
      refute status.success?
      assert_equal false, report['editorPipelines'].first['complete']
      assert_includes report['errors'], 'Creator editor resource pipeline conflicts with controlled policy'
    end
  end

  def test_second_task_conflict_fails_closed_even_when_first_matches
    matching = POLICY.fetch('resourcePipeline').merge('platform' => 'web-desktop')
    conflicting = POLICY.fetch('resourcePipeline').merge('platform' => 'web-mobile', 'packAutoAtlas' => false)
    run_fixture([matching, conflicting]) do |report, _stderr, status|
      refute status.success?
      assert_equal %w[task-1 task-2], report['editorPipelines'].map { |task| task['taskId'] }
      assert_equal %w[web-desktop web-mobile], report['editorPipelines'].map { |task| task['platform'] }
      assert_includes report['errors'], 'Creator editor resource pipeline conflicts with controlled policy'
    end
  end

  def test_two_matching_tasks_pass
    tasks = %w[web-desktop web-mobile].map do |platform|
      POLICY.fetch('resourcePipeline').merge('platform' => platform)
    end
    run_fixture(tasks) do |report, stderr, status|
      assert status.success?, stderr
      assert_equal 2, report['editorPipelines'].length
      assert report['editorPipelines'].all? { |task| task['complete'] }
    end
  end
end
