# Native camera tunnel runtime

The Android library is built from this pinned Go module with Go 1.26.10 and the
NDK r30 beta2 toolchain (API 26). `build.ps1` verifies module checksums, checks
the upstream Tailscale `tsnet.go` digest before applying the no-file-logger
patch, and defaults to emitting only `arm64-v8a` under
`app/build/generated/tunnelJniLibs` for Gradle to package. Generated binaries
are not source-controlled. The application's ABI filter applies the selected
ABIs to native dependencies and CMake outputs. The build script pins the source digests for both
Tailscale patches: disabling its file logger and routing TLS/ACME certificate
state through the supplied StateStore for non-file stores. This keeps Serve and
Funnel private keys in the Android Keystore-encrypted store rather than under
the runtime directory.

Tailscale state and Zrok credentials/identity material are stored through the
JNI bridge into the Android Keystore-backed encrypted store. Zrok's SDK reads
its identity from a process-local anonymous memory file; it does not use the
SDK's ordinary on-disk environment root. Provider logging is directed to a
discard sink.

After changing the pinned dependency graph, regenerate the packaged license
inventory with `generate-notices.ps1`. The resulting Android asset contains
the license and notice files for the native runtime's Android dependency
closure. Source, pinned module versions/checksums, and the reproducible build
scripts remain in this repository; the packaged license inventory is at
`app/src/main/assets/third-party/tunnel/LICENSES.txt`.

The Gradle task supports Windows and Linux hosts. Windows uses `powershell.exe`
and keeps its native build cache at `../.build-tunnel-native`. It finds Go on
`PATH`, with `../.build-tunnel-native/go/bin/go.exe` as a fallback. Linux requires
PowerShell 7 (`pwsh`) and Go 1.26.10 on `PATH`, plus the Linux NDK r30 beta2
toolchain, and keeps the cache under `app/build/tunnel-native`.
On Linux, build the distribution APK with
`sh ./gradlew :app:assemblePerformance` using JDK 17 and the configured Android SDK.

Use `-PtargetAbis=...` to select a comma-separated list from `arm64-v8a`,
`armeabi-v7a`, `x86_64` and `x86` for native builds and APK packaging.
The default and explicit `-PtargetAbis=arm64-v8a` both produce
`build_output/byd-extend-v<version>.apk`. Other selections append the ABI names
to the filename, such as `byd-extend-v<version>-arm64-v8a-x86_64.apk`.
