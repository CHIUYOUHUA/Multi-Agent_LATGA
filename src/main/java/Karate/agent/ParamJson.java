package Karate.agent;

/** 從 LLM 的回應裡取出 JSON（去掉 ```json 圍欄和前後的說明文字）。 */
final class ParamJson {

    private ParamJson() {}

    static String extract(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        int obj = s.indexOf('{');
        int arr = s.indexOf('[');
        if (obj < 0 && arr < 0) return s;
        boolean isArray = arr >= 0 && (obj < 0 || arr < obj);
        int start = isArray ? arr : obj;
        int end = s.lastIndexOf(isArray ? ']' : '}');
        return end > start ? s.substring(start, end + 1) : s;
    }
}
