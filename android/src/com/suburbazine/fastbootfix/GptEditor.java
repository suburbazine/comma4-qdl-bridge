package com.suburbazine.fastbootfix;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.CRC32;

public final class GptEditor {
  public static final int SECTOR_SIZE = 4096;
  public static final String TYPE_UNUSED = "00000000-0000-0000-0000-000000000000";
  public static final String TYPE_DORMANT = "77036cd4-03d5-42bb-8ed1-37e5a88baa34";
  public static final String TYPE_BASIC = "ebd0a0a2-b9e5-4433-87c0-68b6b72699c7";

  private static final int PART_ATT_PRIORITY_BIT = 48;
  private static final int PART_ATT_ACTIVE_BIT = 50;
  private static final int PART_ATT_RETRY_CNT_BIT = 51;
  private static final int PART_ATT_SUCCESS_BIT = 54;
  private static final int PART_ATT_UNBOOTABLE_BIT = 55;

  private static final long PART_ATT_PRIORITY_MASK = 0x3L << PART_ATT_PRIORITY_BIT;
  private static final long PART_ATT_ACTIVE_VAL = 1L << PART_ATT_ACTIVE_BIT;
  private static final long PART_ATT_RETRY_MASK = 0x7L << PART_ATT_RETRY_CNT_BIT;
  private static final long PART_ATT_SUCCESS_VAL = 1L << PART_ATT_SUCCESS_BIT;
  private static final long PART_ATT_UNBOOTABLE_VAL = 1L << PART_ATT_UNBOOTABLE_BIT;
  private static final long MAX_PRIORITY = 3L;
  private static final long MAX_RETRY_COUNT = 7L;

  public static final Map<String, String[]> AB_PARTITION_TYPES = new LinkedHashMap<>();
  static {
    AB_PARTITION_TYPES.put("sbl1", new String[]{"dea0ba2c-cbdd-4805-b4f9-f428251c3e98", TYPE_BASIC});
    AB_PARTITION_TYPES.put("rpm", new String[]{"098df793-d712-413d-9d4e-89d711772228", TYPE_BASIC});
    AB_PARTITION_TYPES.put("tz", new String[]{"a053aa7f-40b8-4b1c-ba08-2f68ac71a4f4", TYPE_DORMANT});
    AB_PARTITION_TYPES.put("aboot", new String[]{"400ffdcd-22e0-47e7-9a23-f16ed9382388", TYPE_BASIC});
    AB_PARTITION_TYPES.put("boot", new String[]{"20117f86-e985-4357-b9ee-374bc1d8487d", TYPE_DORMANT});
    AB_PARTITION_TYPES.put("system", new String[]{"97d7b011-54da-4835-b3c4-917ad6e73d74", TYPE_DORMANT});
    AB_PARTITION_TYPES.put("modem", new String[]{TYPE_BASIC, TYPE_DORMANT});
    AB_PARTITION_TYPES.put("dsp", new String[]{"7efe5010-2a1a-4a1a-b8bc-990257813512", TYPE_DORMANT});
    AB_PARTITION_TYPES.put("devcfg", new String[]{"f65d4b16-343d-4e25-aafc-be99b6556a6d", TYPE_DORMANT});
    AB_PARTITION_TYPES.put("cmnlib", new String[]{"73471795-ab54-43f9-a847-4f72ea5cbef5", TYPE_DORMANT});
    AB_PARTITION_TYPES.put("cmnlib64", new String[]{"8ea64893-1267-4a1b-947c-7c362acaad2c", TYPE_DORMANT});
    AB_PARTITION_TYPES.put("keymaster", new String[]{"a11d2a7c-d82a-4c2f-8a01-1805240e6626", TYPE_DORMANT});
    AB_PARTITION_TYPES.put("abl", new String[]{"bd6928a1-4ce0-a038-4f3a-1495e3eddffb", "4114b077-005d-4e12-ac8c-b493bda684fb"});
    AB_PARTITION_TYPES.put("aop", new String[]{"d69e90a5-4cab-0071-f6df-ab977f141a7f", TYPE_DORMANT});
    AB_PARTITION_TYPES.put("bluetooth", new String[]{"6cb747f1-c2ef-4092-add0-ca39f79c7af4", TYPE_DORMANT});
    AB_PARTITION_TYPES.put("hyp", new String[]{"e1a6a689-0c8d-4cc6-b4e8-55a4320fbd8a", TYPE_DORMANT});
    AB_PARTITION_TYPES.put("qupfw", new String[]{"21d1219f-2ed1-4ab4-930a-41a16ae75f7f", TYPE_DORMANT});
    AB_PARTITION_TYPES.put("storsec", new String[]{"02db45fe-ad1b-4cb6-aecc-0042c637defa", TYPE_DORMANT});
    AB_PARTITION_TYPES.put("xbl", new String[]{"dea0ba2c-cbdd-4805-b4f9-f428251c3e98", "dea0ba2c-cbdd-4805-b4f9-f428251c3e98"});
    AB_PARTITION_TYPES.put("xbl_config", new String[]{"5a325ae4-4276-b66d-0add-3494df27706a", "5a325ae4-4276-b66d-0add-3494df27706a"});
    AB_PARTITION_TYPES.put("mdtp", new String[]{"3878408a-e263-4b67-b878-6340b35b11e3", TYPE_DORMANT});
    AB_PARTITION_TYPES.put("mdtpsecapp", new String[]{"ea02d680-8712-4552-a3be-e6087829c1e6", TYPE_DORMANT});
    AB_PARTITION_TYPES.put("ImageFv", new String[]{"17911177-c9e6-4372-933c-804b678e666f", TYPE_DORMANT});
  }

  public static final class Partition {
    public int index;
    public String typeGuid;
    public String uniqueGuid;
    public long firstLba;
    public long lastLba;
    public long attributes;
    public String name;

    public int priority() { return (int) ((attributes >> PART_ATT_PRIORITY_BIT) & 0x3L); }
    public boolean active() { return ((attributes >> PART_ATT_ACTIVE_BIT) & 1L) != 0L; }
    public int tries() { return (int) ((attributes >> PART_ATT_RETRY_CNT_BIT) & 0x7L); }
    public boolean successful() { return ((attributes >> PART_ATT_SUCCESS_BIT) & 1L) != 0L; }
    public boolean unbootable() { return ((attributes >> PART_ATT_UNBOOTABLE_BIT) & 1L) != 0L; }

    public boolean hasDormantGuidWarning() {
      if (!active()) return false;
      if (TYPE_DORMANT.equalsIgnoreCase(typeGuid)) return true;
      if (name.startsWith("abl_") && "4114b077-005d-4e12-ac8c-b493bda684fb".equalsIgnoreCase(typeGuid)) {
        return true;
      }
      return false;
    }
  }

  public final byte[] headerBytes;
  public int headerSize;
  public long currentLba;
  public long alternateLba;
  public long partEntriesStartLba;
  public int numPartEntries;
  public int partEntrySize;
  public byte[] entriesBytes;
  public final List<Partition> partitions = new ArrayList<>();

  public GptEditor(byte[] headerSector) {
    if (headerSector.length < 92) {
      throw new IllegalArgumentException("GPT header too short: " + headerSector.length);
    }
    String sig = new String(headerSector, 0, 8, StandardCharsets.US_ASCII);
    if (!"EFI PART".equals(sig)) {
      throw new IllegalArgumentException("Invalid GPT signature: " + sig);
    }
    this.headerBytes = new byte[Math.max(headerSector.length, 92)];
    System.arraycopy(headerSector, 0, this.headerBytes, 0, headerSector.length);
    ByteBuffer bb = ByteBuffer.wrap(this.headerBytes).order(ByteOrder.LITTLE_ENDIAN);
    this.headerSize = bb.getInt(12);
    this.currentLba = bb.getLong(24);
    this.alternateLba = bb.getLong(32);
    this.partEntriesStartLba = bb.getLong(72);
    this.numPartEntries = bb.getInt(80);
    this.partEntrySize = bb.getInt(84);
  }

  public int partEntriesSectors() {
    int total = numPartEntries * partEntrySize;
    return (total + SECTOR_SIZE - 1) / SECTOR_SIZE;
  }

  public void parseEntries(byte[] rawEntries) {
    int totalBytes = numPartEntries * partEntrySize;
    if (rawEntries.length < totalBytes) {
      throw new IllegalArgumentException("GPT entries truncated: " + rawEntries.length + " < " + totalBytes);
    }
    this.entriesBytes = new byte[totalBytes];
    System.arraycopy(rawEntries, 0, this.entriesBytes, 0, totalBytes);
    this.partitions.clear();
    ByteBuffer bb = ByteBuffer.wrap(this.entriesBytes).order(ByteOrder.LITTLE_ENDIAN);
    for (int i = 0; i < numPartEntries; i++) {
      int off = i * partEntrySize;
      String type = decodeGuid(this.entriesBytes, off);
      if (TYPE_UNUSED.equals(type)) continue;
      Partition p = new Partition();
      p.index = i;
      p.typeGuid = type;
      p.uniqueGuid = decodeGuid(this.entriesBytes, off + 16);
      p.firstLba = bb.getLong(off + 32);
      p.lastLba = bb.getLong(off + 40);
      p.attributes = bb.getLong(off + 48);
      p.name = decodeUtf16Name(this.entriesBytes, off + 56, Math.min(72, partEntrySize - 56));
      this.partitions.add(p);
    }
  }

  public void setActiveSlot(char slot) {
    if (slot != 'a' && slot != 'b') {
      throw new IllegalArgumentException("Invalid slot: " + slot);
    }
    String activeSuffix = "_" + slot;
    String inactiveSuffix = (slot == 'a') ? "_b" : "_a";
    Map<String, Partition> byName = new HashMap<>();
    for (Partition p : partitions) byName.put(p.name, p);

    for (Partition p : partitions) {
      if (!p.name.endsWith("_a") && !p.name.endsWith("_b")) continue;
      boolean isActive = p.name.endsWith(activeSuffix);
      String baseName = p.name.substring(0, p.name.length() - 2);
      if (AB_PARTITION_TYPES.containsKey(baseName)) {
        p.typeGuid = AB_PARTITION_TYPES.get(baseName)[isActive ? 0 : 1];
      } else if (isActive && TYPE_DORMANT.equalsIgnoreCase(p.typeGuid)) {
        Partition other = byName.get(baseName + inactiveSuffix);
        if (other != null && !TYPE_DORMANT.equalsIgnoreCase(other.typeGuid)) {
          p.typeGuid = other.typeGuid;
          other.typeGuid = TYPE_DORMANT;
        }
      }

      if (p.name.startsWith("boot")) {
        if (isActive) {
          p.attributes = (p.attributes
              & ~(PART_ATT_PRIORITY_MASK | PART_ATT_ACTIVE_VAL | PART_ATT_RETRY_MASK
                  | PART_ATT_SUCCESS_VAL | PART_ATT_UNBOOTABLE_VAL))
              | (MAX_PRIORITY << PART_ATT_PRIORITY_BIT)
              | PART_ATT_ACTIVE_VAL
              | (MAX_RETRY_COUNT << PART_ATT_RETRY_CNT_BIT);
        } else {
          p.attributes = (p.attributes & ~(PART_ATT_PRIORITY_MASK | PART_ATT_ACTIVE_VAL))
              | ((MAX_PRIORITY - 1L) << PART_ATT_PRIORITY_BIT);
        }
      } else {
        if (isActive) {
          p.attributes |= PART_ATT_ACTIVE_VAL;
        } else {
          p.attributes &= ~PART_ATT_ACTIVE_VAL;
        }
      }
    }
  }

  public byte[] buildEntries() {
    ByteBuffer bb = ByteBuffer.wrap(this.entriesBytes).order(ByteOrder.LITTLE_ENDIAN);
    for (Partition p : partitions) {
      int off = p.index * partEntrySize;
      encodeGuid(p.typeGuid, this.entriesBytes, off);
      bb.putLong(off + 48, p.attributes);
    }
    return this.entriesBytes;
  }

  public byte[] buildHeader(byte[] builtEntries) {
    CRC32 entriesCrc = new CRC32();
    entriesCrc.update(builtEntries, 0, builtEntries.length);
    int entriesCrcVal = (int) entriesCrc.getValue();
    if (entriesCrcVal == 0) {
      throw new IllegalStateException("Computed GPT partEntriesCrc32 is zero");
    }

    ByteBuffer bb = ByteBuffer.wrap(this.headerBytes).order(ByteOrder.LITTLE_ENDIAN);
    bb.putInt(88, entriesCrcVal);
    bb.putInt(16, 0);

    CRC32 hdrCrc = new CRC32();
    hdrCrc.update(this.headerBytes, 0, headerSize);
    int hdrCrcVal = (int) hdrCrc.getValue();
    if (hdrCrcVal == 0) {
      throw new IllegalStateException("Computed GPT headerCrc32 is zero");
    }
    bb.putInt(16, hdrCrcVal);

    byte[] out = new byte[headerSize];
    System.arraycopy(this.headerBytes, 0, out, 0, headerSize);
    return out;
  }

  // UEFI GPT mixed-endian GUID: u32 LE, u16 LE, u16 LE, 8 bytes big-endian
  public static String decodeGuid(byte[] buf, int off) {
    ByteBuffer bb = ByteBuffer.wrap(buf, off, 16).order(ByteOrder.LITTLE_ENDIAN);
    int d1 = bb.getInt(off);
    int d2 = bb.getShort(off + 4) & 0xFFFF;
    int d3 = bb.getShort(off + 6) & 0xFFFF;
    int d4a = buf[off + 8] & 0xFF;
    int d4b = buf[off + 9] & 0xFF;
    StringBuilder node = new StringBuilder(12);
    for (int i = 0; i < 6; i++) {
      node.append(String.format(Locale.US, "%02x", buf[off + 10 + i] & 0xFF));
    }
    return String.format(Locale.US, "%08x-%04x-%04x-%02x%02x-%s", d1, d2, d3, d4a, d4b, node);
  }

  public static void encodeGuid(String guid, byte[] buf, int off) {
    String[] parts = guid.trim().toLowerCase(Locale.US).split("-");
    if (parts.length != 5) {
      throw new IllegalArgumentException("Invalid GUID: " + guid);
    }
    ByteBuffer bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);
    bb.putInt(off, (int) Long.parseLong(parts[0], 16));
    bb.putShort(off + 4, (short) Integer.parseInt(parts[1], 16));
    bb.putShort(off + 6, (short) Integer.parseInt(parts[2], 16));
    int clk = Integer.parseInt(parts[3], 16);
    buf[off + 8] = (byte) ((clk >> 8) & 0xFF);
    buf[off + 9] = (byte) (clk & 0xFF);
    for (int i = 0; i < 6; i++) {
      buf[off + 10 + i] = (byte) Integer.parseInt(parts[4].substring(i * 2, i * 2 + 2), 16);
    }
  }

  private static String decodeUtf16Name(byte[] buf, int off, int maxBytes) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i + 1 < maxBytes; i += 2) {
      int ch = (buf[off + i] & 0xFF) | ((buf[off + i + 1] & 0xFF) << 8);
      if (ch == 0) break;
      sb.append((char) ch);
    }
    return sb.toString();
  }
}
