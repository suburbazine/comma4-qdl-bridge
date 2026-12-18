# Comma Four (SDM845) QDL Recovery & A/B Coexistence Gotchas

Field notes and verified fixes from recovering a Comma Four (`mici`) through an Android phone in Qualcomm QDL mode and running two distinct OS/software stacks side by side across Slot A and Slot B (for example, stock openpilot on Slot A and sunnypilot on Slot B, sharing `/data`).

---

## 1. Qualcomm GPT Partition Type GUID Swapping (`commaai/qdl.js` PR #130)

### The Failure
When switching active slots over QDL with upstream `commaai/qdl.js` (`master`), the tool updates the GPT A/B attribute bits (bits 48–55: `priority`, `active`, `tries`, `successful`, `unbootable`) and flips the UFS Boot LUN (`1` = `xbl_a`, `2` = `xbl_b`), **but does not swap Qualcomm's Partition Type GUIDs**.

Because AGNOS `abctl` tags inactive-slot partitions with Qualcomm's dormant GUID (`77036cd4-03d5-42bb-8ed1-37e5a88baa34`, or `4114b077-005d-4e12-ac8c-b493bda684fb` for `abl`), switching back to a previously inactive slot without restoring its active Partition Type GUIDs causes Qualcomm ABL to ignore `boot_<slot>`, `system_<slot>`, `abl_<slot>`, and `tz_<slot>` and drop straight back to Fastboot (`Press any key to shutdown`).

### The Fix (Canonical Active vs. Inactive GUID Table)
Every `_a`/`_b` partition across all 6 UFS LUNs (`0..5`, both Primary and Backup GPT) must be assigned its canonical active or dormant Partition Type GUID alongside the attribute bits and Boot LUN (`setbootablestoragedrive value="1|2"`):

| Base Partition | Active Slot Partition Type GUID | Inactive Slot Partition Type GUID |
|---|---|---|
| `boot` | `20117f86-e985-4357-b9ee-374bc1d8487d` | `77036cd4-03d5-42bb-8ed1-37e5a88baa34` (`TYPE_DORMANT`) |
| `system` | `97d7b011-54da-4835-b3c4-917ad6e73d74` | `77036cd4-03d5-42bb-8ed1-37e5a88baa34` (`TYPE_DORMANT`) |
| `abl` | `bd6928a1-4ce0-a038-4f3a-1495e3eddffb` | `4114b077-005d-4e12-ac8c-b493bda684fb` (ABL dormant) |
| `tz` | `a053aa7f-40b8-4b1c-ba08-2f68ac71a4f4` | `77036cd4-03d5-42bb-8ed1-37e5a88baa34` |
| `hyp` | `e1a6a689-0c8d-4cc6-b4e8-55a4320fbd8a` | `77036cd4-03d5-42bb-8ed1-37e5a88baa34` |
| `aop` | `d69e90a5-4cab-0071-f6df-ab977f141a7f` | `77036cd4-03d5-42bb-8ed1-37e5a88baa34` |
| `xbl` | `dea0ba2c-cbdd-4805-b4f9-f428251c3e98` | `dea0ba2c-cbdd-4805-b4f9-f428251c3e98` |
| `xbl_config` | `5a325ae4-4276-b66d-0add-3494df27706a` | `5a325ae4-4276-b66d-0add-3494df27706a` |
| `dsp` | `7efe5010-2a1a-4a1a-b8bc-990257813512` | `77036cd4-03d5-42bb-8ed1-37e5a88baa34` |
| `devcfg` | `f65d4b16-343d-4e25-aafc-be99b6556a6d` | `77036cd4-03d5-42bb-8ed1-37e5a88baa34` |
| `cmnlib` | `73471795-ab54-43f9-a847-4f72ea5cbef5` | `77036cd4-03d5-42bb-8ed1-37e5a88baa34` |
| `cmnlib64` | `8ea64893-1267-4a1b-947c-7c362acaad2c` | `77036cd4-03d5-42bb-8ed1-37e5a88baa34` |
| `keymaster` | `a11d2a7c-d82a-4c2f-8a01-1805240e6626` | `77036cd4-03d5-42bb-8ed1-37e5a88baa34` |
| `qupfw` | `21d1219f-2ed1-4ab4-930a-41a16ae75f7f` | `77036cd4-03d5-42bb-8ed1-37e5a88baa34` |
| `storsec` | `02db45fe-ad1b-4cb6-aecc-0042c637defa` | `77036cd4-03d5-42bb-8ed1-37e5a88baa34` |
| `bluetooth` | `6cb747f1-c2ef-4092-add0-ca39f79c7af4` | `77036cd4-03d5-42bb-8ed1-37e5a88baa34` |
| `modem` | `ebd0a0a2-b9e5-4433-87c0-68b6b72699c7` (`TYPE_BASIC`) | `77036cd4-03d5-42bb-8ed1-37e5a88baa34` |
| `sbl1` | `dea0ba2c-cbdd-4805-b4f9-f428251c3e98` | `ebd0a0a2-b9e5-4433-87c0-68b6b72699c7` |
| `rpm` | `098df793-d712-413d-9d4e-89d711772228` | `ebd0a0a2-b9e5-4433-87c0-68b6b72699c7` |
| `aboot` | `400ffdcd-22e0-47e7-9a23-f16ed9382388` | `ebd0a0a2-b9e5-4433-87c0-68b6b72699c7` |
| `mdtp` | `3878408a-e263-4b67-b878-6340b35b11e3` | `77036cd4-03d5-42bb-8ed1-37e5a88baa34` |
| `mdtpsecapp` | `ea02d680-8712-4552-a3be-e6087829c1e6` | `77036cd4-03d5-42bb-8ed1-37e5a88baa34` |
| `ImageFv` | `17911177-c9e6-4372-933c-804b678e666f` | `77036cd4-03d5-42bb-8ed1-37e5a88baa34` |

Both `android/.../GptEditor.java` and `host/vendor/qdl/gpt.js` implement this table (matching AGNOS `abctl` and open upstream [commaai/qdl.js PR #130](https://github.com/commaai/qdl.js/pull/130)) plus a generic fallback that swaps any unknown `_a`/`_b` dormant pair.

### UEFI GPT Mixed-Endian UUID/GUID Byte Formatting
When inspecting raw GPT sectors or writing custom recovery scripts, remember that UEFI GPT stores 16-byte GUIDs in **mixed-endian** order (not pure big-endian like RFC 4122 UUIDs):

- Bytes `0..3` (`time_low`): **little-endian `uint32`**
- Bytes `4..5` (`time_mid`): **little-endian `uint16`**
- Bytes `6..7` (`time_hi_and_version`): **little-endian `uint16`**
- Bytes `8..9` (`clock_seq`): **big-endian** (in byte order)
- Bytes `10..15` (`node`): **big-endian** (in byte order)

For example, the `boot` active GUID `20117f86-e985-4357-b9ee-374bc1d8487d` appears on disk as:
```text
86 7f 11 20  85 e9  57 43  b9 ee  37 4b c1 d8 48 7d
```
If you write RFC 4122 big-endian bytes into a GPT entry, the CRC-32 will still validate, **but ABL will not recognize the partition type**. Always encode/decode with mixed-endian field layout and recompute both `partEntriesCrc32` (header offset `88`) and `headerCrc32` (header offset `16`, zeroed before hashing) for **both** primary (`LBA 1`) and backup (`alternateLba`) GPTs.

---

## 2. Duplicate ext4 Filesystem UUID When Cloning `system_b` ↔ `system_a`

### The Failure
A fast, reliable way to repair or bootstrap an A/B slot is to clone a live read-only rootfs directly onto the inactive slot (e.g., copying `/dev/sda7` (`system_b`) to `/dev/sda6` (`system_a`)). Doing a raw block copy duplicates the exact **ext4 superblock UUID** onto both slots.

With two UFS partitions sharing an identical ext4 UUID:
- `/dev/disk/by-uuid/<uuid>` becomes non-deterministic across boots.
- `blkid`, `systemd` mount units, and initramfs/root-by-UUID helpers can bind the wrong slot or fail fsck/mount checks.

### The Fix
Immediately after cloning `system` onto the inactive slot (while it is unmounted), assign a fresh ext4 UUID and run a read-only integrity check:

```bash
sudo tune2fs -U random /dev/sda6
sudo e2fsck -fn /dev/sda6
blkid /dev/sda6 /dev/sda7
```

Confirm that `/dev/sda6` (`system_a`) and `/dev/sda7` (`system_b`) report **two distinct `UUID="..."` values** before mounting or booting the cloned slot.

---

## 3. Android USB-OTG & SDM845 PBL QDL Gotchas

### Custom Comma Four USB VID (`0x3801:0x9008`)
Standard Qualcomm EDL devices use `VID 0x05c6 / PID 0x9008`, but the Comma Four enumerates in QDL mode as **`VID 0x3801 / PID 0x9008`** (`14337:36872`). Android's `device_filter.xml` and host USB filters must match **both** `0x3801:0x9008` and `0x05c6:0x9008`.

### Never Call `setConfiguration()` or `setInterface()` on SDM845 PBL
In Android's `UsbDeviceConnection` API, calling `conn.setConfiguration(...)` or `conn.setInterface(...)` before `claimInterface(intf, true)` breaks Qualcomm SDM845 Primary Bootloader's Bulk OUT endpoint.
- Symptom: Bulk IN reads the 48-byte `SAHARA_HELLO_REQ` in ~1 ms, while every Bulk OUT write times out.
- Fix: Only call `conn.claimInterface(intf, true)`. Do not send redundant `SET_CONFIGURATION(1)` or `SET_INTERFACE(0, 0)`.

### Sahara Idle Timeout & Reset Re-Entry
- If the Comma Four sits idle in QDL mode for too long (or after a failed Sahara handshake), PBL stops responding on both endpoints until a **full 3-second power drain** (all cables unplugged) and fresh replug.
- After sending Firehose `<power value="reset" />` while still plugged into a USB host (phone or PC), the Comma Four resets straight back into QDL. Always unplug from the USB host and reconnect normal OBD-C / car power to boot into Linux.

### USB 3.0 Hubs vs. Direct Cables
Qualcomm SDM845 Fastboot and QDL frequently stall or drop with `"Press any key to shutdown"` behind USB 3.0 hubs (especially PD hubs that attempt USB-C role negotiation). Prefer a straight-through USB-C cable or a USB 2.0 host port with the Android phone acting as USB Host.

### Firehose `program` Sector Padding & Zero-Length Packet (ZLP)
When writing GPT sectors or images via Firehose `<program ... />` with `ZLPAwareHost="1"`, always pad payloads to a multiple of `4096` bytes (`SECTOR_SIZE_IN_BYTES`) and transmit a **Zero-Length Packet** (`bulkTransfer` length `0`) after each payload block before waiting for the post-write `<response value="ACK" />`.

---

## 4. `abctl` Slot Protection & ABL Auto-Rollback

### The Trap
Qualcomm ABL only rolls back automatically to the alternate slot when the fallback slot has **`successful=1`** (or remaining retries). If you test a new OS on Slot B without ever running `sudo abctl --set_success` on Slot B, and later flash a broken image to Slot A:
1. Slot A boots and fails 7 times (`tries: 7 → 0`), and ABL marks Slot A `unbootable=1`.
2. ABL checks Slot B — sees `successful=0` (and if retries were spent, `tries=0`) — and instead of booting Slot B, drops straight into **Fastboot (`Press any key to shutdown`) / QDL**.

### The Rule
Before switching to an experimental slot, always mark your proven working slot successful and verify its attributes:

```bash
sudo abctl --set_success
```

Verify the active slot reads `pri=3 active=1 tries=6 success=1 unboot=0`. With `success=1` set on the known-good slot, a bad flash on the other slot can be recovered anywhere in ~45 seconds with 7 power cycles (unplugging just after the comma logo appears each time) with no PC or phone needed.

---

## 5. Windows `core.symlinks=false` Git-Symlink Hazard (`/sbin/init error -8`)

### The Failure
Building an AGNOS `system.img` from a Windows git checkout where `core.symlinks=false` converts every POSIX symlink under `userspace/root/` into a plain-text file containing the link target path (for example, `/usr/sbin/init` becomes a 15-byte text file containing `"/usr/comma/init"`).

The kernel boots, mounts `system_a` cleanly, and immediately panics:
```text
Failed to execute /sbin/init, error -8
```
(`-8` = `ENOEXEC`, Exec format error, because the kernel tried to `execve` a 15-byte plain-text string.)

### The Fix
In `Dockerfile.agnos`, right after copying `userspace/root`, explicitly repair and assert all 18 AGNOS rootfs overlay symlinks inside the container image:

```dockerfile
RUN set -e; \
    for spec in \
      "/usr/sbin/init:/usr/comma/init" \
      "/usr/lib64/ld-linux-aarch64.so.1:/lib/ld-linux-aarch64.so.1" \
      "/usr/lib/firmware/updates:/firmware/image" \
      "/usr/comma/shims/pip3:pip" \
      "/usr/lib/systemd/system/adbd.service.d/background.conf:/dev/null" \
      "/usr/lib/systemd/system/boot.service.d/background.conf:/dev/null" \
      "/usr/lib/systemd/system/comma.service.d/background.conf:/dev/null" \
      "/usr/lib/systemd/system/magic.service.d/background.conf:/dev/null" \
      "/system/rfs/msm/adsp/hlos:/data/persist/hlos_rfs/shared" \
      "/system/rfs/msm/adsp/ramdumps:/data/tombstones/lpass" \
      "/system/rfs/msm/adsp/readonly/firmware:/firmware" \
      "/system/rfs/msm/adsp/readwrite:/data/persist/rfs/msm/adsp" \
      "/system/rfs/msm/adsp/shared:/data/persist/rfs/shared" \
      "/system/rfs/msm/mpss/hlos:/data/persist/hlos_rfs/shared" \
      "/system/rfs/msm/mpss/ramdumps:/data/tombstones/modem" \
      "/system/rfs/msm/mpss/readonly/firmware:/firmware" \
      "/system/rfs/msm/mpss/readwrite:/data/persist/rfs/msm/mpss" \
      "/system/rfs/msm/mpss/shared:/data/persist/rfs/shared"; do \
      path="${spec%%:*}"; target="${spec#*:}"; \
      if [ ! -L "$path" ]; then \
        mkdir -p "$(dirname "$path")" && rm -f "$path" && ln -sfn "$target" "$path"; \
      fi; \
    done; \
    test -L /sbin/init && test "$(readlink /sbin/init)" = "/usr/comma/init" && test -x /usr/comma/init
```

---

## 6. Mainline Linux 7.x Software Reboot Stall (`reboot=warm` → `reboot=cold`)

### The Failure
Carrying legacy 4.9 AGNOS's `reboot=warm` kernel command-line parameter into mainline Linux 7.x on SDM845 triggers PSCI v1.1 `SYSTEM_RESET2` warm reset instead of `PSCI_0_2_FN_SYSTEM_RESET` cold reset. On SDM845, warm reset frequently stalls on a black screen without rebooting — especially right after `abctl --set_active` switches the UFS Boot LUN — requiring a physical power unplug to recover.

### The Fix
Change `reboot=warm` to `reboot=cold` in the kernel boot cmdline (`build_kernel.sh`), and verify live on-device:
```bash
cat /proc/cmdline | tr ' ' '\n' | grep reboot
cat /sys/kernel/reboot/mode   # expected: cold
```
With `reboot=cold`, both `sudo reboot` over SSH and UI **Switch to Slot A / B** reboot cleanly hands-free without pulling OBD-C power.

---

## 7. Running Two Stacks Cleanly Across Slot A & Slot B (Shared `/data`)

Because Slot A (`system_a`, `/dev/sda6`) and Slot B (`system_b`, `/dev/sda7`) share the single `/data` (`userdata`) partition, running two distinct driving stacks (e.g., Slot A = stock openpilot, Slot B = sunnypilot) without cross-contamination requires five isolations:

1. **Per-slot `/usr/comma/comma.sh` entrypoint dispatch:**
   - Keep Slot B's `/usr/comma/comma.sh` launching `/data/openpilot-mainline` (or `/data/openpilot`).
   - Edit only Slot A's `/usr/comma/comma.sh` (mounted rw temporarily from Slot B) to exec `/data/continue.sh`, which launches `/data/openpilot-stock`.
2. **Isolated params & build cache per slot:**
   In Slot A's `/data/continue.sh`, export isolated paths so neither stack overwrites the other's parameters or compiled artifacts:
   ```bash
   export PARAMS_ROOT=/data/params-stock
   export SCONS_CACHE=/data/scons_cache_stock
   export AGNOS_VERSION="$(cat /VERSION)"
   ```
3. **Prevent cross-slot OTA stomping:**
   Set `DisableUpdates=1` in the isolated params directory (`PARAMS_ROOT`) and match `AGNOS_VERSION` to `/VERSION` so neither slot's updater overwrites the alternate slot's `boot`/`system` partitions.
4. **Shared networking on both slots:**
   Mirror NetworkManager's `10-globally-managed-devices.conf` (allowing WireGuard `wg0` and USB tethering `rndis_host` / `cdc_ncm`) on both `system_a` and `system_b`, sharing `/data/etc/netplan` so Wi-Fi, VPN, and USB networking come up identically regardless of active slot.
5. **Safe in-UI slot switching + low-RAM on-device builds:**
   - Guard any UI **Switch to Slot A / B** control behind a slide-to-confirm prompt and a stopped-vehicle (`IsOffroad` / `vEgo == 0`) check running `sudo abctl --set_active <0|1> && sudo reboot`.
   - When compiling the second checkout on a 4 GB Comma Four while the active slot is running, use `scons -u -j1` with a temporary 2 GB swapfile under `/data/tmp/build.swap` (removed immediately after build) to avoid tripping the OOM killer on heavy Kalman filter targets (`libcar.so`, `libpose.so`).
   - On Comma Four, `/dev/sda2` (`/persist`) is `squashfs` — mount it without `discard` in `/usr/comma/boot.sh` so `/persist/comma/dwo_gamma_curves` mounts cleanly on mainline Linux.

---

## 8. Bonus SDM845 Mainline `boot.img` & `900E` Notes

- **ABL `UNCOMPRESSED_IMG` + appended DTB header:** Qualcomm SDM845 ABL expects the uncompressed ARM64 kernel prefixed with `UNCOMPRESSED_IMG` + `u32_le img_len`, followed immediately by the compiled DTB (`0xd00dfeed`) containing `qcom,msm-id` and `qcom,board-id = <0x22 0>`, packaged as an `ANDROID!` boot image (`4096` page size, `0x80008000` load address) and RSA-signed against `vble-qti.key`.
- **`900E` TrustZone Crashdumps:** On mainline SDM845, probing TrustZone-locked registers before matching firmware/SCM setup (or leaving `rmtfs_mem` overlapping TZ-protected regions) triggers an instant `900E` crashdump. Keep `qcom_scm` `download_mode=off` once stable so crashes reboot instead of stranding the device in `900E`.
