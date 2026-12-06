# Android video import: resumable authorized downloads

This is the additive importer used by the Concat editor and AI Clip queue. It does not replace either UI or the editor's native project handling.

## Supported inputs

- Direct HTTPS video/audio/image URLs, with supported media MIME type or file extension, five redirect attempts, identity encoding, and a 1 GiB per-file limit. Web pages, streaming manifests, embedded HTTP credentials, and HTTP downgrade redirects are rejected.
- Opt-in single public YouTube, Vimeo, or Dailymotion video pages. Exact host/path allowlist; canonical video ID is passed to a fixed extractor list. YouTube watch, Shorts and youtu.be; public numeric Vimeo link; Dailymotion /video/ID and dai.ly/ID. Password-bearing URLs, alternate URLs carrying private access tokens, channels, and playlists are excluded. The user must have permission from the service and rights holder. No account credentials, cookies, credential bypass, remote runtime components, DRM or live streams.
- Hosted-video downloads select plain HTTPS MP4 formats containing audio and video, or an HTTPS H.264 MP4 video plus AAC M4A audio pair muxed with Android MediaExtractor/MediaMuxer (without re-encoding). Not every video or provider format is supported. The final file reported by yt-dlp's postprocessing is verified to reside within its own staging directory and contain both video and audio tracks. Intermediate tracks are not imported.

## Resume and cleanup

- Direct media: private checkpoint keyed to a SHA-256 digest of the original URL and final redirected entity URL. Only resume against a strong entity tag, with If-Range and a validated 206 Content-Range (matching offset, total and ETag). If the server ignores Range, changed the representation, responds with a stale 416, or has no trustworthy validator, restart safely instead of appending incompatible bytes. URLs without strong ETags and changing signed redirect targets cannot be resumed across requests. Do not store signed URLs in the checkpoint metadata.
- Hosted media: yt-dlp's standard --continue and --part behavior retains partial transfers in a stable directory hashed by canonical URL; the output name includes video and format IDs to avoid accidentally continuing a different selected format. Native downloader resume is best effort, subject to the provider continuing to offer the same representation.
- Queue acquisitions send persistComplete=true to the importers. The private job directory remains on interruption. Complete files publish atomically, then the queue stores their path; a process death between these operations does not require fetching the source again.
- Editor imports use opportunistic 24-hour eviction for orphaned partials, never for a live direct-media transfer. Explicit cache cleanup and job removal govern queue retention. Final imported project media remain separate from temporary checkpoints.
- Capacity checks and progress bound downloads, including a watchdog during yt-dlp postprocessing or quiet intervals. The hosted-video temporary storage budget allows room for the source tracks plus merged output; the final published media file still cannot exceed 1 GiB.

## Downloader update policy

Do not replace app executables at runtime. The Android build pins io.github.junkfood02.youtubedl-android library at version 0.18.1 at this checkpoint; its bundled yt-dlp identified itself as 2025.11.12. The checked-in Dependabot configuration proposes reviewed Gradle updates weekly once active on the repository default branch. Updates then use the standard reviewed, mobile-CI-tested APK release path. This is an intentional alternative to an unchecked runtime updater; an integration branch does not itself activate Dependabot or publish an update.

The wrapper's separate FFmpeg AAR is deliberately not packaged. Run #15 exposed that libffmpeg.zip.so is a ZIP archive and that five actual nested ARM64 shared libraries (libsharpyuv.so plus libwebp.so, libwebpdecoder.so, libwebpdemux.so, libwebpmux.so) have 4096-byte PT_LOAD alignment. Native Android split-track muxing removes that incompatibility instead of waiving the test. The 16-KiB gate still audits every ELF in known nested payload archives, rejects unknown non-ELF .so files, and checks page offset congruence in addition to alignment.

## Verification

The existing AddonMediaTest now exercises strict provider canonicalization plus real local HTTP responses with short bodies, correct and malformed Content-Range, changed ETags, 416, weak ETags, redirects and reuse of a finished job source. It compares the bytes in the published file and the actual request headers, not just successful HTTP statuses. Kotlin compilation of the Android downloader against cached Android and real pinned AARs checks SDK-facing API usage. The API-35 emulator smoke now splits an existing synthetic H.264/AAC fixture, invokes the actual native Android mux, and verifies per-track sample counts and SHA-256 digests before passing; this is gated by CI, not claimed from local compilation.

Physical-device verification still needs authorized public downloadable media for each provider, Wi-Fi disconnect/retry, pause/restart, and separately selected video/audio tracks. The local regression harness does not claim that every third-party provider or content delivery server works.
