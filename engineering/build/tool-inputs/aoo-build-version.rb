#!/usr/bin/env ruby
# frozen_string_literal: true

require 'digest'
require 'find'
require 'rexml/document'

root = File.expand_path('../../..', __dir__)
Dir.chdir(root)
pom = REXML::Document.new(File.read('pom.xml')).root
modules = pom.get_elements('modules/module').map(&:text)
poms = ['pom.xml'] + modules.map { |folder| File.join(folder, 'pom.xml') }
kind = ARGV.shift || 'version'
entries = case kind
          when 'version'
            poms + modules + %w[aoo config database/migrations protocol engineering/build/tool-inputs]
          when 'dependencies'
            poms + %w[.mvn/wrapper/maven-wrapper.properties ../Client/pnpm-lock.yaml]
          when 'configuration'
            %w[deploy database/migrations protocol config]
          else
            abort 'expected version, dependencies or configuration'
          end
abort 'unexpected arguments' unless ARGV.empty?
files = []
entries.uniq.each do |entry|
  abort "missing build input #{entry}" unless File.exist?(entry)
  Find.find(entry) do |path|
    if File.directory?(path)
      Find.prune if %w[target .git node_modules __pycache__].include?(File.basename(path))
    elsif File.file?(path)
      files << path
    end
  end
end
digest = Digest::SHA256.new
files.uniq.sort.each do |name|
  digest << name << "\0" << Digest::SHA256.file(name).hexdigest << "\n"
end
if kind == 'version'
  base = pom.elements['properties/revision'].text.delete_suffix('-SNAPSHOT')
  abort 'invalid base project revision' unless /\A\d+\.\d+\.\d+\z/.match?(base)
  puts "#{base}-#{digest.hexdigest[0, 16]}"
else
  puts digest.hexdigest
end
