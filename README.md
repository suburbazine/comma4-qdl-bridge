# Comma Four QDL Bridge & A/B Recovery Toolkit

Pocket Android recovery console, USB-to-TCP QDL bridge (`:9008`), interactive PC/agent host CLI, Agent Skill, and field-tested A/B coexistence guide for the **Comma Four** (`mici`, Qualcomm SDM845).

Built to recover a Comma Four stuck in Qualcomm QDL/EDL (`3801:9008` / `05c6:9008`) or Fastboot (`Press any key to shutdown`) using nothing more than an **Android phone + USB-C cable** — either directly from the phone's built-in recovery buttons/terminal, or bridged over ADB to a laptop or AI agent harness with zero Windows WinUSB/Zadig driver fights.

## What's Included

- **`android/` (`C4 QDL Bridge` APK):**
  - Dark-mode Android USB-OTG recovery console with one-tap scripted operations (**Inspect Slots**, **Recover Slot B**, **Recover Slot A**, **Fetch Loader**, **Firehose Reset**, **TCP Bridge :9008**) and an interactive `qdl>` terminal bar.
  - Runs Sahara + Firehose + canonical Qualcomm Partition Type GUID swapping directly on the phone (offline roadside recovery once `programmer.bin` is cached).
  - Also exposes a multiplexed binary TCP bridge on `127.0.0.1:9008` for PC/agent harnesses via `adb forward tcp:9008 tcp:9008`.
  - Avoids the SDM845 PBL Bulk-OUT lockup caused by calling `setConfiguration()` / `setInterface()` on Android USB Host.
- **`host/` (`qdl-bridge.mjs`):**
  - Pure Node.js (`>=18`) host CLI & interactive recovery console (`c4-qdl>`) — no native `libusb` or compiler toolchain required.
  - Ships with our patched MIT `commaai/qdl.js` core implementing Qualcomm's 23-partition `AB_PARTITION_TYPES` GUID swap table (fixing upstream [commaai/qdl.js PR #130](https://github.com/commaai/qdl.js/pull/130)).
  - Supports `--doctor`, `--inspect`, `--set-active a|b`, `--backup-gpt <dir>`, `--flash <part> <file>`, `--reset`, `--repl`, and machine-readable `--json` output for agent harnesses.
- **`skills/comma4-qdl-recovery/SKILL.md`:**
  - Drop-in Agent Skill enabling AI coding/ops agents in a harness to diagnose, inspect, and safely recover a Comma Four over ADB + `qdl-bridge.mjs --json`.
- **`docs/ab-coexistence-and-gotchas.md`:**
  - Deep technical write-up of every gotcha discovered getting QDL recovery and dual-slot A/B coexistence (e.g., stock openpilot on Slot A + sunnypilot on Slot B) working reliably.

---

## Quick Start

### Option A: Phone-Only Roadside Recovery (No PC Needed)

1. Download and install **`C4-QDL-Bridge-v1.0.0.apk`** from the [Releases](https://github.com/suburbazine/comma4-qdl-bridge/releases) page (or build from `android/`).
2. While on Wi-Fi/cellular, open **C4 QDL Bridge** and tap **Fetch Loader** once to download and SHA-256 verify `programmer.bin` (`5e9d3004...`) from `commaai/flash` into offline app storage.
3. Unplug all cables from the Comma Four for ~3 seconds, then plug a straight-through USB-C cable directly between the Android phone (USB Host) and the Comma Four.
4. Tap **Allow** on Android's USB prompt. Confirm `USB: 3801:9008` appears at the top.
5. Tap **Inspect Slots** to inspect A/B flags and check for dormant Partition Type GUID mismatches, then tap **Recover Slot B** (or **Recover Slot A**).
6. Once the terminal reports reset sent, **unplug the Comma Four from the phone and plug it back into normal OBD-C / car power**.

You can also use the built-in `qdl>` prompt at the bottom of the app (`help`, `inspect all`, `recover b`, `set-active a`, `storage`, `raw <nop />`, `reset`, `bridge start|stop`).

### Option B: PC Terminal Console or Agent Harness (via ADB)

1. Connect the Android phone to the Comma Four over USB-OTG and open **C4 QDL Bridge** (confirm `BRIDGE: :9008 ON`).
2. Forward port `9008` over ADB (Wi-Fi ADB or USB ADB):
   ```bash
   adb forward tcp:9008 tcp:9008
   ```
3. Install pure-JS host deps and run the pre-flight check:
   ```bash
   cd host
   npm install
   node qdl-bridge.mjs --doctor
   ```
4. Launch the interactive recovery terminal (`c4-qdl>`):
   ```bash
   npm run console
   ```
   Or run one-shot scripted commands (add `--json` for structured stdout in harnesses):
   ```bash
   # Inspect all A/B slots and flag dormant Partition Type GUIDs
   node qdl-bridge.mjs --fetch-programmer --inspect

   # Back up primary + backup GPTs across all 6 UFS LUNs
   node qdl-bridge.mjs --fetch-programmer --backup-gpt ./gpt-backup

   # Recover Slot B with canonical Partition Type GUIDs + Boot LUN 2 + reset
   node qdl-bridge.mjs --fetch-programmer --set-active b --reset

   # Flash a partition image directly over the phone bridge
   node qdl-bridge.mjs --fetch-programmer --flash boot_b /path/to/boot.img --set-active b --reset
   ```

---

## Using the Agent Skill

Copy [`skills/comma4-qdl-recovery/`](skills/comma4-qdl-recovery/SKILL.md) into your agent harness's skills directory (for example, `~/.gemini/antigravity/skills/comma4-qdl-recovery/` or `.claude/skills/comma4-qdl-recovery/`). The skill gives agents the full pre-flight (`--doctor --json`), read-only inspection (`--inspect --json`), GPT backup, safe slot recovery, and post-boot hardening workflow.

---

## Summary of Critical Gotchas (Full Details in [`docs/ab-coexistence-and-gotchas.md`](docs/ab-coexistence-and-gotchas.md))

| Area | Gotcha | Verified Fix |
|---|---|---|
| **GPT Partition Type GUIDs** | Upstream `commaai/qdl.js` flips A/B flags & Boot LUN but leaves inactive partitions tagged `TYPE_DORMANT` (`77036cd4-...`), so ABL drops back to Fastboot | Swap all 23 canonical Qualcomm `AB_PARTITION_TYPES` GUIDs on primary + backup GPTs across LUNs `0..5` |
| **UEFI GUID Byte Order** | GPT stores GUIDs mixed-endian (`u32 LE`, `u16 LE`, `u16 LE`, `8B BE`), not RFC 4122 big-endian | Encode/decode mixed-endian fields and recompute both `partEntriesCrc32` and `headerCrc32` |
| **Cloned `system` ext4 UUID** | Block-cloning `system_b` to `system_a` leaves duplicate ext4 UUIDs on `/dev/sda6` and `/dev/sda7` | Run `sudo tune2fs -U random /dev/sda6 && sudo e2fsck -fn /dev/sda6` and verify distinct `blkid` UUIDs |
| **Android USB Host + SDM845** | Calling `setConfiguration()` or `setInterface()` breaks SDM845 PBL Bulk OUT while Bulk IN still works | Call `claimInterface(intf, true)` only; match both `0x3801:0x9008` and `0x05c6:0x9008` |
| **`abctl` Rollback Trap** | If the fallback slot lacks `successful=1`, exhausting 7 retries on the test slot drops into Fastboot/QDL instead of rolling back | Always run `sudo abctl --set_success` on your working slot before switching |
| **Windows Git Symlinks** | `core.symlinks=false` turns `/sbin/init -> /usr/comma/init` into a 15-byte text stub → kernel panic `error -8` (`ENOEXEC`) | Repair and assert all 18 AGNOS rootfs symlinks inside `Dockerfile.agnos` |
| **Mainline 7.x Software Reboot** | Legacy `reboot=warm` stalls on a black screen on mainline SDM845 (`PSCI SYSTEM_RESET2`) | Set `reboot=cold` in kernel cmdline (`PSCI_0_2_FN_SYSTEM_RESET`) |
| **Dual-Slot `/data` Isolation** | Both slots share `/data`; shared params/updates clobber the other stack | Route per-slot `/usr/comma/comma.sh`, isolate `PARAMS_ROOT` & `SCONS_CACHE`, set `DisableUpdates=1` & `AGNOS_VERSION=$(< /VERSION)` |

---

## Building the APK from Source

Requires JDK 11+ and Android SDK (`build-tools` + `android-35` platform) — no Gradle needed:

```powershell
# Windows
cd android
.\build_apk.ps1
```

```bash
# Linux / macOS
cd android
./build_apk.sh
```

## TCP Bridge Wire Protocol (`127.0.0.1:9008`)

Big-endian framed RPC over TCP with separate concurrent Bulk IN / Bulk OUT executors on the Android side:

- Request header: `[int32 reqId][uint8 cmd]`
  - `0x01` (`READ`): `[int32 maxLen][int32 timeoutMs]` → reply `[int32 reqId][int32 ret][byte[max(0,ret)]]`
  - `0x02` (`WRITE`): `[int32 timeoutMs][int32 dataLen][byte[dataLen]]` → reply `[int32 reqId][int32 ret]` (supports `dataLen=0` ZLP)
  - `0x03` (`INFO`): no body → reply `[int32 reqId][int32 maxPacketSizeIn]`
  - `0x04` (`PING`): no body → reply `[int32 reqId][int32 0]`

## Upstream Credits & License

- Core repository code: MIT License ([`LICENSE`](LICENSE)).
- `host/vendor/qdl/` is derived from [commaai/qdl.js](https://github.com/commaai/qdl.js) (MIT License), patched with canonical Qualcomm A/B Partition Type GUID swapping inspired by [PR #130](https://github.com/commaai/qdl.js/pull/130) and AGNOS `abctl`.
- The Qualcomm SDM845 Firehose loader (`programmer.bin`) is not bundled in git; both the Android app and host CLI fetch it directly from [commaai/flash](https://github.com/commaai/flash) and verify its SHA-256 (`5e9d300470a8046c26657277b47ce0fc5de8c1168719b98311aeda0c3ce2e013`).
