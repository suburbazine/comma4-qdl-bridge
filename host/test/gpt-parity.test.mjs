import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";
import crc32Pkg from "crc-32";
const crc32 = crc32Pkg.buf;
import { GPT } from "../vendor/qdl/gpt.js";
import { guid } from "../vendor/qdl/gpt-structs.js";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const SECTOR = 4096;
const NUM_ENTRIES = 32;
const ENTRY_SIZE = 128;

function writeUtf16Name(buf, off, name) {
  for (let i = 0; i < name.length; i++) {
    buf.writeUInt16LE(name.charCodeAt(i), off + i * 2);
  }
}

function encodeGuid(str) {
  const b = Buffer.alloc(16);
  const dv = new DataView(b.buffer, b.byteOffset, 16);
  guid().write(dv, 0, str, true);
  return b;
}

function makeSyntheticGpt() {
  const entries = Buffer.alloc(NUM_ENTRIES * ENTRY_SIZE);
  const specs = [
    ["boot_a",   "20117f86-e985-4357-b9ee-374bc1d8487d", 100n, 200n, (3n << 48n) | (1n << 50n) | (6n << 51n) | (1n << 54n)],
    ["boot_b",   "77036cd4-03d5-42bb-8ed1-37e5a88baa34", 201n, 300n, (1n << 48n) | (0n << 50n) | (0n << 51n) | (1n << 55n)],
    ["system_a", "97d7b011-54da-4835-b3c4-917ad6e73d74", 301n, 400n, (1n << 50n)],
    ["system_b", "77036cd4-03d5-42bb-8ed1-37e5a88baa34", 401n, 500n, 0n],
    ["abl_a",    "bd6928a1-4ce0-a038-4f3a-1495e3eddffb", 501n, 520n, (1n << 50n)],
    ["abl_b",    "4114b077-005d-4e12-ac8c-b493bda684fb", 521n, 540n, 0n],
    ["tz_a",     "a053aa7f-40b8-4b1c-ba08-2f68ac71a4f4", 541n, 560n, (1n << 50n)],
    ["tz_b",     "77036cd4-03d5-42bb-8ed1-37e5a88baa34", 561n, 580n, 0n],
    ["xbl_a",    "dea0ba2c-cbdd-4805-b4f9-f428251c3e98", 581n, 600n, (1n << 50n)],
    ["xbl_b",    "dea0ba2c-cbdd-4805-b4f9-f428251c3e98", 601n, 620n, 0n],
  ];

  specs.forEach(([name, typeGuid, firstLba, lastLba, attrs], idx) => {
    const off = idx * ENTRY_SIZE;
    encodeGuid(typeGuid).copy(entries, off);
    encodeGuid(`11111111-2222-3333-4444-${String(idx + 1).padStart(12, "0")}`).copy(entries, off + 16);
    entries.writeBigUInt64LE(firstLba, off + 32);
    entries.writeBigUInt64LE(lastLba, off + 40);
    entries.writeBigUInt64LE(attrs, off + 48);
    writeUtf16Name(entries, off + 56, name);
  });

  const header = Buffer.alloc(SECTOR);
  header.write("EFI PART", 0, "ascii");
  header.writeUInt32LE(0x00010000, 8);
  header.writeUInt32LE(92, 12);
  header.writeBigUInt64LE(1n, 24);
  header.writeBigUInt64LE(9999n, 32);
  header.writeBigUInt64LE(34n, 40);
  header.writeBigUInt64LE(9965n, 48);
  encodeGuid("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee").copy(header, 56);
  header.writeBigUInt64LE(2n, 72);
  header.writeUInt32LE(NUM_ENTRIES, 80);
  header.writeUInt32LE(ENTRY_SIZE, 84);
  header.writeInt32LE(crc32(entries), 88);
  header.writeInt32LE(0, 16);
  header.writeInt32LE(crc32(header.subarray(0, 92)), 16);
  return { header, entries };
}

// 1. Verify Node.js GPT GUID swap + CRC32 + flag clearing
const { header, entries } = makeSyntheticGpt();
const gpt = new GPT(SECTOR);
const parsedHdr = gpt.parseHeader(new Uint8Array(header), 1n);
assert.equal(parsedHdr.mismatchCrc32, false, "synthetic primary header CRC valid");
const parsedEnt = gpt.parsePartEntries(new Uint8Array(entries));
assert.equal(parsedEnt.mismatchCrc32, false, "synthetic entries CRC valid");

gpt.setActiveSlot("b");
const jsBuiltEntries = Buffer.from(gpt.buildPartEntries());
const jsBuiltHeader = Buffer.from(gpt.buildHeader(jsBuiltEntries));

const parts = Object.fromEntries(gpt.getPartitions().map((p) => [p.name, p]));
assert.equal(parts.boot_b.type, "20117f86-e985-4357-b9ee-374bc1d8487d");
assert.equal(parts.boot_a.type, "77036cd4-03d5-42bb-8ed1-37e5a88baa34");
assert.equal(parts.system_b.type, "97d7b011-54da-4835-b3c4-917ad6e73d74");
assert.equal(parts.system_a.type, "77036cd4-03d5-42bb-8ed1-37e5a88baa34");
assert.equal(parts.abl_b.type, "bd6928a1-4ce0-a038-4f3a-1495e3eddffb");
assert.equal(parts.abl_a.type, "4114b077-005d-4e12-ac8c-b493bda684fb");
assert.equal(parts.tz_b.type, "a053aa7f-40b8-4b1c-ba08-2f68ac71a4f4");
assert.equal(parts.tz_a.type, "77036cd4-03d5-42bb-8ed1-37e5a88baa34");
assert.equal(parts.xbl_b.type, "dea0ba2c-cbdd-4805-b4f9-f428251c3e98");

// Verify boot_b flags: pri=3, active=1, tries=7, succ=0, unboot=0
const bAttr = BigInt(parts.boot_b.attributes);
assert.equal((bAttr >> 48n) & 3n, 3n);
assert.equal((bAttr >> 50n) & 1n, 1n);
assert.equal((bAttr >> 51n) & 7n, 7n);
assert.equal((bAttr >> 54n) & 1n, 0n);
assert.equal((bAttr >> 55n) & 1n, 0n);

// Verify re-parse has zero CRC mismatches
const verifyGpt = new GPT(SECTOR);
assert.equal(verifyGpt.parseHeader(new Uint8Array(jsBuiltHeader), 1n).mismatchCrc32, false);
assert.equal(verifyGpt.parsePartEntries(new Uint8Array(jsBuiltEntries)).mismatchCrc32, false);
console.log("PASS: Node.js gpt.js A/B GUID swap, flags, and CRC-32 verified.");

// 2. Cross-language BIT-EXACT parity test against Android GptEditor.java!
const javaFile = path.resolve(__dirname, "../../android/src/com/suburbazine/fastbootfix/GptEditor.java");
const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "c4-gpt-parity-"));
try {
  const hdrIn = path.join(tmpDir, "hdr_in.bin");
  const entIn = path.join(tmpDir, "ent_in.bin");
  const hdrOut = path.join(tmpDir, "hdr_out.bin");
  const entOut = path.join(tmpDir, "ent_out.bin");
  fs.writeFileSync(hdrIn, header);
  fs.writeFileSync(entIn, entries);

  const runnerSrc = `
import com.suburbazine.fastbootfix.GptEditor;
import java.nio.file.*;
public class ParityRunner {
  public static void main(String[] args) throws Exception {
    byte[] h = Files.readAllBytes(Paths.get(args[0]));
    byte[] e = Files.readAllBytes(Paths.get(args[1]));
    GptEditor g = new GptEditor(h);
    g.parseEntries(e);
    g.setActiveSlot('b');
    byte[] be = g.buildEntries();
    byte[] bh = g.buildHeader(be);
    Files.write(Paths.get(args[2]), bh);
    Files.write(Paths.get(args[3]), be);
  }
}`;
  const runnerFile = path.join(tmpDir, "ParityRunner.java");
  fs.writeFileSync(runnerFile, runnerSrc);
  execFileSync("javac", ["--release", "8", "-d", tmpDir, javaFile, runnerFile], { stdio: "inherit" });
  execFileSync("java", ["-cp", tmpDir, "ParityRunner", hdrIn, entIn, hdrOut, entOut], { stdio: "inherit" });

  const javaBuiltHeader = fs.readFileSync(hdrOut);
  const javaBuiltEntries = fs.readFileSync(entOut);
  assert.equal(Buffer.compare(jsBuiltEntries, javaBuiltEntries), 0, "Entries mismatch between gpt.js and GptEditor.java");
  assert.equal(Buffer.compare(jsBuiltHeader, javaBuiltHeader), 0, "Header/CRC32 mismatch between gpt.js and GptEditor.java");
  console.log("PASS: BIT-FOR-BIT parity confirmed between Android GptEditor.java and host gpt.js (header + CRC32 + mixed-endian GUIDs)!");
} finally {
  fs.rmSync(tmpDir, { recursive: true, force: true });
}
