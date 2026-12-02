package Karate.tools;

import java.net.http.HttpRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * API 要認證時，把使用者提供的 key 帶上。key 不寫進腳本，腳本執行時才從環境讀取，
 * 這樣產生的 .feature 可以放心給別人看。
 *
 * 設定方式：環境變數 LATGA_API_KEY，或 -Dlatga.api.key=...
 */
public final class ApiAuth {

    public static final String ENV_NAME = "LATGA_API_KEY";
    public static final String PROPERTY_NAME = "latga.api.key";
    private static final String SCRIPT_VARIABLE = "latgaApiKey";

    private ApiAuth() {}

    /** @param prefix 值的前綴，例如 "Bearer "；沒有是空字串 */
    public record Scheme(String in, String name, String prefix) {}

    public static String key() {
        String v = System.getProperty(PROPERTY_NAME);
        if (v == null || v.isBlank()) v = System.getenv(ENV_NAME);
        return v == null || v.isBlank() ? null : v.trim();
    }

    public static List<String> schemeNames(SwaggerSpec spec) {
        List<String> names = new ArrayList<>();
        spec.authSchemes().forEach(s -> names.add(s.name()));
        return names;
    }

    /** API 要認證、卻沒有 key：所有請求都會被擋，參數驗證的結果都不可信。 */
    public static boolean blocked(SwaggerSpec spec) {
        return !spec.authSchemes().isEmpty() && key() == null;
    }

    /** HTTP 驗證用：把 key 放進 header。 */
    public static void applyHeaders(SwaggerSpec spec, HttpRequest.Builder request) {
        String key = key();
        if (key == null) return;
        for (Scheme s : spec.authSchemes())
            if ("header".equals(s.in())) request.header(s.name(), s.prefix() + key);
    }

    /** HTTP 驗證用：回傳要加在網址後面的查詢參數（已 encode），沒有是空字串。 */
    public static String queryString(SwaggerSpec spec) {
        String key = key();
        if (key == null) return "";
        StringBuilder sb = new StringBuilder();
        for (Scheme s : spec.authSchemes()) {
            if (!"query".equals(s.in())) continue;
            if (sb.length() > 0) sb.append('&');
            sb.append(java.net.URLEncoder.encode(s.name(), java.nio.charset.StandardCharsets.UTF_8)).append('=')
              .append(java.net.URLEncoder.encode(key, java.nio.charset.StandardCharsets.UTF_8));
        }
        return sb.toString();
    }

    /**
     * 腳本用：拿掉 LLM 寫的認證步驟（通常是編的假 key），在 Background 的 url 後面加上正確的步驟。
     * Swagger 沒有宣告認證時原樣回傳。
     */
    public static String applyToScript(String script, SwaggerSpec spec) {
        List<Scheme> schemes = spec.authSchemes();
        if (schemes.isEmpty() || script == null) return script;

        List<Pattern> stale = new ArrayList<>();
        for (Scheme s : schemes)
            stale.add(Pattern.compile("(?i)^\\s*(?:\\*|Given|And|When|Then)\\s+(?:header|param)\\s+[\"']?"
                    + Pattern.quote(s.name()) + "[\"']?\\s*=.*"));

        String eol = script.contains("\r\n") ? "\r\n" : "\n";
        List<String> out = new ArrayList<>();
        int urlLine = -1;
        boolean inBackground = false;
        for (String line : script.split("\r?\n", -1)) {
            String t = line.trim();
            if (t.contains(SCRIPT_VARIABLE) || stale.stream().anyMatch(p -> p.matcher(line).matches())) continue;
            if (t.startsWith("Background:")) inBackground = true;
            else if (t.startsWith("Scenario")) inBackground = false;
            out.add(line);
            if (inBackground && urlLine < 0 && t.matches("\\*\\s+url\\s+.*")) urlLine = out.size();
        }
        if (urlLine < 0) return script;

        List<String> steps = new ArrayList<>();
        steps.add("    * def " + SCRIPT_VARIABLE + " = karate.properties['" + PROPERTY_NAME + "'] || java.lang.System.getenv('" + ENV_NAME + "')");
        List<String> headers = new ArrayList<>();
        for (Scheme s : schemes) {
            if ("header".equals(s.in())) {
                headers.add("'" + s.name() + "': " + (s.prefix().isEmpty() ? "'#(" + SCRIPT_VARIABLE + ")'"
                        : "'#(\"" + s.prefix() + "\" + " + SCRIPT_VARIABLE + ")'"));
            } else if ("query".equals(s.in())) {
                steps.add("    * param " + s.name() + " = " + SCRIPT_VARIABLE);
            }
        }
        if (!headers.isEmpty()) steps.add("    * configure headers = { " + String.join(", ", headers) + " }");
        out.addAll(urlLine, steps);
        return String.join(eol, out);
    }
}
