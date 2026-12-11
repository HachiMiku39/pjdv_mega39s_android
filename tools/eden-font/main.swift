import Foundation
import CryptoKit

// Build a standard LayeredFS addon from the same scoped glyph/alias conversion
// as the Apple port. The player supplies all original resources locally.
func run() throws {
    let args = Array(CommandLine.arguments.dropFirst())
    guard args.count >= 5, ["ja","en","zh-Hans","zh-Hant","ko"].contains(args[0]) else {
        throw NSError(domain: "Usage: eden-font LANGUAGE ROM DLC FONT_ASSETS NEW_ADDON [MOD_ROMFS ...]", code: 1)
    }
    let fm = FileManager.default
    func folder(_ path: String) -> URL { URL(fileURLWithPath: path, isDirectory: true).standardizedFileURL }
    let rom = folder(args[1]), dlc = folder(args[2]), faces = folder(args[3]), addon = folder(args[4])
    let mods = args.dropFirst(5).map(folder)
    let dlcIndices = try fm.contentsOfDirectory(atPath: dlc.path).compactMap { name in
        Int(name).flatMap { index in (0...65535).contains(index) && String(index) == name ? index : nil }
    }.sorted()
    let inputs = mods + [rom] + dlcIndices.map { dlc.appendingPathComponent(String($0)) }
    guard !fm.fileExists(atPath: addon.path), inputs.allSatisfy({ fm.fileExists(atPath:$0.path) }),
          inputs.allSatisfy({ !addon.path.hasPrefix($0.path + "/") }) else { throw ModLoadError.invalid }
    let parent = addon.deletingLastPathComponent()
    let stage = parent.appendingPathComponent(".font-" + UUID().uuidString)
    try fm.createDirectory(at: stage, withIntermediateDirectories: false)
    defer { try? fm.removeItem(at: stage) }
    var layers = mods.map(\.path)
    let overlay = try GameTextFontOverlay.prepare(rom: rom, dlc: dlc, dlcIndexes: dlcIndices,
        layers: &layers, temp: stage, language: args[0], fontDirectory: faces)
    defer { try? fm.removeItem(at: overlay) }
    let package = stage.appendingPathComponent("addon"), destination = package.appendingPathComponent("romfs")
    try fm.createDirectory(at: package, withIntermediateDirectories: false)
    try fm.copyItem(at: overlay, to: destination)
    guard let scan = fm.enumerator(at: destination, includingPropertiesForKeys: [.isRegularFileKey],
                                   options: [.skipsHiddenFiles]) else { throw ModLoadError.invalid }
    var entries = [String]()
    for case let file as URL in scan {
        guard try file.resourceValues(forKeys:[.isRegularFileKey]).isRegularFile == true else { continue }
        let relative = String(file.path.dropFirst(destination.path.count + 1))
        guard !relative.contains("\t"), !relative.contains("\n"),
              let original = inputs.map({ $0.appendingPathComponent(relative) }).first(where:{ fm.fileExists(atPath:$0.path) })
        else { throw ModLoadError.invalid }
        func digest(_ url: URL) throws -> String {
            let data = try Data(contentsOf:url, options:.mappedIfSafe)
            return SHA256.hash(data:data).map { String(format:"%02x",$0) }.joined()
        }
        entries.append(try [relative, digest(original), digest(file)].joined(separator:"\t"))
    }
    // This index stays outside romfs. The Android host can verify that a text
    // replacement was generated from the currently winning Mod/DLC resource.
    guard !entries.isEmpty else { throw ModLoadError.invalid }
    let index = (["pjdv-scoped-font-v1", args[0]] + entries.sorted()).joined(separator:"\n") + "\n"
    try Data(index.utf8).write(to:package.appendingPathComponent("pjdv-font.tsv"))
    try fm.moveItem(at:package, to:addon)
    print("Verified scoped font addon: \(entries.count) LayeredFS files (\(args[0])).")
}
do { try run() } catch { fputs("Font addon could not be built: \(error)\n", stderr); exit(1) }
