#!/usr/bin/env node
import crypto from "node:crypto";
import fs from "node:fs";
import net from "node:net";
import path from "node:path";
import readline from "node:readline";
import { fileURLToPath } from "node:url";
import { qdlDevice } from "./vendor/qdl/qdl.js";
import { concatUint8Array } from "./vendor/qdl/utils.js";

const __dirname = path.dirname(fileURLToPath(import.meta.url));

const PROGRAMMER_URL = "https://raw.githubusercontent.com/commaai/flash/master/src/QDL/programmer.bin";
const PROGRAMMER_SHA256 = "5e9d300470a8046c26657277b47ce0fc5de8c1168719b98311aeda0c3ce2e013";
const TYPE_DORMANT = "77036cd4-03d5-42bb-8ed1-37e5a88baa34";
const TYPE_ABL_DORMANT = "4114b077-005d-4e12-ac8c-b493bda684fb";

const CMD_READ = 0x01;
const CMD_WRITE = 0x02;
const CMD_INFO = 0x03;
const CMD_PING = 0x04;
const WRITE_CHUNK = 16384;

let JSON_MODE = false;
function log(msg) {
  if (JSON_MODE) {
    process.stderr.write(`${msg}\n`);
  } else {
    process.stdout.write(`${msg}\n`);
  }
}

class TcpUsbBridge {
  constructor(host = "127.0.0.1", port = 9008) {
    this.host = host;
    this.port = port;
    this.socket = null;
    this.maxSize = 512;
    this.nextReqId = 1;
    this.pending = new Map();
    this.rxBuf = Buffer.alloc(0);
  }

  get connected() {
    return this.socket !== null && !this.socket.destroyed;
  }

  async connect() {
    await new Promise((resolve, reject) => {
      const sock = net.createConnection({ host: this.host, port: this.port }, () => {
        sock.setNoDelay(true);
        this.socket = sock;
        resolve();
      });
      sock.on("error", (err) => {
        for (const p of this.pending.values()) p.reject(err);
        this.pending.clear();
        reject(err);
      });
      sock.on("close", () => {
        const err = new Error("TCP bridge closed");
        for (const p of this.pending.values()) p.reject(err);
        this.pending.clear();
        this.socket = null;
      });
      sock.on("data", (chunk) => {
        this.rxBuf = Buffer.concat([this.rxBuf, chunk]);
        this.#drainRx();
      });
    });

    const info = await this.#rpc(CMD_INFO, Buffer.alloc(0), false);
    if (info.ret > 0) this.maxSize = info.ret;
    log(`[bridge] Connected to ${this.host}:${this.port} (maxPacketSize=${this.maxSize})`);
  }

  async ping() {
    const t0 = performance.now();
    const res = await this.#rpc(CMD_PING, Buffer.alloc(0), false);
    return { ok: res.ret === 0, rttMs: Number((performance.now() - t0).toFixed(2)), maxPacketSize: this.maxSize };
  }

  close() {
    if (this.socket) {
      this.socket.destroy();
      this.socket = null;
    }
  }

  #drainRx() {
    while (this.rxBuf.length >= 8) {
      const reqId = this.rxBuf.readInt32BE(0);
      const ret = this.rxBuf.readInt32BE(4);
      const entry = this.pending.get(reqId);
      if (!entry) {
        this.rxBuf = this.rxBuf.subarray(8);
        continue;
      }
      const payloadLen = entry.hasPayload && ret > 0 ? ret : 0;
      if (this.rxBuf.length < 8 + payloadLen) return;
      const payload = payloadLen > 0
        ? new Uint8Array(this.rxBuf.subarray(8, 8 + payloadLen))
        : new Uint8Array(0);
      this.rxBuf = this.rxBuf.subarray(8 + payloadLen);
      this.pending.delete(reqId);
      entry.resolve({ ret, payload });
    }
  }

  #rpc(cmd, body, hasPayload) {
    if (!this.connected) return Promise.reject(new Error("USB bridge not connected"));
    const reqId = this.nextReqId++;
    const hdr = Buffer.alloc(5);
    hdr.writeInt32BE(reqId, 0);
    hdr.writeUInt8(cmd, 4);
    const frame = body.length > 0 ? Buffer.concat([hdr, body]) : hdr;
    return new Promise((resolve, reject) => {
      this.pending.set(reqId, { resolve, reject, hasPayload });
      this.socket.write(frame, (err) => {
        if (err) {
          this.pending.delete(reqId);
          reject(err);
        }
      });
    });
  }

  async read(length = 0) {
    if (!this.connected) throw new Error("USB - Not connected");
    if (length > 0) {
      const chunks = [];
      let received = 0;
      let emptyCount = 0;
      do {
        const chunk = await this.read(0);
        if (chunk.byteLength > 0) {
          chunks.push(chunk);
          received += chunk.byteLength;
          emptyCount = 0;
        } else {
          emptyCount++;
          if (emptyCount >= 5) break;
        }
      } while (received < length);
      return chunks.length ? concatUint8Array(chunks) : new Uint8Array(0);
    }
    const body = Buffer.alloc(8);
    body.writeInt32BE(this.maxSize, 0);
    body.writeInt32BE(800, 4);
    const { ret, payload } = await this.#rpc(CMD_READ, body, true);
    if (ret <= 0) return new Uint8Array(0);
    return payload;
  }

  async write(data, wait = true) {
    if (!this.connected) throw new Error("USB - Not connected");
    const u8 = data instanceof Uint8Array ? data : new Uint8Array(data);
    const timeoutMs = wait ? 5000 : 1500;
    if (u8.byteLength === 0) {
      const body = Buffer.alloc(8);
      body.writeInt32BE(timeoutMs, 0);
      body.writeInt32BE(0, 4);
      const { ret } = await this.#rpc(CMD_WRITE, body, false);
      if (wait && ret < 0) throw new Error(`USB ZLP write failed: ${ret}`);
      return;
    }
    let offset = 0;
    while (offset < u8.byteLength) {
      const chunk = u8.subarray(offset, offset + WRITE_CHUNK);
      offset += chunk.byteLength;
      const body = Buffer.alloc(8 + chunk.byteLength);
      body.writeInt32BE(timeoutMs, 0);
      body.writeInt32BE(chunk.byteLength, 4);
      body.set(chunk, 8);
      const { ret } = await this.#rpc(CMD_WRITE, body, false);
      if (wait && ret < 0) throw new Error(`USB write failed (${chunk.byteLength}B): ${ret}`);
    }
  }
}

function decodeAB(attrHex) {
  const a = BigInt(attrHex);
  return {
    priority: Number((a >> 48n) & 0x3n),
    active: ((a >> 50n) & 1n) !== 0n,
    tries: Number((a >> 51n) & 0x7n),
    successful: ((a >> 54n) & 1n) !== 0n,
    unbootable: ((a >> 55n) & 1n) !== 0n,
  };
}

function hasDormantGuidBug(name, typeGuid, active) {
  if (!active) return false;
  const g = typeGuid.toLowerCase();
  if (g === TYPE_DORMANT) return true;
  if (name.startsWith("abl_") && g === TYPE_ABL_DORMANT) return true;
  return false;
}

async function collectSlotState(qdl, allAb = false) {
  const partitions = [];
  const dormantGuidWarnings = [];
  let activeSlot = null;

  for (const lun of qdl.firehose.luns) {
    const gpt = await qdl.getGpt(lun, 1n);
    for (const p of gpt.getPartitions()) {
      if (!p.name.endsWith("_a") && !p.name.endsWith("_b")) continue;
      const f = decodeAB(p.attributes);
      const dormantBug = hasDormantGuidBug(p.name, p.type, f.active);
      if (dormantBug) dormantGuidWarnings.push({ lun, name: p.name, type: p.type });
      if (p.name === "boot_a" && f.active) activeSlot = "a";
      if (p.name === "boot_b" && f.active) activeSlot = "b";

      if (
        !allAb &&
        !p.name.startsWith("boot_") &&
        !p.name.startsWith("system_") &&
        !p.name.startsWith("abl_") &&
        !p.name.startsWith("xbl_") &&
        !p.name.startsWith("tz_")
      ) {
        continue;
      }
      partitions.push({
        lun,
        name: p.name,
        type: p.type,
        uniqueGuid: p.uuid,
        startLba: p.start.toString(),
        sectors: p.sectors.toString(),
        ...f,
        dormantGuidBug: dormantBug,
      });
    }
  }
  return { activeSlot, partitions, dormantGuidWarnings };
}

function printSlotState(state) {
  for (const p of state.partitions) {
    const warn = p.dormantGuidBug ? "  <-- DORMANT GUID BUG!" : "";
    log(
      `  LUN ${p.lun}  ${p.name.padEnd(14)} type=${p.type}  active=${String(p.active).padEnd(5)} ` +
      `pri=${p.priority} tries=${p.tries} succ=${p.successful ? 1 : 0} unboot=${p.unbootable ? 1 : 0}${warn}`
    );
  }
  if (state.dormantGuidWarnings.length > 0) {
    log(
      `\n  [WARNING] ${state.dormantGuidWarnings.length} active partition(s) still carry DORMANT type GUIDs. ` +
      `Run '--set-active <a|b>' to repair.`
    );
  }
}

async function backupGpts(qdl, outDir) {
  fs.mkdirSync(outDir, { recursive: true });
  const files = [];
  for (const lun of qdl.firehose.luns) {
    const primary = await qdl.getGpt(lun, 1n);
    const pHdr = await qdl.firehose.cmdReadBuffer(lun, 1n, 1);
    const pEnt = await qdl.firehose.cmdReadBuffer(lun, primary.partEntriesStartLba, primary.partEntriesSectors);
    const pFile = path.join(outDir, `lun${lun}_primary.bin`);
    fs.writeFileSync(pFile, Buffer.concat([Buffer.from(pHdr), Buffer.from(pEnt)]));

    const bHdr = await qdl.firehose.cmdReadBuffer(lun, primary.alternateLba, 1);
    const backup = await qdl.getGpt(lun, primary.alternateLba);
    const bEnt = await qdl.firehose.cmdReadBuffer(lun, backup.partEntriesStartLba, backup.partEntriesSectors);
    const bFile = path.join(outDir, `lun${lun}_backup.bin`);
    fs.writeFileSync(bFile, Buffer.concat([Buffer.from(bHdr), Buffer.from(bEnt)]));
    files.push(pFile, bFile);
  }
  return files;
}

function checkProgrammer(progPath) {
  if (!fs.existsSync(progPath)) {
    return { exists: false, verified: false, path: progPath };
  }
  const buf = fs.readFileSync(progPath);
  const sha = crypto.createHash("sha256").update(buf).digest("hex");
  return { exists: true, verified: sha === PROGRAMMER_SHA256, bytes: buf.length, sha256: sha, path: progPath };
}

async function ensureProgrammer(progPath, allowDownload) {
  const status = checkProgrammer(progPath);
  if (!status.exists) {
    if (!allowDownload) {
      throw new Error(
        `Missing Firehose programmer at ${progPath}.\n` +
        `Pass --fetch-programmer to download and verify it from commaai/flash, or specify --programmer <path>.`
      );
    }
    log(`[programmer] Downloading from ${PROGRAMMER_URL}...`);
    const res = await fetch(PROGRAMMER_URL);
    if (!res.ok) throw new Error(`Download failed: HTTP ${res.status}`);
    const buf = Buffer.from(await res.arrayBuffer());
    const sha = crypto.createHash("sha256").update(buf).digest("hex");
    if (sha !== PROGRAMMER_SHA256) {
      throw new Error(`SHA-256 mismatch for programmer.bin: got ${sha}, expected ${PROGRAMMER_SHA256}`);
    }
    fs.writeFileSync(progPath, buf);
    log(`[programmer] Verified SHA-256 ${sha.slice(0, 16)}... -> ${progPath}`);
  } else if (!status.verified) {
    throw new Error(`SHA-256 mismatch for ${progPath}: got ${status.sha256}, expected ${PROGRAMMER_SHA256}`);
  }
  const buf = fs.readFileSync(progPath);
  return buf.buffer.slice(buf.byteOffset, buf.byteOffset + buf.byteLength);
}

function usage() {
  console.log(`Usage: node qdl-bridge.mjs [options]

Connection & Loader:
  --host <ip>                Bridge host (default: 127.0.0.1 after 'adb forward tcp:9008 tcp:9008')
  --port <port>              Bridge TCP port (default: 9008)
  --programmer <path>        Path to SDM845 Firehose programmer.bin (default: ./programmer.bin)
  --fetch-programmer         Download and SHA-256 verify programmer.bin from commaai/flash if missing

Operations:
  --doctor                   Check programmer.bin + TCP bridge PING/INFO health (does not touch QDL)
  --inspect                  Dump active/inactive GPT Partition Type GUIDs and A/B flags (default)
  --all-ab                   Include all _a/_b partitions in inspect output
  --backup-gpt <dir>         Dump primary + backup GPT sectors for all UFS LUNs into <dir>
  --set-active <a|b>         Set active slot with canonical Qualcomm Partition Type GUIDs + UFS Boot LUN
  --flash <part> <file>      Flash raw or Android sparse image to partition (e.g. boot_b boot.img)
  --reset                    Send Firehose hardware reset after operation
  --repl                     Launch interactive recovery terminal (c4-qdl>)
  --json                     Emit machine-readable JSON on stdout (progress logs go to stderr)
  -h, --help                 Show this help
`);
}

function parseArgs(argv) {
  const opts = {
    host: "127.0.0.1",
    port: 9008,
    programmer: path.join(__dirname, "programmer.bin"),
    fetchProgrammer: false,
    doctor: false,
    setActive: null,
    backupGptDir: null,
    flashPart: null,
    flashFile: null,
    reset: false,
    repl: false,
    allAb: false,
    json: false,
    help: false,
  };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === "-h" || a === "--help") opts.help = true;
    else if (a === "--host") opts.host = argv[++i];
    else if (a === "--port") opts.port = Number(argv[++i]);
    else if (a === "--programmer") opts.programmer = argv[++i];
    else if (a === "--fetch-programmer") opts.fetchProgrammer = true;
    else if (a === "--doctor") opts.doctor = true;
    else if (a === "--set-active") opts.setActive = argv[++i]?.toLowerCase();
    else if (a === "--backup-gpt") opts.backupGptDir = argv[++i];
    else if (a === "--flash") {
      opts.flashPart = argv[++i];
      opts.flashFile = argv[++i];
    }
    else if (a === "--reset") opts.reset = true;
    else if (a === "--repl") opts.repl = true;
    else if (a === "--all-ab") opts.allAb = true;
    else if (a === "--json") opts.json = true;
    else if (a === "--inspect") { /* default */ }
    else throw new Error(`Unknown option: ${a}`);
  }
  if (opts.setActive !== null && opts.setActive !== "a" && opts.setActive !== "b") {
    throw new Error(`--set-active expects 'a' or 'b', got '${opts.setActive}'`);
  }
  if ((opts.flashPart && !opts.flashFile) || (!opts.flashPart && opts.flashFile)) {
    throw new Error("--flash requires <partition> <file>");
  }
  return opts;
}

async function runRepl(qdl, cdc) {
  console.log("\nInteractive C4 QDL Recovery Console. Type 'help' for commands.\n");
  const rl = readline.createInterface({ input: process.stdin, output: process.stdout, prompt: "c4-qdl> " });
  rl.prompt();

  for await (const line of rl) {
    const trimmed = line.trim();
    if (!trimmed) {
      rl.prompt();
      continue;
    }
    const parts = trimmed.split(/\s+/);
    const cmd = parts[0].toLowerCase();
    try {
      if (cmd === "quit" || cmd === "exit" || cmd === "q") {
        break;
      } else if (cmd === "help") {
        console.log(`Commands:
  ping                   Check TCP bridge RTT and packet size
  inspect [all]          Show GPT Partition Type GUIDs, A/B flags, and dormant GUID warnings
  recover a | recover b  Set active slot + fix canonical GUIDs + verify + reset
  set-active a | b       Set active slot + fix canonical GUIDs + verify (without reset)
  backup-gpt <dir>       Save primary + backup GPT bins for all UFS LUNs
  flash <part> <file>    Flash raw or sparse image to partition (e.g. flash boot_b boot.img)
  storage                Query UFS storage info JSON from Firehose
  reset                  Send Firehose hardware reset
  quit                   Exit console`);
      } else if (cmd === "ping") {
        console.log(await cdc.ping());
      } else if (cmd === "inspect") {
        const st = await collectSlotState(qdl, parts[1] === "all");
        printSlotState(st);
      } else if (cmd === "recover" && (parts[1] === "a" || parts[1] === "b")) {
        await qdl.setActiveSlot(parts[1]);
        const st = await collectSlotState(qdl, false);
        printSlotState(st);
        await qdl.reset();
        console.log(`Reset sent. Unplug USB host and reconnect normal OBD-C power to boot Slot ${parts[1].toUpperCase()}.`);
      } else if (cmd === "set-active" && (parts[1] === "a" || parts[1] === "b")) {
        await qdl.setActiveSlot(parts[1]);
        const st = await collectSlotState(qdl, false);
        printSlotState(st);
      } else if (cmd === "backup-gpt" && parts[1]) {
        const files = await backupGpts(qdl, parts[1]);
        console.log(`Saved ${files.length} GPT backup files to ${parts[1]}`);
      } else if (cmd === "flash" && parts[1] && parts[2]) {
        const data = fs.readFileSync(parts[2]);
        const ok = await qdl.flashBlob(parts[1], new Blob([data]), (p) => {
          process.stdout.write(`\r  flashing ${parts[1]}: ${(p / 1048576).toFixed(2)} / ${(data.length / 1048576).toFixed(2)} MiB`);
        });
        process.stdout.write("\n");
        console.log(ok ? `Flashed ${parts[1]} OK` : `Failed flashing ${parts[1]}`);
      } else if (cmd === "storage") {
        console.log(JSON.stringify(await qdl.getStorageInfo(), null, 2));
      } else if (cmd === "reset") {
        await qdl.reset();
        console.log("Reset sent. Unplug USB host and reconnect normal OBD-C power.");
      } else {
        console.log(`Unknown command '${trimmed}'. Type 'help'.`);
      }
    } catch (err) {
      console.error(`[error] ${err?.message || err}`);
    }
    rl.prompt();
  }
  rl.close();
}

const opts = parseArgs(process.argv.slice(2));
JSON_MODE = opts.json;
if (opts.help) {
  usage();
  process.exit(0);
}

if (opts.doctor) {
  const prog = checkProgrammer(opts.programmer);
  const cdc = new TcpUsbBridge(opts.host, opts.port);
  let bridge = { connected: false, error: null };
  try {
    await cdc.connect();
    const ping = await cdc.ping();
    bridge = { connected: true, host: opts.host, port: opts.port, ...ping };
  } catch (err) {
    bridge = { connected: false, host: opts.host, port: opts.port, error: err.message };
  } finally {
    cdc.close();
  }
  const report = {
    ok: prog.verified && bridge.connected && bridge.ok,
    programmer: prog,
    bridge,
    nextHint: !bridge.connected
      ? "Run 'adb forward tcp:9008 tcp:9008' and ensure C4 QDL Bridge shows BRIDGE: :9008 ON on the phone."
      : !prog.verified
      ? "Pass --fetch-programmer to download and verify programmer.bin."
      : "Ready for --inspect, --set-active a|b, or --repl.",
  };
  if (opts.json) {
    console.log(JSON.stringify(report, null, 2));
  } else {
    console.log(`Bridge (${opts.host}:${opts.port}): ${bridge.connected ? `OK (rtt=${bridge.rttMs}ms, maxPkt=${bridge.maxPacketSize})` : `FAIL (${bridge.error})`}`);
    console.log(`Programmer (${prog.path}): ${prog.verified ? `OK (${(prog.bytes / 1024).toFixed(0)} KB, SHA-256 verified)` : prog.exists ? "SHA-256 MISMATCH" : "MISSING (use --fetch-programmer)"}`);
    console.log(`Hint: ${report.nextHint}`);
  }
  process.exit(report.ok ? 0 : 1);
}

const progArrayBuf = await ensureProgrammer(opts.programmer, opts.fetchProgrammer);
const cdc = new TcpUsbBridge(opts.host, opts.port);
const qdl = new qdlDevice(progArrayBuf);

try {
  log(`[qdl] Connecting via C4 QDL Bridge at ${opts.host}:${opts.port}...`);
  await qdl.connect(cdc);
  log("[qdl] Firehose active.");

  if (opts.repl) {
    await runRepl(qdl, cdc);
    process.exit(0);
  }

  const result = { ok: true, host: opts.host, port: opts.port };
  const before = await collectSlotState(qdl, opts.allAb);
  result.before = before;
  log("[qdl] Current A/B GPT state:");
  printSlotState(before);

  if (opts.backupGptDir) {
    log(`\n[qdl] Backing up primary + backup GPTs to ${opts.backupGptDir}...`);
    result.gptBackupFiles = await backupGpts(qdl, opts.backupGptDir);
    log(`[qdl] Saved ${result.gptBackupFiles.length} GPT backup files.`);
  }

  if (opts.flashPart && opts.flashFile) {
    const raw = fs.readFileSync(opts.flashFile);
    log(`\n[qdl] Flashing ${opts.flashPart} (${(raw.length / 1048576).toFixed(2)} MiB)...`);
    const ok = await qdl.flashBlob(opts.flashPart, new Blob([raw]));
    result.flashed = { partition: opts.flashPart, file: opts.flashFile, bytes: raw.length, ok };
    if (!ok) throw new Error(`Failed to flash ${opts.flashPart}`);
    log(`[qdl] Flashed ${opts.flashPart} successfully.`);
  }

  if (opts.setActive) {
    const bootLun = opts.setActive === "a" ? 1 : 2;
    log(`\n[qdl] Setting active slot '${opts.setActive}' (canonical Partition Type GUIDs + UFS Boot LUN ${bootLun})...`);
    await qdl.setActiveSlot(opts.setActive);
    const after = await collectSlotState(qdl, opts.allAb);
    result.after = after;
    result.bootLun = bootLun;
    log("[qdl] Verified post-write GPT state:");
    printSlotState(after);
  }

  if (opts.reset) {
    log("\n[qdl] Sending Firehose hardware reset...");
    await qdl.reset();
    result.resetSent = true;
    log("[qdl] Reset sent. Unplug from USB host and reconnect normal OBD-C power to boot.");
  }

  if (opts.json) {
    console.log(JSON.stringify(result, null, 2));
  }
} catch (err) {
  if (opts.json) {
    console.log(JSON.stringify({ ok: false, error: err?.message || String(err) }, null, 2));
  } else {
    console.error(`[error] ${err?.message || err}`);
  }
  process.exit(1);
} finally {
  cdc.close();
}
