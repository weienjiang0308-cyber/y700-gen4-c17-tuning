import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.*;

// 平板本地动态修补 SystemUI.apk（零外部依赖、不写死偏移/资源ID、自动保留4K对齐与APK Signing Block）
// 用法：CLASSPATH=fab.dex app_process /system/bin PatchSysUI <原SystemUI.apk> <输出SystemUI_vol.apk>
//      CLASSPATH=fab.dex app_process /system/bin PatchSysUI --games <原OplusGames.apk> <输出OplusGames_vol.apk> [marginDp]
public class PatchSysUI {
    private static final String XML_ENTRY = "res/layout/oplus_volume_dialog_tablet_right.xml";

    public static void main(String[] args) throws Exception {
        if (args.length >= 3 && "--games".equals(args[0])) {
            int marginDp = (args.length >= 4) ? Integer.parseInt(args[3]) : 4;
            patchGamesApk(new File(args[1]), new File(args[2]), marginDp);
            return;
        }
        if (args.length < 2) {
            System.err.println("用法: PatchSysUI <src.apk> <dst.apk>");
            System.exit(2);
        }
        File srcFile = new File(args[0]);
        File dstFile = new File(args[1]);
        long t0 = System.currentTimeMillis();

        byte[] apk = readAllBytes(srcFile);
        int eocdOff = findEocd(apk);
        if (eocdOff < 0) throw new IllegalStateException("找不到 ZIP EOCD");
        ByteBuffer le = ByteBuffer.wrap(apk).order(ByteOrder.LITTLE_ENDIAN);
        int cdSize = le.getInt(eocdOff + 12);
        int cdOff = le.getInt(eocdOff + 16);

        byte[] sigBlock = new byte[0];
        if (cdOff >= 24 && matchesAscii(apk, cdOff - 16, "APK Sig Block 42")) {
            long blkSize = le.getLong(cdOff - 24);
            int blkStart = (int) (cdOff - blkSize - 8);
            if (blkStart > 0 && blkStart < cdOff) {
                sigBlock = Arrays.copyOfRange(apk, blkStart, cdOff);
            }
        }

        List<ZipEntryMeta> entries = parseCentralDir(apk, cdOff, cdSize);
        ZipEntryMeta xmlMeta = null;
        ZipEntryMeta dexMeta = null;
        byte[] patchedXmlRaw = null;
        byte[] patchedDexRaw = null;

        for (ZipEntryMeta m : entries) {
            if (XML_ENTRY.equals(m.name)) {
                xmlMeta = m;
                byte[] raw = readEntryBytes(apk, m);
                patchedXmlRaw = patchVolumeXml(raw);
            } else if (m.name.startsWith("classes") && m.name.endsWith(".dex") && dexMeta == null) {
                byte[] raw = readEntryBytes(apk, m);
                if (indexOfBytes(raw, "getTranslationY y:".getBytes(StandardCharsets.UTF_8)) >= 0) {
                    byte[] patched = patchVolumeDex(raw);
                    if (patched != null) {
                        dexMeta = m;
                        patchedDexRaw = patched;
                    }
                }
            }
        }
        if (xmlMeta == null || patchedXmlRaw == null) {
            throw new IllegalStateException("未找到或无法修补音量布局 XML");
        }
        if (dexMeta == null || patchedDexRaw == null) {
            throw new IllegalStateException("未找到或无法修补 VolumeItemAnimator.getTranslationY");
        }

        byte[] xmlComp = rawDeflate(patchedXmlRaw);
        long xmlCrc = crc32(patchedXmlRaw);
        long dexCrc = crc32(patchedDexRaw);

        int xmlPad = xmlMeta.compSize - xmlComp.length;
        boolean canInPlace = (xmlPad == 0 || xmlPad >= 4) && (dexMeta.method == 0 && dexMeta.compSize == patchedDexRaw.length);

        File tmpOut = new File(dstFile.getAbsolutePath() + ".tmp");
        if (canInPlace) {
            byte[] out = Arrays.copyOf(apk, apk.length);
            ByteBuffer ob = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
            int lh = xmlMeta.lhOff;
            int flag = ob.getShort(lh + 6) & 0xffff;
            int fnLen = ob.getShort(lh + 26) & 0xffff;
            int exLen = ob.getShort(lh + 28) & 0xffff;
            int dStart = lh + 30 + fnLen + exLen;
            int dEnd = dStart + xmlMeta.compSize;
            byte[] origEx = Arrays.copyOfRange(out, lh + 30 + fnLen, dStart);
            byte[] newEx = origEx;
            if (xmlPad >= 4) {
                newEx = new byte[exLen + xmlPad];
                System.arraycopy(origEx, 0, newEx, 0, exLen);
                ByteBuffer eb = ByteBuffer.wrap(newEx).order(ByteOrder.LITTLE_ENDIAN);
                eb.putShort(exLen, (short) 0xCAFE);
                eb.putShort(exLen + 2, (short) (xmlPad - 4));
            }
            ob.putShort(lh + 28, (short) newEx.length);
            updateCrcSize(ob, lh, flag, dEnd, (int) xmlCrc, xmlComp.length);
            System.arraycopy(newEx, 0, out, lh + 30 + fnLen, newEx.length);
            System.arraycopy(xmlComp, 0, out, lh + 30 + fnLen + newEx.length, xmlComp.length);

            int dlh = dexMeta.lhOff;
            int dflag = ob.getShort(dlh + 6) & 0xffff;
            int dfnLen = ob.getShort(dlh + 26) & 0xffff;
            int dexLen = ob.getShort(dlh + 28) & 0xffff;
            int ddStart = dlh + 30 + dfnLen + dexLen;
            int ddEnd = ddStart + patchedDexRaw.length;
            updateCrcSize(ob, dlh, dflag, ddEnd, (int) dexCrc, patchedDexRaw.length);
            System.arraycopy(patchedDexRaw, 0, out, ddStart, patchedDexRaw.length);

            ob.putInt(xmlMeta.cdEntryOff + 16, (int) xmlCrc);
            ob.putInt(xmlMeta.cdEntryOff + 20, xmlComp.length);
            ob.putInt(dexMeta.cdEntryOff + 16, (int) dexCrc);

            writeAllBytes(tmpOut, out);
            System.out.println("PatchSysUI 成功(原地零位移): dex=" + dexMeta.name + " xmlPad=" + xmlPad + " 耗时=" + (System.currentTimeMillis() - t0) + "ms");
        } else {
            rebuildAlignedApk(apk, entries, xmlMeta, xmlComp, (int) xmlCrc, patchedXmlRaw.length,
                    dexMeta, patchedDexRaw, (int) dexCrc, sigBlock, eocdOff, tmpOut);
            System.out.println("PatchSysUI 成功(4K对齐重建): dex=" + dexMeta.name + " xmlComp=" + xmlComp.length + " 耗时=" + (System.currentTimeMillis() - t0) + "ms");
        }

        if (dstFile.exists()) dstFile.delete();
        if (!tmpOut.renameTo(dstFile)) {
            throw new IOException("重命名输出文件失败");
        }
    }

    private static void patchGamesApk(File srcFile, File dstFile, int marginDp) throws Exception {
        long t0 = System.currentTimeMillis();
        byte[] apk = readAllBytes(srcFile);
        int eocdOff = findEocd(apk);
        if (eocdOff < 0) throw new IllegalStateException("找不到 OplusGames ZIP EOCD");
        ByteBuffer le = ByteBuffer.wrap(apk).order(ByteOrder.LITTLE_ENDIAN);
        int cdSize = le.getInt(eocdOff + 12);
        int cdOff = le.getInt(eocdOff + 16);

        byte[] sigBlock = new byte[0];
        if (cdOff >= 24 && matchesAscii(apk, cdOff - 16, "APK Sig Block 42")) {
            long blkSize = le.getLong(cdOff - 24);
            int blkStart = (int) (cdOff - blkSize - 8);
            if (blkStart > 0 && blkStart < cdOff) {
                sigBlock = Arrays.copyOfRange(apk, blkStart, cdOff);
            }
        }

        List<ZipEntryMeta> entries = parseCentralDir(apk, cdOff, cdSize);
        ZipEntryMeta dexMeta = null;
        byte[] patchedDexRaw = null;
        byte[] marker = "resolveGreaterThanOs16Config: isPhoneLandScape = ".getBytes(StandardCharsets.UTF_8);
        for (ZipEntryMeta m : entries) {
            if (m.name.startsWith("classes") && m.name.endsWith(".dex")) {
                byte[] raw = readEntryBytes(apk, m);
                if (indexOfBytes(raw, marker) >= 0) {
                    dexMeta = m;
                    patchedDexRaw = patchGamesDex(raw, marginDp);
                    break;
                }
            }
        }
        if (dexMeta == null || patchedDexRaw == null) {
            throw new IllegalStateException("未找到或无法修补 OplusGames MultiVolumeView DEX");
        }

        long dexCrc = crc32(patchedDexRaw);
        File tmpOut = new File(dstFile.getAbsolutePath() + ".tmp");
        if (dexMeta.method == 0 && dexMeta.compSize == patchedDexRaw.length) {
            byte[] out = Arrays.copyOf(apk, apk.length);
            ByteBuffer ob = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
            int dlh = dexMeta.lhOff;
            int dflag = ob.getShort(dlh + 6) & 0xffff;
            int dfnLen = ob.getShort(dlh + 26) & 0xffff;
            int dexLen = ob.getShort(dlh + 28) & 0xffff;
            int ddStart = dlh + 30 + dfnLen + dexLen;
            int ddEnd = ddStart + patchedDexRaw.length;
            updateCrcSize(ob, dlh, dflag, ddEnd, (int) dexCrc, patchedDexRaw.length);
            System.arraycopy(patchedDexRaw, 0, out, ddStart, patchedDexRaw.length);
            ob.putInt(dexMeta.cdEntryOff + 16, (int) dexCrc);
            writeAllBytes(tmpOut, out);
            System.out.println("PatchGames 成功(原地零位移): dex=" + dexMeta.name + " marginDp=" + marginDp + " 耗时=" + (System.currentTimeMillis() - t0) + "ms");
        } else {
            rebuildAlignedApk(apk, entries, null, null, 0, 0,
                    dexMeta, patchedDexRaw, (int) dexCrc, sigBlock, eocdOff, tmpOut);
            System.out.println("PatchGames 成功(4K对齐重建): dex=" + dexMeta.name + " marginDp=" + marginDp + " 耗时=" + (System.currentTimeMillis() - t0) + "ms");
        }
        if (dstFile.exists()) dstFile.delete();
        if (!tmpOut.renameTo(dstFile)) {
            throw new IOException("重命名输出文件失败");
        }
    }

    private static byte[] patchGamesDex(byte[] raw, int marginDp) throws Exception {
        byte[] patPad = new byte[] {
            0x13, 0x0c, (byte) 0xa2, 0x00,
            0x13, 0x0d, 0x78, 0x00,
            0x13, 0x0e, 0x56, 0x00,
            0x13, 0x0f, (byte) 0x80, 0x00
        };
        List<Integer> padHits = new ArrayList<>();
        int searchPos = 0;
        while (searchPos <= raw.length - patPad.length) {
            int idx = indexOfBytesFrom(raw, patPad, searchPos);
            if (idx < 0) break;
            padHits.add(idx);
            searchPos = idx + 2;
        }
        if (padHits.size() != 1) {
            throw new IllegalStateException("OplusGames padding特征匹配数异常: " + padHits.size());
        }
        int base = padHits.get(0);
        int winEnd = Math.min(raw.length, base + 0x200);
        byte[] pat35 = new byte[] { 0x14, 0x03, 0x33, 0x33, (byte) 0xb3, 0x3e };
        int idx35 = indexOfBytesRange(raw, pat35, base, winEnd);
        if (idx35 < 0) {
            throw new IllegalStateException("OplusGames 未找到 0.35f 锚点特征");
        }
        byte[] patBias = new byte[] { 0x15, 0x03, (byte) 0x80, 0x3e };
        List<Integer> biasHits = new ArrayList<>();
        int bPos = base;
        while (bPos <= winEnd - patBias.length) {
            int idx = indexOfBytesRange(raw, patBias, bPos, winEnd);
            if (idx < 0) break;
            biasHits.add(idx);
            bPos = idx + 2;
        }
        if (biasHits.size() != 1) {
            throw new IllegalStateException("OplusGames 0.25f 特征匹配数异常: " + biasHits.size());
        }
        int biasOff = biasHits.get(0);

        byte[] dex = Arrays.copyOf(raw, raw.length);
        int delta = (marginDp > 0 && marginDp < 34) ? (34 - marginDp) : 0;
        int newCallPad = 162 - delta;
        int newNormPad = 120 - delta;
        dex[base + 2] = (byte) (newCallPad & 0xff);
        dex[base + 3] = (byte) ((newCallPad >> 8) & 0xff);
        dex[base + 6] = (byte) (newNormPad & 0xff);
        dex[base + 7] = (byte) ((newNormPad >> 8) & 0xff);

        // 0.25f (0x3e800000) -> 0.09130859f (0x3dbb0000), matches SystemUI 0.0915f within 0.4px
        dex[biasOff + 2] = (byte) 0xbb;
        dex[biasOff + 3] = (byte) 0x3d;

        MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
        sha1.update(dex, 32, dex.length - 32);
        byte[] digest = sha1.digest();
        System.arraycopy(digest, 0, dex, 12, 20);
        Adler32 adler = new Adler32();
        adler.update(dex, 12, dex.length - 12);
        ByteBuffer.wrap(dex).order(ByteOrder.LITTLE_ENDIAN).putInt(8, (int) adler.getValue());
        return dex;
    }

    private static void rebuildAlignedApk(
            byte[] apk, List<ZipEntryMeta> entries,
            ZipEntryMeta xmlMeta, byte[] xmlComp, int xmlCrc, int xmlUsize,
            ZipEntryMeta dexMeta, byte[] dexRaw, int dexCrc,
            byte[] sigBlock, int eocdOff, File outFile) throws IOException {

        ByteBuffer srcLe = ByteBuffer.wrap(apk).order(ByteOrder.LITTLE_ENDIAN);
        try (BufferedOutputStream bos = new BufferedOutputStream(new FileOutputStream(outFile), 1 << 20)) {
            long curOff = 0;
            ByteArrayOutputStream cdOut = new ByteArrayOutputStream(entries.size() * 96);

            for (ZipEntryMeta m : entries) {
                int lh = m.lhOff;
                int flag = srcLe.getShort(lh + 6) & 0xffff;
                int fnLen = srcLe.getShort(lh + 26) & 0xffff;
                int exLen = srcLe.getShort(lh + 28) & 0xffff;
                int dataStart = lh + 30 + fnLen + exLen;
                int method = m.method;

                byte[] payload;
                int crc, csize, usize;
                if (m == xmlMeta) {
                    payload = xmlComp; crc = xmlCrc; csize = xmlComp.length; usize = xmlUsize;
                    method = 8;
                } else if (m == dexMeta) {
                    payload = dexRaw; crc = dexCrc; csize = dexRaw.length; usize = dexRaw.length;
                    method = 0;
                } else {
                    payload = Arrays.copyOfRange(apk, dataStart, dataStart + m.compSize);
                    crc = m.crc; csize = m.compSize; usize = m.uncompSize;
                }

                int newFlag = flag & ~0x08;
                byte[] nameBytes = Arrays.copyOfRange(apk, lh + 30, lh + 30 + fnLen);
                byte[] extra = new byte[0];
                if (method == 0) {
                    int align = (m.name.endsWith(".so") || m.name.endsWith(".dex") || m.name.equals("resources.arsc")) ? 4096 : 4;
                    long headerEnd = curOff + 30 + fnLen;
                    int rem = (int) (headerEnd % align);
                    int need = (rem == 0) ? 0 : (align - rem);
                    if (need > 0) extra = new byte[need];
                }

                byte[] newLh = new byte[30];
                ByteBuffer lb = ByteBuffer.wrap(newLh).order(ByteOrder.LITTLE_ENDIAN);
                lb.putInt(0, 0x04034b50);
                lb.putShort(4, srcLe.getShort(lh + 4));
                lb.putShort(6, (short) newFlag);
                lb.putShort(8, (short) method);
                lb.putShort(10, srcLe.getShort(lh + 10));
                lb.putShort(12, srcLe.getShort(lh + 12));
                lb.putInt(14, crc);
                lb.putInt(18, csize);
                lb.putInt(22, usize);
                lb.putShort(26, (short) fnLen);
                lb.putShort(28, (short) extra.length);

                long entryLhOff = curOff;
                bos.write(newLh);
                bos.write(nameBytes);
                if (extra.length > 0) bos.write(extra);
                bos.write(payload);
                curOff += 30 + fnLen + extra.length + payload.length;

                byte[] cdRec = Arrays.copyOfRange(apk, m.cdEntryOff, m.cdEntryOff + m.cdEntryLen);
                ByteBuffer cb = ByteBuffer.wrap(cdRec).order(ByteOrder.LITTLE_ENDIAN);
                cb.putShort(8, (short) newFlag);
                cb.putShort(10, (short) method);
                cb.putInt(16, crc);
                cb.putInt(20, csize);
                cb.putInt(24, usize);
                cb.putInt(42, (int) entryLhOff);
                cdOut.write(cdRec);
            }

            if (sigBlock.length > 0) {
                bos.write(sigBlock);
                curOff += sigBlock.length;
            }
            long newCdOff = curOff;
            byte[] cdBytes = cdOut.toByteArray();
            bos.write(cdBytes);

            byte[] eocd = Arrays.copyOfRange(apk, eocdOff, apk.length);
            ByteBuffer eb = ByteBuffer.wrap(eocd).order(ByteOrder.LITTLE_ENDIAN);
            eb.putInt(12, cdBytes.length);
            eb.putInt(16, (int) newCdOff);
            bos.write(eocd);
        }
    }

    private static byte[] patchVolumeXml(byte[] raw) {
        byte[] xml = Arrays.copyOf(raw, raw.length);
        ByteBuffer bb = ByteBuffer.wrap(xml).order(ByteOrder.LITTLE_ENDIAN);
        if (bb.getShort(0) != 0x0003) throw new IllegalStateException("非 AXML 格式");

        String[] strings = null;
        int pos = 8;
        int strIdxTop2Bottom = -1, strIdxTop2Top = -1, strIdxVertBias = -1, strIdxId = -1;
        int rvId = 0;
        boolean patchedIcon = false, patchedRv = false, patchedSetting = false;

        while (pos + 8 <= xml.length) {
            int type = bb.getShort(pos) & 0xffff;
            int chunkSize = bb.getInt(pos + 4);
            if (chunkSize <= 0) break;

            if (type == 0x0001) {
                strings = parseStringPool(xml, pos);
                for (int i = 0; i < strings.length; i++) {
                    if ("layout_constraintTop_toBottomOf".equals(strings[i])) strIdxTop2Bottom = i;
                    else if ("layout_constraintTop_toTopOf".equals(strings[i])) strIdxTop2Top = i;
                    else if ("layout_constraintVertical_bias".equals(strings[i])) strIdxVertBias = i;
                    else if ("id".equals(strings[i])) strIdxId = i;
                }
            } else if (type == 0x0102 && strings != null) {
                int nameIdx = bb.getInt(pos + 20);
                String tag = (nameIdx >= 0 && nameIdx < strings.length) ? strings[nameIdx] : "";
                int attrStart = bb.getShort(pos + 24) & 0xffff;
                int attrSize = bb.getShort(pos + 26) & 0xffff;
                int attrCount = bb.getShort(pos + 28) & 0xffff;
                int base = pos + 16 + attrStart;

                if (tag.equals("ImageView") && !patchedIcon) {
                    for (int i = 0; i < attrCount; i++) {
                        int a = base + i * attrSize;
                        int aName = bb.getInt(a + 4);
                        int aType = bb.get(a + 15) & 0xff;
                        int aData = bb.getInt(a + 16);
                        if (aName == strIdxVertBias && aType == 0x04 && Math.abs(Float.intBitsToFloat(aData) - 0.12f) < 0.005f) {
                            bb.putInt(a + 16, Float.floatToRawIntBits(0.015f));
                            patchedIcon = true;
                        }
                    }
                } else if (tag.contains("RecyclerView") && !patchedRv) {
                    for (int i = 0; i < attrCount; i++) {
                        int a = base + i * attrSize;
                        int aName = bb.getInt(a + 4);
                        int aType = bb.get(a + 15) & 0xff;
                        int aData = bb.getInt(a + 16);
                        if (aName == strIdxId && aType == 0x01) {
                            rvId = aData;
                        } else if (aName == strIdxVertBias && aType == 0x04 && Math.abs(Float.intBitsToFloat(aData) - 0.25f) < 0.005f) {
                            bb.putInt(a + 16, Float.floatToRawIntBits(0.0915f));
                            patchedRv = true;
                        }
                    }
                } else if (tag.contains("OplusVolumeSettingsButton") && !patchedSetting) {
                    if (rvId == 0 || strIdxTop2Bottom < 0 || strIdxTop2Top < 0) {
                        throw new IllegalStateException("找不到设置键约束所需属性索引");
                    }
                    boolean okTop = false, okBias = false;
                    for (int i = 0; i < attrCount; i++) {
                        int a = base + i * attrSize;
                        int aName = bb.getInt(a + 4);
                        int aType = bb.get(a + 15) & 0xff;
                        int aData = bb.getInt(a + 16);
                        if (aName == strIdxTop2Top && aType == 0x10 && aData == 0) {
                            bb.putInt(a + 4, strIdxTop2Bottom);
                            bb.put(a + 15, (byte) 0x01);
                            bb.putInt(a + 16, rvId);
                            okTop = true;
                        } else if (aName == strIdxVertBias && aType == 0x04 && Math.abs(Float.intBitsToFloat(aData) - 0.80f) < 0.01f) {
                            bb.putInt(a + 16, Float.floatToRawIntBits(0.07f));
                            okBias = true;
                        }
                    }
                    patchedSetting = okTop && okBias;
                }
            }
            pos += chunkSize;
        }
        if (!patchedIcon || !patchedRv || !patchedSetting) {
            throw new IllegalStateException("XML 特征匹配不完整: icon=" + patchedIcon + " rv=" + patchedRv + " setting=" + patchedSetting);
        }
        return xml;
    }

    private static byte[] patchVolumeDex(byte[] raw) throws Exception {
        List<Integer> hits = new ArrayList<>();
        for (int i = 0; i < raw.length - 12; i += 2) {
            if (raw[i] == 0x14
                    && (raw[i + 2] & 0xff) == 0xae
                    && (raw[i + 3] & 0xff) == 0x47
                    && (raw[i + 4] & 0xff) == 0x61
                    && (raw[i + 5] & 0xff) == 0x3e
                    && (raw[i + 6] & 0xff) == 0xc8
                    && (raw[i + 8] & 0xff) == 0x2e) {
                hits.add(i);
            }
        }
        if (hits.size() != 1) {
            throw new IllegalStateException("DEX 0.22f 特征匹配数异常: " + hits.size());
        }
        byte[] dex = Arrays.copyOf(raw, raw.length);
        int off = hits.get(0);
        dex[off + 2] = 0; dex[off + 3] = 0; dex[off + 4] = 0; dex[off + 5] = 0;

        MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
        sha1.update(dex, 32, dex.length - 32);
        byte[] digest = sha1.digest();
        System.arraycopy(digest, 0, dex, 12, 20);
        Adler32 adler = new Adler32();
        adler.update(dex, 12, dex.length - 12);
        ByteBuffer.wrap(dex).order(ByteOrder.LITTLE_ENDIAN).putInt(8, (int) adler.getValue());
        return dex;
    }

    private static String[] parseStringPool(byte[] xml, int pos) {
        ByteBuffer bb = ByteBuffer.wrap(xml).order(ByteOrder.LITTLE_ENDIAN);
        int strCount = bb.getInt(pos + 8);
        int flags = bb.getInt(pos + 16);
        int stringsStart = bb.getInt(pos + 20);
        boolean utf8 = (flags & 0x100) != 0;
        String[] res = new String[strCount];
        int dataBase = pos + stringsStart;
        for (int i = 0; i < strCount; i++) {
            int off = dataBase + bb.getInt(pos + 28 + i * 4);
            if (utf8) {
                int len1 = xml[off++] & 0xff;
                if ((len1 & 0x80) != 0) off++;
                int blen = xml[off++] & 0xff;
                if ((blen & 0x80) != 0) blen = ((blen & 0x7f) << 8) | (xml[off++] & 0xff);
                res[i] = new String(xml, off, blen, StandardCharsets.UTF_8);
            } else {
                int clen = bb.getShort(off) & 0xffff;
                off += 2;
                if ((clen & 0x8000) != 0) {
                    clen = ((clen & 0x7fff) << 16) | (bb.getShort(off) & 0xffff);
                    off += 2;
                }
                res[i] = new String(xml, off, clen * 2, StandardCharsets.UTF_16LE);
            }
        }
        return res;
    }

    private static void updateCrcSize(ByteBuffer ob, int lh, int flag, int dEnd, int crc, int csize) {
        if ((flag & 0x08) == 0) {
            ob.putInt(lh + 14, crc);
            ob.putInt(lh + 18, csize);
        } else {
            if (ob.getInt(dEnd) == 0x08074b50) {
                ob.putInt(dEnd + 4, crc);
                ob.putInt(dEnd + 8, csize);
            } else {
                ob.putInt(dEnd, crc);
                ob.putInt(dEnd + 4, csize);
            }
        }
    }

    private static class ZipEntryMeta {
        String name;
        int method, crc, compSize, uncompSize, lhOff, cdEntryOff, cdEntryLen;
    }

    private static List<ZipEntryMeta> parseCentralDir(byte[] apk, int cdOff, int cdSize) {
        ByteBuffer bb = ByteBuffer.wrap(apk).order(ByteOrder.LITTLE_ENDIAN);
        List<ZipEntryMeta> list = new ArrayList<>();
        int p = cdOff, end = cdOff + cdSize;
        while (p < end) {
            if (bb.getInt(p) != 0x02014b50) throw new IllegalStateException("CD 格式异常 @" + p);
            ZipEntryMeta m = new ZipEntryMeta();
            m.cdEntryOff = p;
            m.method = bb.getShort(p + 10) & 0xffff;
            m.crc = bb.getInt(p + 16);
            m.compSize = bb.getInt(p + 20);
            m.uncompSize = bb.getInt(p + 24);
            int fnLen = bb.getShort(p + 28) & 0xffff;
            int exLen = bb.getShort(p + 30) & 0xffff;
            int cmLen = bb.getShort(p + 32) & 0xffff;
            m.lhOff = bb.getInt(p + 42);
            m.name = new String(apk, p + 46, fnLen, StandardCharsets.UTF_8);
            m.cdEntryLen = 46 + fnLen + exLen + cmLen;
            list.add(m);
            p += m.cdEntryLen;
        }
        return list;
    }

    private static byte[] readEntryBytes(byte[] apk, ZipEntryMeta m) throws Exception {
        ByteBuffer bb = ByteBuffer.wrap(apk).order(ByteOrder.LITTLE_ENDIAN);
        int fnLen = bb.getShort(m.lhOff + 26) & 0xffff;
        int exLen = bb.getShort(m.lhOff + 28) & 0xffff;
        int dStart = m.lhOff + 30 + fnLen + exLen;
        if (m.method == 0) {
            return Arrays.copyOfRange(apk, dStart, dStart + m.compSize);
        } else if (m.method == 8) {
            Inflater inf = new Inflater(true);
            inf.setInput(apk, dStart, m.compSize);
            byte[] out = new byte[m.uncompSize];
            int n = inf.inflate(out);
            inf.end();
            if (n != m.uncompSize) throw new IllegalStateException("解压长度不符: " + n + " vs " + m.uncompSize);
            return out;
        }
        throw new IllegalStateException("不支持的压缩方式: " + m.method);
    }

    private static byte[] rawDeflate(byte[] raw) {
        Deflater def = new Deflater(Deflater.BEST_COMPRESSION, true);
        def.setInput(raw);
        def.finish();
        ByteArrayOutputStream baos = new ByteArrayOutputStream(raw.length);
        byte[] buf = new byte[4096];
        while (!def.finished()) {
            int n = def.deflate(buf);
            baos.write(buf, 0, n);
        }
        def.end();
        return baos.toByteArray();
    }

    private static long crc32(byte[] d) {
        CRC32 c = new CRC32();
        c.update(d);
        return c.getValue();
    }

    private static int findEocd(byte[] d) {
        for (int i = d.length - 22; i >= Math.max(0, d.length - 65557); i--) {
            if (d[i] == 0x50 && d[i + 1] == 0x4b && d[i + 2] == 0x05 && d[i + 3] == 0x06) return i;
        }
        return -1;
    }

    private static boolean matchesAscii(byte[] d, int off, String s) {
        if (off < 0 || off + s.length() > d.length) return false;
        for (int i = 0; i < s.length(); i++) if ((d[off + i] & 0xff) != s.charAt(i)) return false;
        return true;
    }

    private static int indexOfBytes(byte[] hay, byte[] needle) {
        return indexOfBytesRange(hay, needle, 0, hay.length);
    }

    private static int indexOfBytesFrom(byte[] hay, byte[] needle, int start) {
        return indexOfBytesRange(hay, needle, start, hay.length);
    }

    private static int indexOfBytesRange(byte[] hay, byte[] needle, int start, int end) {
        outer:
        for (int i = start; i <= end - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    private static byte[] readAllBytes(File f) throws IOException {
        byte[] buf = new byte[(int) f.length()];
        try (DataInputStream dis = new DataInputStream(new BufferedInputStream(new FileInputStream(f), 1 << 20))) {
            dis.readFully(buf);
        }
        return buf;
    }

    private static void writeAllBytes(File f, byte[] d) throws IOException {
        try (BufferedOutputStream bos = new BufferedOutputStream(new FileOutputStream(f), 1 << 20)) {
            bos.write(d);
        }
    }
}
