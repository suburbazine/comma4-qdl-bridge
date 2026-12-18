---
name: comma4-qdl-recovery
description: Recover, inspect, or switch A/B boot slots on a Qualcomm SDM845 Comma Four (mici) in QDL/EDL mode (3801:9008 / 05c6:9008) using C4 QDL Bridge on an Android phone over ADB + TCP port 9008. Use when a Comma Four is stuck in QDL (9008), Qualcomm Crashdump (900E), Fastboot ("Press any key to shutdown"), `/sbin/init error -8` (ENOEXEC), or an A/B slot boot loop.
---

# Comma Four QDL Recovery Skill (`comma4-qdl-bridge`)

Use this skill when driving a Comma Four (Qualcomm SDM845 / `mici`) recovery from an agent harness through an Android phone running **C4 QDL Bridge** (`com.suburbazine.fastbootfix`).

## When to Use

- Comma Four fails to boot after an OS/kernel flash or A/B slot switch.
- Device drops to Fastboot (`Press any key to shutdown`) or Qualcomm QDL/EDL (`3801:9008` / `05c6:9008`) or Crashdump (`900E`).
- Upstream `commaai/qdl.js` flipped active slot flags without swapping Qualcomm Partition Type GUIDs, leaving the target slot tagged dormant (`77036cd4-...`).
- You need to inspect UFS GPT A/B attributes, back up GPT sectors, switch active slot safely, or flash `boot_a`/`boot_b`/`abl_a`/`abl_b` over an Android phone USB-OTG bridge without Windows WinUSB/Zadig drivers.

## Hard Safety Rules

1. **Always inspect before writing.** Run `--doctor --json` and `--inspect --json` first to confirm which slot is intact and whether dormant GUIDs or exhausted retries caused the failure.
2. **Never wipe or overwrite `/data` (`userdata`), `persist`, `modemst1`, `modemst2`, or `fsg`.** Slot recovery only modifies GPT A/B entries and the UFS Boot LUN (`1` = Slot A, `2` = Slot B).
3. **Confirm destructive flashes explicitly.** Switching active slot (`--set-active a|b`) is non-destructive to partition contents. Flashing a partition (`--flash <part> <img`) overwrites that partition; verify partition name, slot (`_a` vs `_b`), and SHA-256 before flashing.
4. **Back up GPT tables before experimental changes.** Use `--backup-gpt <dir>` if GPT corruption is suspected.
5. **Respect Sahara state and USB host reset behavior:**
   - If `qdl-bridge.mjs` reports a Sahara timeout or no hello packet, ask the user to unplug all cables from the Comma Four for 3 seconds (full power drain), replug the phone USB-C cable, tap **Allow** on Android's USB prompt if shown, and immediately re-run.
   - After `--reset`, if the Comma Four stays plugged into the phone's USB host, it will re-enter QDL. Instruct the user to unplug from the phone and reconnect normal OBD-C / car power to boot.

## Prerequisites & Setup

1. **Android phone connected to Comma Four over USB-OTG** (prefer a straight-through USB-C or USB 2.0 cable; avoid USB 3.0 hubs with PD host reversal).
2. **ADB access to the Android phone** (over Wi-Fi ADB `adb connect <phone-ip>:<port>` or a second connection).
3. **Install or launch `C4 QDL Bridge`** (`com.suburbazine.fastbootfix`) on the phone:
   ```bash
   adb shell monkey -p com.suburbazine.fastbootfix -c android.intent.category.LAUNCHER 1
   ```
   Confirm the phone screen shows `USB: 3801:9008` (or `05C6:9008`) and `BRIDGE: :9008 ON`. You can also check `logcat`:
   ```bash
   adb logcat -d -s C4QdlBridge:I | tail -n 20
   ```
4. **Forward TCP port `9008` from host to phone:**
   ```bash
   adb forward tcp:9008 tcp:9008
   ```
5. **Ensure host CLI dependencies are installed** inside the repo's `host/` directory:
   ```bash
   cd host && npm install
   ```

## Step-by-Step Recovery Workflow (Harness Mode)

Always pass `--json` when parsing results programmatically (`stdout` emits a single JSON document; progress logs go to `stderr`).

### Step 1: Pre-Flight Doctor Check (Safe, Read-Only, No Sahara I/O)

```bash
node host/qdl-bridge.mjs --doctor --json
```

Verify `"ok": true`, `"bridge.connected": true`, and `"programmer.verified": true`.
- If `bridge.connected` is `false`: re-run `adb forward tcp:9008 tcp:9008` and verify `C4 QDL Bridge` is open in the foreground on the phone with USB permission granted.
- If `programmer.exists` is `false`: add `--fetch-programmer` on the next command to download and SHA-256 verify `programmer.bin` (`5e9d3004...`) from `commaai/flash`.

### Step 2: Inspect A/B Slots & Partition Type GUIDs

```bash
node host/qdl-bridge.mjs --fetch-programmer --inspect --json
```

Check the JSON output:
- `before.activeSlot`: currently active boot slot (`"a"` or `"b"`).
- `before.dormantGuidWarnings`: non-empty list means active partitions still carry `77036cd4-03d5-42bb-8ed1-37e5a88baa34` (or `4114b077-...` for `abl`), which causes Qualcomm ABL to reject the slot and drop to Fastboot.
- `before.partitions`: inspect `boot_a` / `boot_b` flags (`priority`, `active`, `tries`, `successful`, `unbootable`).

### Step 3: Optional GPT Backup

```bash
node host/qdl-bridge.mjs --backup-gpt ./gpt-backup --json
```

### Step 4: Recover Target Slot (Canonical GUIDs + Boot LUN + Reset)

To recover Slot B (for example, sunnypilot on `_b`) or Slot A:

```bash
node host/qdl-bridge.mjs --fetch-programmer --set-active b --reset --json
```

Verify in the returned JSON:
- `after.dormantGuidWarnings` is empty (`[]`).
- Target `boot_<slot>` has `active: true`, `priority: 3`, `tries: 7`, `unbootable: false`, and type `20117f86-e985-4357-b9ee-374bc1d8487d`.
- Target `system_<slot>` has type `97d7b011-54da-4835-b3c4-917ad6e73d74`.
- Target `abl_<slot>` has type `bd6928a1-4ce0-a038-4f3a-1495e3eddffb`.
- `bootLun` is `1` (Slot A) or `2` (Slot B), and `resetSent` is `true`.

Then tell the user: **Unplug the Comma Four from the phone and plug it into normal OBD-C / car power.**

### Step 5: Optional Partition Flash Over QDL Bridge

If a specific partition (such as `boot_a` or `boot_b`) must be reflashed directly over QDL:

```bash
node host/qdl-bridge.mjs --fetch-programmer --flash boot_b /path/to/boot.img --set-active b --reset --json
```

## Post-Boot Hardening Checklist (Once Linux Is Up Over SSH/ADB)

After the Comma Four boots back into the recovered slot:

1. **Permanently protect the known-good slot** so ABL will always roll back to it automatically if the other slot fails:
   ```bash
   sudo abctl --set_success
   sudo abctl --boot_slot
   ```
2. **If cloning `system_b` to `system_a` (or vice versa), randomize the cloned ext4 UUID** so both slots never share a duplicate filesystem UUID:
   ```bash
   sudo tune2fs -U random /dev/sda6
   sudo e2fsck -fn /dev/sda6
   blkid /dev/sda6 /dev/sda7
   ```
3. **Confirm `reboot=cold` on mainline Linux 7.x kernels** (`cat /proc/cmdline`) so software `sudo reboot` and UI slot switching do not hang on a black screen without a power cycle.
4. **If Slot A failed with `/sbin/init error -8` (`ENOEXEC`)**, verify `/sbin/init` on that `system` partition is a real POSIX symlink to `/usr/comma/init` rather than a 15-byte plain-text Windows git symlink stub.

## Quick Failure Lookup

| Symptom | Root Cause | Action |
|---|---|---|
| Bulk IN reads `SAHARA_HELLO_REQ`, Bulk OUT times out | Android app called `setConfiguration()` or `setInterface()` on SDM845 PBL | Use `C4 QDL Bridge` v1.0.0+ (`claimInterface` only) |
| Both Bulk IN and OUT time out immediately | Stale Sahara session after sitting idle in QDL | Unplug Comma Four for 3s, replug phone USB, retry immediately |
| Slot switched via QDL, still drops to Fastboot | Active partitions still have dormant GUID `77036cd4-...` | Re-run `--set-active <a\|b> --reset` with this patched CLI |
| `"Press any key to shutdown"` on USB hub | SDM845 Fastboot/QDL unstable on USB 3.0 hubs | Switch to straight-through cable or USB 2.0 port |
| Re-enters QDL right after `--reset` | Still connected to phone USB host | Unplug from phone and connect normal OBD-C power |
| Boots kernel, panics `Failed to execute /sbin/init, error -8` | Windows `core.symlinks=false` turned `/sbin/init` into text stub | Repair symlinks in `Dockerfile.agnos` or clone live proven slot |
