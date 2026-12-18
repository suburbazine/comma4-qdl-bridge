# Vendored `@commaai/qdl` Core

The files in this directory are derived from [commaai/qdl.js](https://github.com/commaai/qdl.js) (MIT License, base commit `d1e0683`) with the following targeted changes recorded in `../../patches/commaai-qdl-js-ab-guids.patch`:

- Qualcomm SDM845 A/B Partition Type GUID swapping in `gpt.js` (matching AGNOS `abctl` and upstream [PR #130](https://github.com/commaai/qdl.js/pull/130)) so switching slots writes canonical active/dormant GUIDs instead of only toggling GPT attribute flags.
- Node.js ESM `.js` import specifiers and `crc-32` CommonJS interop so the CLI runs directly under Node.js without native `libusb` compilation.
- Slightly relaxed Firehose/Sahara timeouts and `configure` response drain/retry for reliable operation over the Android TCP USB-OTG bridge.
