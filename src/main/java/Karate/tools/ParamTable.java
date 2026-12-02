package Karate.tools;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** B 線的輸出：一堆 TestRow。只是容器，沒有任何邏輯依賴 A 線。 */
public final class ParamTable {

    private final List<TestRow> rows = new ArrayList<>();
    /** Agent 提出、還沒確認的參數 */
    private final List<DeclaredParam> declared = new ArrayList<>();
    /** 真實 API 確認過的參數；只有這些會進腳本 */
    private final List<DeclaredParam> confirmed = new ArrayList<>();

    public void declare(DeclaredParam d) {
        declared.add(d);
    }

    public List<DeclaredParam> declared() {
        return new ArrayList<>(declared);
    }

    public void confirm(DeclaredParam d) {
        confirmed.add(d);
    }

    public List<DeclaredParam> confirmed() {
        return new ArrayList<>(confirmed);
    }

    public void add(TestRow row) {
        if (row != null) rows.add(row);
    }

    public void addAll(List<TestRow> more) {
        if (more != null) more.forEach(this::add);
    }

    /** 拿掉端點、類別、值都相同的列（來源不同也算相同）；回傳拿掉幾列。 */
    public int removeDuplicates() {
        Set<String> seen = new LinkedHashSet<>();
        int before = rows.size();
        rows.removeIf(r -> !seen.add(r.endpointKey() + "|" + r.cls() + "|" + new java.util.TreeMap<>(r.values())));
        return before - rows.size();
    }

    /** 換掉一個端點的所有列，修復之後用。 */
    public void replaceEndpoint(String endpointKey, List<TestRow> newRows) {
        rows.removeIf(r -> r.endpointKey().equals(endpointKey));
        rows.addAll(newRows);
    }

    public List<TestRow> rows() {
        return new ArrayList<>(rows);
    }

    public boolean isEmpty() {
        return rows.isEmpty();
    }

    public int size() {
        return rows.size();
    }

    /** 表中出現過的端點（依出現順序，去重）。 */
    public Set<String> endpointKeys() {
        Set<String> keys = new LinkedHashSet<>();
        for (TestRow r : rows) keys.add(r.endpointKey());
        return keys;
    }

    /** 取某端點、某類別的所有列（依加入順序）。 */
    public List<TestRow> find(String endpointKey, String cls) {
        List<TestRow> out = new ArrayList<>();
        for (TestRow r : rows)
            if (r.endpointKey().equals(endpointKey) && r.cls().equals(cls)) out.add(r);
        return out;
    }

    /** 給日誌用的摘要：每個端點各類別幾列。 */
    public String summary() {
        StringBuilder sb = new StringBuilder();
        for (String ep : endpointKeys()) {
            sb.append("  ").append(ep).append("  →  ")
              .append("POSITIVE=").append(find(ep, TestRow.POSITIVE).size()).append(", ")
              .append("NEG_4XX=").append(find(ep, TestRow.NEG_4XX).size()).append(", ")
              .append("NEG_5XX=").append(find(ep, TestRow.NEG_5XX).size()).append("\n");
        }
        return sb.toString();
    }
}
