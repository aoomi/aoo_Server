# frozen_string_literal: true

require 'digest'
require 'find'
require 'rexml/document'

# These are observations of this checkout. The comparison gate owns its own
# historical inputs, which no current collector should ever write.
class CurrentReactorInventory
  KIND = 'current-reactor'
  attr_reader :poms, :modules

  def initialize(root)
    @root = File.realpath(root)
    @poms = {}
    @modules = []
    visit(@root)
    @modules.sort!
  end

  def current_output(name)
    File.join(@root, 'build-only/audit/current', name)
  end

  def relative(path)
    path.delete_prefix(@root + '/')
  end

  def identity
    {baselineKind: KIND, reactorPomSha256: files_digest(poms.keys),
     reactorModules: modules.map { |dir| relative(dir) }}
  end

  def sources
    modules.flat_map do |dir|
      rows = []
      Find.find(dir) do |file|
        if File.directory?(file)
          # Each nested project owns its files and gets a visit only when declared.
          Find.prune if file != dir && (%w[.git build build-only target work].include?(File.basename(file)) ||
            File.file?(File.join(file, 'pom.xml')))
        elsif File.file?(file) && %w[.java .kt].include?(File.extname(file))
          rows << file
        end
      end
      rows
    end.sort
  end

  def compiled_classes
    in_modules('target/classes/**/*.class')
  end

  def runtime_copies
    in_modules('target/runtime/lib/*.jar')
  end

  def runtime_classpaths
    in_modules('target/runtime-classpath.txt')
  end

  def consumer(library)
    relative(library).delete_suffix('/target/runtime/lib/' + File.basename(library))
  end

  def module_jars
    modules.flat_map do |dir|
      project = poms.fetch(File.join(dir, 'pom.xml'))
      name = project.elements['artifactId'].text.strip
      properties = File.join(dir, 'target/maven-archiver/pom.properties')
      if File.file?(properties)
        fields = File.readlines(properties, chomp: true).map { |line| line.split('=', 2) }.select { |p| p.size == 2 }.to_h
        next [] unless fields['artifactId'] == name && fields['version'].to_s.match?(/\A[\w.+-]+\z/)
        jar = File.join(dir, 'target', "#{name}-#{fields['version']}.jar")
        next File.file?(jar) ? [jar] : []
      end
      # Some builds retain the JAR without the archiver sidecar. Do not choose
      # between versions, or mistake a supplementary classifier for the module.
      primary = Dir.glob(File.join(dir, 'target', "#{name}-[0-9]*.jar")).reject do |jar|
        File.basename(jar).match?(/-(?:javadoc|sources|tests|test-sources)\.jar\z/)
      end
      raise "ambiguous packaged version for #{relative(dir)}" if primary.size > 1
      primary
    end.sort
  end

  def files_digest(files)
    hash = Digest::SHA256.new
    files.sort.each { |file| hash << relative(file) << "\0" << Digest::SHA256.file(file).hexdigest << "\n" }
    hash.hexdigest
  end

  def artifacts(files)
    files.map { |file| {path: relative(file), bytes: File.size(file), sha256: Digest::SHA256.file(file).hexdigest} }
  end

  private

  def in_modules(pattern)
    modules.flat_map { |dir| Dir.glob(File.join(dir, pattern)).select { |path| File.file?(path) } }.sort
  end

  def visit(dir)
    pom = File.join(dir, 'pom.xml')
    raise "duplicate or cyclic reactor POM #{relative(pom)}" if poms.key?(pom)
    doc = REXML::Document.new(File.binread(pom)).root
    poms[pom] = doc
    modules << dir unless doc.elements['packaging']&.text&.strip == 'pom'
    doc.get_elements('modules/module').each do |element|
      child = File.realpath(File.join(dir, element.text.strip))
      raise "module outside current reactor: #{element.text}" unless child.start_with?(@root + '/')
      visit(child)
    end
  end
end
