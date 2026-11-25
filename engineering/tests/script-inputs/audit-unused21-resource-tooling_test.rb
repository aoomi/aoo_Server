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

  def run_fixture(tasks: {}, policy: { 'packAutoAtlas' => true, 'skipCompressTexture' => false },
                  package: {}, stylesheet: false, duplicate_fonts: false)
    Dir.mktmpdir('unused21-') do |root|
      server = File.join(root, 'Server')
      client = File.join(root, 'Client')
      FileUtils.mkdir_p(File.join(server, 'engineering/audit/script-inputs'))
      FileUtils.mkdir_p(File.join(server, 'config'))
      FileUtils.mkdir_p(File.join(client, 'profiles/v2/packages'))
      FileUtils.mkdir_p(File.join(client, 'settings/v2/packages'))
      FileUtils.mkdir_p(File.join(client, 'assets'))
      FileUtils.cp(SCRIPT, File.join(server, 'engineering/audit/script-inputs/audit-unused21-resource-tooling.rb'))
      File.write(File.join(server, 'config/client-profile-allowlist.json'), JSON.generate(
        'allowedPlatforms' => %w[web-desktop web-mobile], 'resourcePipeline' => policy
      ))
      File.write(File.join(client, 'profiles/v2/packages/builder.json'), JSON.generate(
        'BuildTaskManager' => { 'taskMap' => tasks }
      ))
      File.write(File.join(client, 'settings/v2/packages/builder.json'), JSON.generate(
        'textureCompressConfig' => { 'genMipmaps' => false }
      ))
      File.write(File.join(client, 'package.json'), JSON.generate(package))
      File.write(File.join(client, 'assets/pipeline.scss'), '$color: red;') if stylesheet
      if duplicate_fonts
        %w[first second].each do |name|
          path = File.join(client, "assets/#{name}.ttf")
          File.binwrite(path, 'same-font')
          File.write("#{path}.meta", JSON.generate('uuid' => "#{name}-uuid"))
        end
      end
      stdout, stderr, status = Open3.capture3(
        RbConfig.ruby, File.join(server, 'engineering/audit/script-inputs/audit-unused21-resource-tooling.rb'), chdir: server
      )
      report = JSON.parse(File.read(File.join(server, 'build-only/audit/unused21-resource-tooling.json')))
      yield report, stdout, stderr, status
    end
  end

  def task(platform, pack: true, skip: false)
    { 'options' => { 'platform' => platform, 'packAutoAtlas' => pack, 'skipCompressTexture' => skip } }
  end

  def test_empty_local_task_map_uses_tracked_policy
    run_fixture do |report, _stdout, stderr, status|
      assert status.success?, stderr
      assert_equal 'passed', report['status']
      assert_equal true, report.dig('creatorPipeline', 'ignoredEmptyTaskMap')
      assert_equal 0, report.dig('creatorPipeline', 'allowedTaskCount')
      assert_equal false, report.dig('creatorPipeline', 'genMipmaps')
    end
  end

  def test_two_matching_allowed_tasks_pass
    tasks = { 'first' => task('web-desktop'), 'second' => task('web-mobile') }
    run_fixture(tasks: tasks) do |report, _stdout, stderr, status|
      assert status.success?, stderr
      assert_equal 2, report.dig('creatorPipeline', 'allowedTaskCount')
    end
  end

  def test_second_task_mismatch_fails_closed
    tasks = { 'first' => task('web-desktop'), 'second' => task('web-mobile', skip: true) }
    run_fixture(tasks: tasks) do |report, _stdout, _stderr, status|
      refute status.success?
      assert report['errors'].any? { |error| error.include?('task second') }
    end
  end

  def test_missing_mistyped_and_wrong_policy_values_fail_closed
    [{}, { 'packAutoAtlas' => false, 'skipCompressTexture' => false },
     { 'packAutoAtlas' => true, 'skipCompressTexture' => true },
     { 'packAutoAtlas' => 'true', 'skipCompressTexture' => false }].each do |policy|
      run_fixture(policy: policy) do |report, _stdout, _stderr, status|
        refute status.success?
        assert_includes report['errors'],
                        'tracked resource pipeline policy must use typed packAutoAtlas=true and skipCompressTexture=false'
      end
    end
  end

  def test_missing_or_mistyped_task_values_fail_closed
    tasks = {
      'missing' => { 'options' => { 'platform' => 'web-desktop' } },
      'mistyped' => task('web-mobile').tap { |row| row['options']['packAutoAtlas'] = 'true' }
    }
    run_fixture(tasks: tasks) do |report, _stdout, _stderr, status|
      refute status.success?
      assert report['errors'].any? { |error| error.include?('task missing') }
      assert report['errors'].any? { |error| error.include?('task mistyped') }
    end
  end

  def test_existing_package_style_and_duplicate_font_guards_remain_fail_closed
    package = { 'devDependencies' => { 'sharp' => '1.0.0' } }
    run_fixture(package: package, stylesheet: true, duplicate_fonts: true) do |report, _stdout, _stderr, status|
      refute status.success?
      assert report['errors'].any? { |error| error.include?('resource processing packages remain') }
      assert report['errors'].any? { |error| error.include?('stylesheet pipeline inputs remain') }
      assert report['errors'].any? { |error| error.include?('duplicate fonts remain') }
    end
  end
end
