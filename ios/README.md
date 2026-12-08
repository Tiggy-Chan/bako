# Bako iOS (SwiftUI + Metal Skeleton)

Minimal native iOS 17+ / macOS 14+ SwiftUI application skeleton backed by [`runtime/core/`](../runtime/core/) (`omni::LlamaChatSession` + `omni::plan`) via the `CBakoCore` C ABI bridge (`Sources/CBakoCore/`).

## Layout

- `Package.swift` — SwiftPM package defining `CBakoCore` (C++17 / C ABI shim referencing `runtime/core/include`) and `BakoIOSApp` (`Sources/BakoApp/`).
- `Sources/CBakoCore/include/bako_c_api.h` + `bako_c_api.cpp` — exception-safe C ABI wrapper over `omni::LlamaChatSession` and `omni::plan`.
- `Sources/BakoApp/` — native SwiftUI interface (`BakoApp.swift`, `BakoSessionStore.swift`, `ChatView.swift`) with local `.gguf` model picker/importer, reasoning effort control (`off`..`xhigh`), collapsible `<think>` transcript display, and Metal/CPU runtime status badge.

## Linking `runtime/core/` + `llama.cpp` (Metal) for iOS

`CBakoCore` exposes the C ABI shim over `runtime/core/include`. To link the full inference runtime for iOS (`iphoneos` / `iphonesimulator`), build `bako_core` + `llama.cpp` as static archives or an XCFramework with Metal embedded shaders enabled:

```bash
# Example: build iOS Simulator static archives (requires full Xcode installation)
cmake -S runtime/core -B /tmp/bako-ios-sim-build \
  -DCMAKE_SYSTEM_NAME=iOS \
  -DCMAKE_OSX_SYSROOT=iphonesimulator \
  -DCMAKE_OSX_ARCHITECTURES=arm64 \
  -DCMAKE_OSX_DEPLOYMENT_TARGET=17.0 \
  -DGGML_METAL=ON \
  -DGGML_METAL_EMBED_LIBRARY=ON \
  -DBAKO_CORE_BUILD_TESTS=OFF
nice -n 19 cmake --build /tmp/bako-ios-sim-build -j4 --target bako_core
```

Then open `ios/Package.swift` (or an Xcode App project wrapping `BakoIOSApp` + the built `bako_core` / `llama` / `ggml` archives or `llama.xcframework` from `third_party/llama.cpp/build-xcframework.sh`) and build for iOS Simulator without signing:

```bash
xcodebuild \
  -scheme BakoIOSApp \
  -sdk iphonesimulator \
  -destination 'generic/platform=iOS Simulator' \
  CODE_SIGNING_ALLOWED=NO \
  build
```

## Notes & Current Verification Scope

- Requires full Xcode (not Command Line Tools alone) to invoke `xcodebuild` and target `iphoneos` / `iphonesimulator` SDKs.
- On Apple Silicon iOS devices, `omni::LlamaChatSession` automatically selects Apple Metal (`GGML_METAL=ON`) when `backend_pref = BAKO_BACKEND_AUTO` (or `BAKO_BACKEND_METAL`), and falls back cleanly to CPU when Metal is unavailable.
- Real iPhone memory budgets (typically 4–8 GB Jetsam ceiling) require quantized GGUF models sized appropriately for the target device; physical iPhone testing must be performed on-device via Xcode.
