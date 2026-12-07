#!/usr/bin/env ruby
require 'digest'
require 'json'
require 'pathname'

root = Pathname(__dir__).join('../../..').expand_path
client = root.join('../Client').expand_path
assets = client.join('assets')
manifests = Dir[client.join('**/package.json').to_s].reject { |p| p.match?(%r{/(?:node_modules|temp|library|build)/}) }
tool_pattern = /(?:postcss|autoprefixer|cssnano|sass|less|stylus|fontmin|fontforge|imagemin|sharp|pngquant|optipng|texture.?packer)/i
packages = manifests.flat_map do |path|
  json = JSON.parse(File.read(path))
  %w[dependencies devDependencies optionalDependencies].flat_map do |group|
    (json[group] || {}).keys.grep(tool_pattern).map { |name| { manifest: path.delete_prefix(client.to_s + '/'), group: group, name: name } }
  end
end

style_sources = Dir[assets.join('**/*.{css,scss,less,styl}').to_s]
fonts = Dir[assets.join('**/*.{ttf,TTF,otf,OTF,woff,woff2}').to_s]
asset_text = Dir[assets.join('**/*.{scene,prefab,json,ts,js}').to_s].map { |p| [p, File.read(p)] }
font_rows = fonts.map do |path|
  meta = path + '.meta'
  uuid = File.exist?(meta) ? JSON.parse(File.read(meta))['uuid'].to_s : ''
  references = uuid.empty? ? [] : asset_text.map { |p, text| p if text.include?(uuid) }.compact
  { path: path.delete_prefix(client.to_s + '/'), sha256: Digest::SHA256.file(path).hexdigest, uuid: uuid, referenceCount: references.length }
end
unreferenced_duplicate_fonts = font_rows.group_by { |row| row[:sha256] }.values.flat_map do |rows|
  rows.length > 1 ? rows.select { |row| row[:referenceCount].zero? } : []
end

builder = JSON.parse(client.join('profiles/v2/packages/builder.json').read)
task_map = builder.dig('BuildTaskManager', 'taskMap') || {}
policy = JSON.parse(root.join('config/client-profile-allowlist.json').read)
pipeline = policy.fetch('resourcePipeline')
pipeline_keys = %w[packAutoAtlas skipCompressTexture genMipmaps]
editor_pipelines = task_map.map do |task_id, task|
  options = task['options'] || {}
  values = options.slice(*pipeline_keys)
  { 'taskId' => task_id, 'platform' => options['platform'], 'pipeline' => values,
    'complete' => pipeline_keys.all? { |key| options.key?(key) } }
end
errors = []
errors << "resource processing packages remain: #{packages.map { |x| x[:name] }.join(', ')}" unless packages.empty?
errors << "unowned stylesheet pipeline inputs remain: #{style_sources.join(', ')}" unless style_sources.empty?
errors << "unreferenced duplicate fonts remain: #{unreferenced_duplicate_fonts.map { |x| x[:path] }.join(', ')}" unless unreferenced_duplicate_fonts.empty?
errors << 'controlled Creator auto-atlas owner is not enabled' unless pipeline['packAutoAtlas'] == true
errors << 'controlled Creator texture compression policy is invalid' unless pipeline['skipCompressTexture'] == false
errors << 'controlled Creator mipmap policy is invalid' unless pipeline['genMipmaps'] == false
unless editor_pipelines.empty? || editor_pipelines.all? { |task| task['complete'] && task['pipeline'] == pipeline }
  errors << 'Creator editor resource pipeline conflicts with controlled policy'
end

report = {
  task: 'UNUSED21', status: errors.empty? ? 'passed' : 'failed',
  externalResourcePackages: packages, stylesheetSources: style_sources.map { |p| p.delete_prefix(client.to_s + '/') },
  fonts: font_rows, unreferencedDuplicateFonts: unreferenced_duplicate_fonts,
  creatorPipeline: pipeline.merge('version' => '3.8.8', 'authority' => 'config/client-profile-allowlist.json'),
  editorPipelines: editor_pipelines,
  legacyAtlasPolicy: 'PAC/PLIST/Spine atlas files are migration inputs or runtime data, not executable plugins; keep while 2.22 capability references remain.',
  errors: errors
}
out = root.join('build-only/audit/unused21-resource-tooling.json')
out.dirname.mkpath
out.write(JSON.pretty_generate(report) + "\n")
abort(errors.join("\n")) unless errors.empty?
puts "UNUSED21 passed: Creator 3.8.8 is sole active resource pipeline; #{font_rows.length} referenced fonts, no duplicate orphan"
