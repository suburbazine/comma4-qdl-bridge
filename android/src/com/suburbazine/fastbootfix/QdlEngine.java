package com.suburbazine.fastbootfix;

import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class QdlEngine {
  public static final String PROGRAMMER_URL =
      "https://raw.githubusercontent.com/commaai/flash/master/src/QDL/programmer.bin";
  public static final String PROGRAMMER_SHA256 =
      "5e9d300470a8046c26657277b47ce0fc5de8c1168719b98311aeda0c3ce2e013";

  private static final int WRITE_CHUNK = 16384;
  private static final int SECTOR_SIZE = 4096;
  private static final int MAX_PAYLOAD = 1048576;
  private static final int MAX_LUNS = 6;

  private static final int SAHARA_HELLO_REQ = 0x01;
  private static final int SAHARA_HELLO_RSP = 0x02;
  private static final int SAHARA_READ_DATA = 0x03;
  private static final int SAHARA_END_TRANSFER = 0x04;
  private static final int SAHARA_DONE_REQ = 0x05;
  private static final int SAHARA_DONE_RSP = 0x06;
  private static final int SAHARA_CMD_READY = 0x0B;
  private static final int SAHARA_SWITCH_MODE = 0x0C;
  private static final int SAHARA_EXECUTE_REQ = 0x0D;
  private static final int SAHARA_EXECUTE_RSP = 0x0E;
  private static final int SAHARA_EXECUTE_DATA = 0x0F;
  private static final int SAHARA_64BIT_READ_DATA = 0x12;

  private static final int SAHARA_MODE_IMAGE_TX_PENDING = 0x00;
  private static final int SAHARA_MODE_COMMAND = 0x03;
  private static final int SAHARA_EXEC_SERIAL_NUM = 0x01;

  public interface Logger {
    void log(String msg);
  }

  private final UsbDeviceConnection conn;
  private final UsbEndpoint epIn;
  private final UsbEndpoint epOut;
  private final Logger logger;
  private final int maxPacketIn;
  private boolean firehoseConfigured = false;

  public QdlEngine(UsbDeviceConnection conn, UsbEndpoint epIn, UsbEndpoint epOut, Logger logger) {
    this.conn = conn;
    this.epIn = epIn;
    this.epOut = epOut;
    this.logger = logger;
    this.maxPacketIn = Math.max(512, epIn.getMaxPacketSize());
  }

  public static String sha256Hex(byte[] data) throws Exception {
    MessageDigest md = MessageDigest.getInstance("SHA-256");
    byte[] digest = md.digest(data);
    StringBuilder sb = new StringBuilder(64);
    for (byte b : digest) sb.append(String.format(Locale.US, "%02x", b & 0xFF));
    return sb.toString();
  }

  public static File fetchAndVerifyProgrammer(File dest, Logger log) throws Exception {
    log.log("[loader] Downloading SDM845 Firehose programmer.bin from commaai/flash...");
    HttpURLConnection hc = (HttpURLConnection) new URL(PROGRAMMER_URL).openConnection();
    hc.setConnectTimeout(15000);
    hc.setReadTimeout(30000);
    try {
      int code = hc.getResponseCode();
      if (code != 200) throw new IOException("HTTP " + code + " downloading programmer.bin");
      ByteArrayOutputStream bos = new ByteArrayOutputStream();
      byte[] buf = new byte[16384];
      try (InputStream is = hc.getInputStream()) {
        int n;
        while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
      }
      byte[] raw = bos.toByteArray();
      String sha = sha256Hex(raw);
      if (!PROGRAMMER_SHA256.equalsIgnoreCase(sha)) {
        throw new IOException("programmer.bin SHA-256 mismatch: " + sha);
      }
      File tmp = new File(dest.getParentFile(), dest.getName() + ".tmp");
      try (FileOutputStream fos = new FileOutputStream(tmp)) {
        fos.write(raw);
      }
      if (!tmp.renameTo(dest)) {
        try (FileOutputStream fos = new FileOutputStream(dest)) {
          fos.write(raw);
        }
        tmp.delete();
      }
      log.log(String.format(Locale.US, "[loader] Cached %d KB (SHA-256 %s...)",
          raw.length / 1024, sha.substring(0, 16)));
      return dest;
    } finally {
      hc.disconnect();
    }
  }

  public static byte[] loadProgrammer(File file) throws Exception {
    if (!file.exists()) {
      throw new IOException("programmer.bin not cached yet. Tap 'Fetch Loader' first.");
    }
    byte[] data = new byte[(int) file.length()];
    try (FileInputStream fis = new FileInputStream(file)) {
      int off = 0;
      while (off < data.length) {
        int r = fis.read(data, off, data.length - off);
        if (r < 0) break;
        off += r;
      }
    }
    String sha = sha256Hex(data);
    if (!PROGRAMMER_SHA256.equalsIgnoreCase(sha)) {
      throw new IOException("Cached programmer.bin failed SHA-256 check");
    }
    return data;
  }

  private byte[] usbReadPacket(int timeoutMs) {
    byte[] buf = new byte[maxPacketIn];
    int r = conn.bulkTransfer(epIn, buf, buf.length, timeoutMs);
    if (r <= 0) return new byte[0];
    byte[] out = new byte[r];
    System.arraycopy(buf, 0, out, 0, r);
    return out;
  }

  private byte[] usbReadExact(int targetLen, int timeoutMs) throws IOException {
    ByteArrayOutputStream bos = new ByteArrayOutputStream(targetLen);
    int empty = 0;
    while (bos.size() < targetLen) {
      int want = Math.min(maxPacketIn, targetLen - bos.size());
      byte[] buf = new byte[Math.max(want, maxPacketIn)];
      int r = conn.bulkTransfer(epIn, buf, buf.length, timeoutMs);
      if (r > 0) {
        bos.write(buf, 0, r);
        empty = 0;
      } else {
        empty++;
        if (empty >= 5) break;
      }
    }
    return bos.toByteArray();
  }

  private void usbWrite(byte[] data, int timeoutMs) throws IOException {
    if (data.length == 0) {
      int w = conn.bulkTransfer(epOut, new byte[0], 0, timeoutMs);
      if (w < 0) throw new IOException("USB ZLP write failed: " + w);
      return;
    }
    int off = 0;
    while (off < data.length) {
      int len = Math.min(WRITE_CHUNK, data.length - off);
      byte[] chunk = new byte[len];
      System.arraycopy(data, off, chunk, 0, len);
      int w = conn.bulkTransfer(epOut, chunk, len, timeoutMs);
      if (w < 0) throw new IOException("USB Bulk OUT failed (" + len + "B): " + w);
      off += len;
    }
  }

  private static byte[] packU32(int... vals) {
    ByteBuffer bb = ByteBuffer.allocate(vals.length * 4).order(ByteOrder.LITTLE_ENDIAN);
    for (int v : vals) bb.putInt(v);
    return bb.array();
  }

  private static int getU32(byte[] b, int off) {
    return ByteBuffer.wrap(b, off, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
  }

  private static long getU64(byte[] b, int off) {
    return ByteBuffer.wrap(b, off, 8).order(ByteOrder.LITTLE_ENDIAN).getLong();
  }

  public void ensureFirehose(byte[] programmer) throws Exception {
    if (firehoseConfigured) return;

    logger.log("[sahara] Probing QDL endpoint...");
    byte[] first = usbReadExact(48, 1200);
    String mode = null;
    if (first.length >= 8) {
      String txt = new String(first, StandardCharsets.UTF_8);
      if (txt.contains("<?xml")) {
        mode = "firehose";
      } else {
        int cmd = getU32(first, 0);
        if (cmd == SAHARA_HELLO_REQ || cmd == SAHARA_END_TRANSFER) {
          mode = "sahara";
        }
      }
    } else {
      logger.log("[sahara] No immediate hello; probing Firehose with <nop />...");
      try {
        usbWrite("<?xml version=\"1.0\" ?><data><nop /></data>".getBytes(StandardCharsets.UTF_8), 2500);
        byte[] probe = usbReadPacket(2000);
        String txt = new String(probe, StandardCharsets.UTF_8);
        if (txt.contains("<?xml")) {
          mode = "firehose";
        }
      } catch (Exception ignored) {}
    }

    if (mode == null) {
      throw new IOException(
          "No Sahara/Firehose response. Unplug Comma Four completely for 3s, replug USB, and retry immediately.");
    }

    if ("sahara".equals(mode)) {
      uploadLoaderSahara(programmer);
    } else {
      logger.log("[sahara] Firehose already active.");
    }

    configureFirehose();
    firehoseConfigured = true;
  }

  private void uploadLoaderSahara(byte[] programmer) throws IOException {
    logger.log("[sahara] Entering command mode to read chip serial...");
    usbWrite(packU32(SAHARA_HELLO_RSP, 0x30, 2, 1, 0, SAHARA_MODE_COMMAND, 1, 2, 3, 4, 5, 6), 3000);
    byte[] rsp = usbReadPacket(2000);
    if (rsp.length >= 8 && getU32(rsp, 0) == SAHARA_CMD_READY) {
      usbWrite(packU32(SAHARA_EXECUTE_REQ, 0x0C, SAHARA_EXEC_SERIAL_NUM), 3000);
      byte[] er = usbReadPacket(2000);
      if (er.length >= 16 && getU32(er, 0) == SAHARA_EXECUTE_RSP) {
        int dlen = getU32(er, 12);
        usbWrite(packU32(SAHARA_EXECUTE_DATA, 0x0C, SAHARA_EXEC_SERIAL_NUM), 3000);
        byte[] sn = usbReadExact(dlen, 2000);
        if (sn.length >= 4) {
          logger.log(String.format(Locale.US, "[sahara] Chip serial: 0x%08x", getU32(sn, 0)));
        }
      }
      usbWrite(packU32(SAHARA_SWITCH_MODE, 0x0C, SAHARA_MODE_COMMAND), 3000);
      byte[] hello2 = usbReadExact(48, 2000);
      if (hello2.length < 8 || getU32(hello2, 0) != SAHARA_HELLO_REQ) {
        throw new IOException("Expected second SAHARA_HELLO_REQ after mode switch");
      }
    } else {
      throw new IOException("Sahara command mode rejected (replug Comma Four for 3s)");
    }

    logger.log("[sahara] Uploading Firehose programmer (" + (programmer.length / 1024) + " KB)...");
    long t0 = System.currentTimeMillis();
    usbWrite(packU32(SAHARA_HELLO_RSP, 0x30, 2, 1, 0, SAHARA_MODE_IMAGE_TX_PENDING, 1, 2, 3, 4, 5, 6), 3000);

    int sentBytes = 0;
    while (true) {
      byte[] pkt = usbReadPacket(4000);
      if (pkt.length < 8) {
        throw new IOException("Timeout during Sahara loader upload");
      }
      int cmd = getU32(pkt, 0);
      if (cmd == SAHARA_64BIT_READ_DATA && pkt.length >= 32) {
        long offset = getU64(pkt, 16);
        long length = getU64(pkt, 24);
        sendLoaderSlice(programmer, (int) offset, (int) length);
        sentBytes += (int) length;
      } else if (cmd == SAHARA_READ_DATA && pkt.length >= 20) {
        int offset = getU32(pkt, 12);
        int length = getU32(pkt, 16);
        sendLoaderSlice(programmer, offset, length);
        sentBytes += length;
      } else if (cmd == SAHARA_END_TRANSFER && pkt.length >= 16) {
        int status = getU32(pkt, 12);
        if (status != 0) throw new IOException("Sahara END_TRANSFER error status=" + status);
        usbWrite(packU32(SAHARA_DONE_REQ, 0x08), 3000);
        byte[] done = usbReadPacket(3000);
        if (done.length < 8 || getU32(done, 0) != SAHARA_DONE_RSP) {
          throw new IOException("Sahara DONE_RSP not received");
        }
        logger.log(String.format(Locale.US, "[sahara] Loader uploaded (%d KB in %d ms)",
            sentBytes / 1024, System.currentTimeMillis() - t0));
        return;
      } else {
        throw new IOException("Unexpected Sahara packet cmd=0x" + Integer.toHexString(cmd));
      }
    }
  }

  private void sendLoaderSlice(byte[] programmer, int offset, int length) throws IOException {
    byte[] slice = new byte[length];
    if (offset < programmer.length) {
      int copyLen = Math.min(length, programmer.length - offset);
      System.arraycopy(programmer, offset, slice, 0, copyLen);
    }
    usbWrite(slice, 5000);
  }

  private String waitForFirehoseXml(int retries) throws IOException {
    StringBuilder sb = new StringBuilder();
    int empty = 0;
    while (!sb.toString().contains("<response")) {
      byte[] chunk = usbReadPacket(2000);
      if (chunk.length == 0) {
        empty++;
        if (empty > retries) break;
        continue;
      }
      empty = 0;
      sb.append(new String(chunk, StandardCharsets.UTF_8));
    }
    return sb.toString();
  }

  private static String attr(String xml, String key) {
    Matcher m = Pattern.compile(key + "=\"([^\"]*)\"").matcher(xml);
    String last = null;
    while (m.find()) last = m.group(1);
    return last;
  }

  private void configureFirehose() throws IOException {
    String cmd = "<?xml version=\"1.0\" ?><data><configure MemoryName=\"UFS\" Verbose=\"0\" "
        + "AlwaysValidate=\"0\" MaxDigestTableSizeInBytes=\"2048\" "
        + "MaxPayloadSizeToTargetInBytes=\"" + MAX_PAYLOAD + "\" "
        + "ZLPAwareHost=\"1\" SkipStorageInit=\"0\" SkipWrite=\"0\" /></data>";
    usbWrite(cmd.getBytes(StandardCharsets.UTF_8), 3000);
    String xml = waitForFirehoseXml(3);
    if (!xml.contains("MemoryName=")) {
      String xml2 = waitForFirehoseXml(1);
      if (xml2.isEmpty()) {
        usbWrite(cmd.getBytes(StandardCharsets.UTF_8), 3000);
        xml2 = waitForFirehoseXml(3);
      }
      xml = xml2;
    }
    if (!"ACK".equals(attr(xml, "value"))) {
      throw new IOException("Firehose configure failed: " + xml);
    }
    logger.log("[firehose] Configured UFS (sector=4096B, 6 LUNs)");
  }

  public byte[] readSectors(int lun, long startSector, int numSectors) throws IOException {
    String cmd = String.format(Locale.US,
        "<?xml version=\"1.0\" ?><data><read SECTOR_SIZE_IN_BYTES=\"%d\" "
            + "num_partition_sectors=\"%d\" physical_partition_number=\"%d\" "
            + "start_sector=\"%d\" /></data>",
        SECTOR_SIZE, numSectors, lun, startSector);
    usbWrite(cmd.getBytes(StandardCharsets.UTF_8), 4000);
    String rsp1 = waitForFirehoseXml(2);
    if (!"ACK".equals(attr(rsp1, "value")) || !"true".equals(attr(rsp1, "rawmode"))) {
      throw new IOException("Firehose read rejected on LUN " + lun + ": " + rsp1);
    }
    int need = numSectors * SECTOR_SIZE;
    byte[] data = usbReadExact(need, 3000);
    if (data.length < need) {
      throw new IOException("Short read on LUN " + lun + ": " + data.length + "/" + need);
    }
    String rsp2 = waitForFirehoseXml(3);
    if (!"ACK".equals(attr(rsp2, "value"))) {
      throw new IOException("Firehose read post-ACK failed: " + rsp2);
    }
    return data;
  }

  public void programSectors(int lun, long startSector, byte[] rawData) throws IOException {
    int numSectors = (rawData.length + SECTOR_SIZE - 1) / SECTOR_SIZE;
    int paddedLen = numSectors * SECTOR_SIZE;
    byte[] payload = (rawData.length == paddedLen) ? rawData : new byte[paddedLen];
    if (payload != rawData) {
      System.arraycopy(rawData, 0, payload, 0, rawData.length);
    }
    String cmd = String.format(Locale.US,
        "<?xml version=\"1.0\" ?><data><program SECTOR_SIZE_IN_BYTES=\"%d\" "
            + "num_partition_sectors=\"%d\" physical_partition_number=\"%d\" "
            + "start_sector=\"%d\" /></data>",
        SECTOR_SIZE, numSectors, lun, startSector);
    usbWrite(cmd.getBytes(StandardCharsets.UTF_8), 4000);
    String rsp1 = waitForFirehoseXml(3);
    if (!"ACK".equals(attr(rsp1, "value"))) {
      throw new IOException("Firehose program rejected on LUN " + lun + ": " + rsp1);
    }
    usbWrite(payload, 8000);
    usbWrite(new byte[0], 3000);
    String rsp2 = waitForFirehoseXml(4);
    if (!"ACK".equals(attr(rsp2, "value"))) {
      throw new IOException("Firehose program post-ACK failed: " + rsp2);
    }
  }

  public void setBootableStorageDrive(int lunId) throws IOException {
    String cmd = String.format(Locale.US,
        "<?xml version=\"1.0\" ?><data><setbootablestoragedrive value=\"%d\" /></data>", lunId);
    usbWrite(cmd.getBytes(StandardCharsets.UTF_8), 4000);
    String rsp = waitForFirehoseXml(3);
    if (!"ACK".equals(attr(rsp, "value"))) {
      throw new IOException("setbootablestoragedrive failed: " + rsp);
    }
  }

  public String sendRawXml(String bodyTag) throws IOException {
    String xml = bodyTag.trim().startsWith("<?xml")
        ? bodyTag.trim()
        : "<?xml version=\"1.0\" ?><data>" + bodyTag.trim() + "</data>";
    usbWrite(xml.getBytes(StandardCharsets.UTF_8), 4000);
    return waitForFirehoseXml(3);
  }

  public void resetDevice() throws IOException {
    String cmd = "<?xml version=\"1.0\" ?><data><power value=\"reset\" /></data>";
    usbWrite(cmd.getBytes(StandardCharsets.UTF_8), 4000);
    waitForFirehoseXml(2);
    firehoseConfigured = false;
  }

  public GptEditor readGpt(int lun, long headerLba) throws IOException {
    byte[] hdr = readSectors(lun, headerLba, 1);
    GptEditor gpt = new GptEditor(hdr);
    byte[] entries = readSectors(lun, gpt.partEntriesStartLba, gpt.partEntriesSectors());
    gpt.parseEntries(entries);
    return gpt;
  }

  public List<String> inspectSlots(boolean allAb) throws IOException {
    List<String> lines = new ArrayList<>();
    int dormantWarnings = 0;
    for (int lun = 0; lun < MAX_LUNS; lun++) {
      GptEditor gpt;
      try {
        gpt = readGpt(lun, 1L);
      } catch (Exception e) {
        lines.add("  LUN " + lun + ": (no GPT / " + e.getMessage() + ")");
        continue;
      }
      for (GptEditor.Partition p : gpt.partitions) {
        if (!p.name.endsWith("_a") && !p.name.endsWith("_b")) continue;
        if (!allAb
            && !p.name.startsWith("boot_")
            && !p.name.startsWith("system_")
            && !p.name.startsWith("abl_")
            && !p.name.startsWith("xbl_")
            && !p.name.startsWith("tz_")) {
          continue;
        }
        String warn = "";
        if (p.hasDormantGuidWarning()) {
          warn = "  <-- DORMANT GUID BUG!";
          dormantWarnings++;
        }
        lines.add(String.format(Locale.US,
            "  LUN%d %-11s act=%d pri=%d try=%d ok=%d unb=%d guid=%s%s",
            lun, p.name, p.active() ? 1 : 0, p.priority(), p.tries(),
            p.successful() ? 1 : 0, p.unbootable() ? 1 : 0,
            p.typeGuid.substring(0, 8), warn));
      }
    }
    if (dormantWarnings > 0) {
      lines.add(String.format(Locale.US,
          "WARNING: %d active partition(s) have DORMANT type GUIDs! Run Recover Slot A/B to fix.",
          dormantWarnings));
    }
    return lines;
  }

  public void setActiveSlot(char slot) throws IOException {
    if (slot != 'a' && slot != 'b') throw new IllegalArgumentException("Invalid slot: " + slot);
    for (int lun = 0; lun < MAX_LUNS; lun++) {
      logger.log("[gpt] Updating LUN " + lun + " primary + backup GPT -> slot _" + slot + "...");
      GptEditor primary = readGpt(lun, 1L);
      primary.setActiveSlot(slot);
      byte[] pEntries = primary.buildEntries();
      programSectors(lun, primary.partEntriesStartLba, pEntries);
      byte[] pHdr = primary.buildHeader(pEntries);
      programSectors(lun, primary.currentLba, pHdr);

      GptEditor backup = readGpt(lun, primary.alternateLba);
      backup.setActiveSlot(slot);
      byte[] bEntries = backup.buildEntries();
      programSectors(lun, backup.partEntriesStartLba, bEntries);
      byte[] bHdr = backup.buildHeader(bEntries);
      programSectors(lun, backup.currentLba, bHdr);
    }
    int bootLun = (slot == 'a') ? 1 : 2;
    setBootableStorageDrive(bootLun);
    logger.log("[gpt] Set UFS Boot LUN = " + bootLun + " (xbl_" + slot + ") with canonical GUIDs.");
  }
}
