package Karate.micro;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 讀使用者上傳的專案程式：一個 zip，或好幾個原始碼檔。只在記憶體裡讀，不解壓到硬碟。
 * 有上限（檔案數、單檔大小、總大小），二進位檔和不是 UTF-8 的檔案跳過。
 */
public final class SourceArchive {

    static final int MAX_FILES = 5_000;
    static final long MAX_FILE_BYTES = 1_000_000;
    static final long MAX_TOTAL_BYTES = 30_000_000;

    private SourceArchive() {}

    /**
     * @param name    上傳的檔名（.zip 會展開）
     * @param out     相對路徑 → 內容
     * @param skipped 跳過的檔案和原因
     */
    public static void read(String name, byte[] bytes, Map<String, String> out, List<String> skipped) throws IOException {
        if (name.toLowerCase(java.util.Locale.ROOT).endsWith(".zip")) {
            readZip(bytes, out, skipped);
            return;
        }
        String text = text(bytes);
        if (text == null) skipped.add(name + "（不是文字檔）");
        else out.put(clean(name), text);
    }

    private static void readZip(byte[] bytes, Map<String, String> out, List<String> skipped) throws IOException {
        long total = 0;
        int files = 0;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8)) {
            ZipEntry e;
            while ((e = zip.getNextEntry()) != null) {
                if (e.isDirectory()) continue;
                String path = clean(e.getName());
                if (path.isEmpty() || path.contains("../")) { skipped.add(e.getName() + "（路徑不合法）"); continue; }
                if (++files > MAX_FILES) throw new IllegalArgumentException("zip 裡的檔案超過 " + MAX_FILES + " 個");
                byte[] data = readLimited(zip, MAX_FILE_BYTES);
                if (data == null) { skipped.add(path + "（超過 1 MB）"); continue; }
                total += data.length;
                if (total > MAX_TOTAL_BYTES) throw new IllegalArgumentException("zip 解開後超過 30 MB");
                String text = text(data);
                if (text != null) out.put(path, text);
            }
        }
        stripCommonRoot(out);
    }

    /** 讀到上限為止；超過回傳 null（剩下的不讀）。 */
    private static byte[] readLimited(InputStream in, long limit) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            if (b.size() + n > limit) return null;
            b.write(buf, 0, n);
        }
        return b.toByteArray();
    }

    /** UTF-8 文字回傳字串；有 0 位元組或不是 UTF-8 的回傳 null。 */
    private static String text(byte[] data) {
        for (byte x : data) if (x == 0) return null;
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    private static String clean(String path) {
        return path.replace('\\', '/').replaceAll("^(\\./|/)+", "");
    }

    /** zip 常常整包包在一個資料夾裡（project/src/...）：拿掉共同的第一層，檔名比較短。 */
    private static void stripCommonRoot(Map<String, String> out) {
        if (out.isEmpty()) return;
        String first = out.keySet().iterator().next();
        int slash = first.indexOf('/');
        if (slash < 0) return;
        String root = first.substring(0, slash + 1);
        if (!out.keySet().stream().allMatch(p -> p.startsWith(root))) return;
        Map<String, String> copy = new java.util.LinkedHashMap<>(out);
        out.clear();
        copy.forEach((k, v) -> out.put(k.substring(root.length()), v));
    }
}
