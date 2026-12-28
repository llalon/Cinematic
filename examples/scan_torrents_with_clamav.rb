#!/usr/bin/env jruby
#
# Scans completed torrent files under downloads/ in the music, tv, and movies
# categories with ClamAV.
# Blacklists torrents with malware in Sonarr/Radarr/Lidarr, then moves the
# detected files to .Recycle.Bin. Tags torrents with "clamok" when ClamAV
# exits successfully for every file.
# Requires clamscan and freshclam on PATH and local access to the files at the
# paths reported by qBittorrent. Updates ClamAV signatures before scanning.
# Dry runs still tag successful scans. Set DRY_RUN to false to blacklist
# torrents with detections and recycle the affected files.

require 'java'
require 'open3'
require 'pathname'

java_import 'de.llalon.cinematic.domain.Library'
java_import 'java.nio.file.Files'
java_import 'java.nio.file.Paths'

LIBRARY_SHARE  = "/mnt/user/media"
DOWNLOADS_PATH = "#{LIBRARY_SHARE}/downloads"
RECYCLE_PATH   = "#{LIBRARY_SHARE}/.Recycle.Bin"
CATEGORIES     = %w[music tv movies].freeze
CLEAN_TAG      = 'clamok'
DRY_RUN        = true

def move_to_recycle(path)
  raise "Expected a regular file without symbolic links: #{path}" unless path.realpath == path && path.file?

  relative_path = path.relative_path_from(Pathname.new(LIBRARY_SHARE))
  target = Pathname.new(RECYCLE_PATH).join(relative_path)
  parents = target.dirname.ascend.take_while { |dir| dir.to_s != LIBRARY_SHARE }
  if parents.any?(&:symlink?)
    raise "Recycle destination contains a symbolic link: #{target.dirname}"
  end

  if DRY_RUN
    puts "  [DRY RUN] Would recycle #{path} → #{target}"
    return
  end

  target.dirname.mkpath
  Files.move(Paths.get(path.to_s), Paths.get(target.to_s))
  puts "  [RECYCLED] #{path} → #{target}"
rescue => e
  warn "  [ERROR] Could not recycle #{path}: #{e}"
end

# Returns true on success, the path for a malware detection, or false on failure.
def scan_file(file, save_dir)
  relative_path = Pathname.new(file.get_name.to_s)
  if relative_path.to_s.empty? || relative_path.absolute? || relative_path.each_filename.include?('..')
    raise "Invalid torrent file path: #{relative_path}"
  end

  path = save_dir.join(relative_path).cleanpath
  unless path.to_s.start_with?(DOWNLOADS_PATH + File::SEPARATOR)
    warn "  [SKIP] Outside the downloads directory: #{path}"
    return false
  end
  unless path.realpath == path && path.file? && path.readable?
    raise "Expected a readable file without symbolic links: #{path}"
  end

  output, status = Open3.capture2e('clamscan', '--suppress-ok-results', '--no-summary',
                                  '--max-filesize=0', '--alert-exceeds-max=yes', '--', path.to_s)
  return true if status.success?

  detection = output[/^#{Regexp.escape(path.to_s)}: (.+) FOUND\r?$/, 1]
  if detection&.start_with?('Heuristics.Limits.Exceeded')
    warn "  [INCOMPLETE] #{path}: #{detection}"
  elsif status.exitstatus == 1 && detection
    warn "  [ALERT] #{path}: #{detection}"
    return path
  else
    warn "  [ERROR] ClamAV scan failed for #{path}: #{status}"
    warn output unless output.empty?
  end
  false
rescue => e
  warn "  [ERROR] #{file.get_name}: #{e}"
  false
end

puts 'Updating ClamAV signatures...'
abort 'FreshClam failed to update signatures.' unless system('freshclam', '--stdout')

library = Library.new
puts 'Scanning completed torrents with ClamAV...'
puts 'Dry run enabled. Previewing blacklisting and recycling.' if DRY_RUN

library.torrents.each do |torrent|
  name = torrent.get_name
  hash = torrent.get_hash

  begin
    next unless CATEGORIES.include?(torrent.get_category.to_s.downcase)
    next unless torrent.is_completed
    next if torrent.has_tag(CLEAN_TAG)

    save_path = Pathname.new(torrent.get_save_path.to_s)
    raise 'No absolute save path reported by qBittorrent' unless save_path.absolute?

    puts "\n[SCAN] #{name} (#{hash})"
    results = torrent.files.map { |file| scan_file(file, save_path) }
    raise 'No files reported by qBittorrent' if results.empty?

    detections = results.grep(Pathname)
    if !detections.empty?
      if DRY_RUN
        puts "  [DRY RUN] Would blacklist #{name} (#{hash})"
      else
        puts "  [BLACKLIST] #{name} (#{hash})"
        torrent.blacklist
      end
      detections.each { |path| move_to_recycle(path) }
    elsif results.all?
      torrent.add_tag(CLEAN_TAG)
      puts "  [TAG] Added #{CLEAN_TAG}."
    end
  rescue => e
    warn "  [ERROR] Failed processing torrent #{name} (#{hash}): #{e}"
  end
end

puts "\nScan complete."
