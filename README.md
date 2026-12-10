# TeleZoom

Handheld multi-frame super-resolution Camera2 zoom app tuned for **Redmi Note 12 5G** (Snapdragon 4 Gen 1, non-OIS 48 MP Samsung JN1).

## Features
- **Gyro-Gated Stillness Shutter:** Monitors live gyroscope angular velocity (`STEADY / HOLD / SHAKY`) and waits briefly for a micro-stillness dip before firing zoomed bursts.
- **Multi-Frame Burst Align & 2x Super-Resolution (`SuperResEngine`):** Captures 4 / 6 / 8 uncompressed `YUV_420_888` frames, ranks frames by Tenengrad sharpness (dropping handshake-blurred outliers), performs coarse-to-fine block registration with parabolic sub-pixel shift estimation, merges onto a 2x super-resolved grid with motion-robust Cauchy weights, and applies a halo-free luminance unsharp mask.
- **Shutter Floor & Minimal Stock Denoising:** Biases Camera2 AE for faster shutter speeds and disables aggressive stock edge-smearing during burst capture.
- **1-Tap Sharp Studio Handoff:** Sends any saved zoom shot straight into `UpscaleStudio` / Sharp Studio (`com.sandeep.upscalestudio`) for optional NCNN/Vulkan super-resolution.

## CI Builds & Signing
- Pushes to `main` automatically build `arm64-v8a` Debug & Release APKs and publish them to the `ci-latest` GitHub Release.
- Add `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, and `KEY_PASSWORD` in repository secrets for persistent release keystore signing.
