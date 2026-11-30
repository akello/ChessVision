// macOS-only diagnostic: decode every video frame with the system AVFoundation decoder.
// Build: xcrun swiftc -parse-as-library -module-cache-path /tmp/chessvision-swift-cache scripts/verify_video.swift -o /tmp/chessvision-verify-video
// Usage: /tmp/chessvision-verify-video recording.mp4 output-directory
// APIs: https://developer.apple.com/documentation/avfoundation/avassetreadertrackoutput
import Foundation
import AVFoundation
import CoreImage
import ImageIO
import UniformTypeIdentifiers

@main struct VerifyVideo {
    static func main() async throws {
        guard CommandLine.arguments.count == 3 else {
            fputs("Usage: verify-video recording.mp4 output-directory\n", stderr)
            exit(2)
        }
        let url = URL(fileURLWithPath: CommandLine.arguments[1])
        let folder = URL(fileURLWithPath: CommandLine.arguments[2], isDirectory: true)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let asset = AVURLAsset(url: url)
        let duration = try await asset.load(.duration).seconds
        let videoTracks = try await asset.loadTracks(withMediaType: .video)
        let audioTracks = try await asset.loadTracks(withMediaType: .audio)
        guard let track = videoTracks.first else { throw failure("No video track") }
        let size = try await track.load(.naturalSize)
        let transform = try await track.load(.preferredTransform)
        let fps = try await track.load(.nominalFrameRate)
        let descriptions = try await track.load(.formatDescriptions)
        let codec = descriptions.first.map { CMFormatDescriptionGetMediaSubType($0) } ?? 0
        let codecString = String(bytes: [24,16,8,0].map { UInt8((codec >> $0) & 255) }, encoding: .ascii) ?? "unknown"
        let reader = try AVAssetReader(asset: asset)
        // A non-nil uncompressed output requests actual decoding, not packet enumeration.
        let output = AVAssetReaderTrackOutput(track: track,
            outputSettings: [kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA])
        output.alwaysCopiesSampleData = false
        guard reader.canAdd(output) else { throw failure("Cannot add decoder output") }
        reader.add(output)
        guard reader.startReading() else { throw reader.error ?? failure("Cannot start decoding") }
        var count = 0
        var firstPTS = 0.0
        var lastPTS = 0.0
        var maxGap = 0.0
        var nonIncreasing = 0
        var lastPixel: CVPixelBuffer?
        let context = CIContext(options: [.useSoftwareRenderer: true])
        func save(_ pixel: CVPixelBuffer, _ name: String) throws {
            let image = CIImage(cvPixelBuffer: pixel).transformed(by: transform)
            guard let cg = context.createCGImage(image, from: image.extent),
                  let destination = CGImageDestinationCreateWithURL(folder.appendingPathComponent(name).appendingPathExtension("jpg") as CFURL,
                    UTType.jpeg.identifier as CFString, 1, nil) else { throw failure("Cannot create preview") }
            CGImageDestinationAddImage(destination, cg, nil)
            guard CGImageDestinationFinalize(destination) else { throw failure("Cannot write preview") }
        }
        while try autoreleasepool(invoking: { () throws -> Bool in
            guard let sample = output.copyNextSampleBuffer() else { return false }
            guard let pixel = CMSampleBufferGetImageBuffer(sample) else { throw failure("Sample was not decoded") }
            let pts = CMSampleBufferGetPresentationTimeStamp(sample).seconds
            if count == 0 { firstPTS = pts; try save(pixel, "first") }
            else {
                maxGap = max(maxGap, pts - lastPTS)
                if pts <= lastPTS { nonIncreasing += 1 }
            }
            lastPTS = pts
            lastPixel = pixel
            count += 1
            return true
        }) {}
        if let pixel = lastPixel { try save(pixel, "last") }
        let report: [String: Any] = [
            "durationSeconds": duration, "videoTracks": videoTracks.count, "audioTracks": audioTracks.count,
            "encodedWidth": size.width, "encodedHeight": size.height, "nominalFPS": fps,
            "codec": codecString, "decodedFrames": count, "firstPTS": firstPTS, "lastPTS": lastPTS,
            "maxFrameGapSeconds": maxGap, "nonIncreasingPTS": nonIncreasing,
            "completed": reader.status == .completed, "readerError": reader.error?.localizedDescription ?? "",
            "preferredTransform": [transform.a, transform.b, transform.c, transform.d, transform.tx, transform.ty]
        ]
        let json = try JSONSerialization.data(withJSONObject: report, options: [.prettyPrinted, .sortedKeys])
        try json.write(to: folder.appendingPathComponent("video.json"))
        print(String(decoding: json, as: UTF8.self))
        guard reader.status == .completed && count > 0 && nonIncreasing == 0 else {
            throw reader.error ?? failure("Incomplete decode or non-monotonic timestamps")
        }
    }
    static func failure(_ message: String) -> NSError {
        NSError(domain: "ChessVisionVideoCheck", code: 1, userInfo: [NSLocalizedDescriptionKey: message])
    }
}
