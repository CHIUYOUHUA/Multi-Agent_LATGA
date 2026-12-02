package Karate.tools;

import FileChooser.MultiFileChooser.FileData;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * API 操作提取器 - 使用正則表達式分析 Swagger/ODG 文件
 * 提取 API 操作數量、名稱、路徑等信息，用於後續比對驗證
 *
 * @author StaticBlackbox Team
 * @version 1.4 - Fixed path-template brace counting & JSON ODG support
 */
public class ApiOperationExtractor {

    /**
     * API 操作信息封裝類
     */
    public static class ApiOperation {
        private final String method;
        private final String path;
        private final String operationId;
        private final String summary;

        public ApiOperation(String method, String path, String operationId, String summary) {
            this.method = method.toUpperCase();
            this.path = path;
            this.operationId = operationId;
            this.summary = summary;
        }

        public String getMethod() { return method; }
        public String getPath() { return path; }
        public String getOperationId() { return operationId; }
        public String getSummary() { return summary; }
        public String getFullSignature() { return method + " " + path; }

        @Override
        public String toString() {
            return String.format("%s %s (%s)", method, path,
                    operationId != null ? operationId : "N/A");
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof ApiOperation)) return false;
            ApiOperation other = (ApiOperation) obj;
            return Objects.equals(method, other.method) &&
                    Objects.equals(path, other.path);
        }

        @Override
        public int hashCode() {
            return Objects.hash(method, path);
        }
    }

    /**
     * API 分析結果封裝類
     */
    public static class ApiAnalysisResult {
        private final List<ApiOperation> operations;
        private final Map<String, Integer> methodCounts;
        private final int totalOperations;
        private final String sourceType;
        private final List<String> warnings;

        public ApiAnalysisResult(List<ApiOperation> operations, String sourceType) {
            this.operations = new ArrayList<>(operations);
            this.sourceType = sourceType;
            this.totalOperations = operations.size();
            this.warnings = new ArrayList<>();
            this.methodCounts = new HashMap<>();
            for (ApiOperation op : operations) {
                methodCounts.merge(op.getMethod(), 1, Integer::sum);
            }
        }

        public List<ApiOperation> getOperations() { return new ArrayList<>(operations); }
        public Map<String, Integer> getMethodCounts() { return new HashMap<>(methodCounts); }
        public int getTotalOperations() { return totalOperations; }
        public String getSourceType() { return sourceType; }
        public List<String> getWarnings() { return new ArrayList<>(warnings); }
        public void addWarning(String warning) { this.warnings.add(warning); }
        public int getMethodCount(String method) {
            return methodCounts.getOrDefault(method.toUpperCase(), 0);
        }

        public String getSummary() {
            StringBuilder summary = new StringBuilder();
            summary.append(String.format("總操作數: %d 個", totalOperations));
            if (!methodCounts.isEmpty()) {
                summary.append(" (");
                List<String> methodStats = new ArrayList<>();
                for (Map.Entry<String, Integer> entry : methodCounts.entrySet()) {
                    methodStats.add(entry.getKey() + ":" + entry.getValue());
                }
                summary.append(String.join(", ", methodStats));
                summary.append(")");
            }
            return summary.toString();
        }
    }

    public ApiAnalysisResult extractApiOperations(List<FileData> fileDataList) {
        List<ApiOperation> allOperations = new ArrayList<>();
        String sourceType = "mixed";
        List<String> warnings = new ArrayList<>();

        if (fileDataList == null || fileDataList.isEmpty()) {
            return new ApiAnalysisResult(allOperations, "empty");
        }

        System.out.println(" 開始分析 " + fileDataList.size() + " 個文件...");

        for (FileData fileData : fileDataList) {
            String fileName = fileData.getFileName().toLowerCase();
            String content = fileData.getContent();
            System.out.println(" 處理文件: " + fileName);

            try {
                if (fileName.endsWith(".json") || fileName.contains("swagger")) {
                    // ✅ 修正：先嘗試 ODG JSON 格式，再嘗試 Swagger
                    if (isOdgJson(content)) {
                        List<ApiOperation> odgOps = extractFromOdgJson(content);
                        allOperations.addAll(odgOps);
                        sourceType = allOperations.size() == odgOps.size() ? "odg" : "mixed";
                        // suppressed detail log
                    } else {
                        List<ApiOperation> swaggerOps = extractFromSwagger(content);
                        allOperations.addAll(swaggerOps);
                        sourceType = allOperations.size() == swaggerOps.size() ? "swagger" : "mixed";
                        // suppressed detail log
                    }
                } else if (fileName.endsWith(".yaml") || fileName.endsWith(".yml")) {
                    List<ApiOperation> yamlOps = extractFromSwaggerYaml(content);
                    allOperations.addAll(yamlOps);
                    sourceType = allOperations.size() == yamlOps.size() ? "swagger" : "mixed";
                    System.out.println("   Swagger YAML: 提取了 " + yamlOps.size() + " 個操作");
                } else if (fileName.endsWith(".dot") || fileName.contains("odg")) {
                    List<ApiOperation> odgOps = extractFromOdg(content);
                    allOperations.addAll(odgOps);
                    sourceType = allOperations.size() == odgOps.size() ? "odg" : "mixed";
                    System.out.println("   ODG: 提取了 " + odgOps.size() + " 個操作");
                } else if (fileName.endsWith(".feature")) {
                    // ✅ 修正D：.feature 是 Karate 腳本，不是 API 規格文件，
                    //          改用既有的 Karate 專用解析（找 Given path + When method 配對），
                    //          不要走會抓出破碎路徑片段的通用 regex fallback。
                    List<ApiOperation> karateOps = extractImplementedOperations(content);
                    allOperations.addAll(karateOps);
                    sourceType = allOperations.size() == karateOps.size() ? "karate" : "mixed";
                    System.out.println("   Karate Feature: 提取了 " + karateOps.size() + " 個操作");
                } else if (fileName.endsWith(".tsx") || fileName.endsWith(".ts") ||
                        fileName.endsWith(".jsx") || fileName.endsWith(".js") ||
                        fileName.endsWith(".py") || fileName.endsWith(".java") ||
                        fileName.endsWith(".go") || fileName.endsWith(".rb") ||
                        fileName.endsWith(".php")) {
                    // ✅ 修正D：前端/後端原始碼檔案沒有結構化的 API 規格可言，
                    //          通用 regex fallback 在這類檔案上常會抓到字串片段、
                    //          import 路徑等假端點（例如 /a、/Random、/images）。
                    //          與其用會產生噪音的猜測，不如直接略過，只記警告。
                    warnings.add("略過原始碼檔案（非 API 規格來源，不嘗試猜測端點）: " + fileName);
                    System.out.println("   略過原始碼檔案，不進行端點猜測: " + fileName);
                } else {
                    warnings.add("未知文件類型: " + fileName);
                    List<ApiOperation> genericOps = extractFromGeneric(content);
                    allOperations.addAll(genericOps);
                    System.out.println("   通用解析: 提取了 " + genericOps.size() + " 個操作");
                }
            } catch (Exception e) {
                String errorMsg = "解析文件 " + fileName + " 時發生錯誤: " + e.getMessage();
                warnings.add(errorMsg);
                System.err.println(" " + errorMsg);
                e.printStackTrace();
            }
        }

        Set<ApiOperation> uniqueOps = new LinkedHashSet<>(allOperations);
        ApiAnalysisResult result = new ApiAnalysisResult(new ArrayList<>(uniqueOps), sourceType);
        warnings.forEach(result::addWarning);

        if (uniqueOps.size() < allOperations.size()) {
            String dedupeMsg = String.format("發現重複操作 %d 個，已自動去重",
                    allOperations.size() - uniqueOps.size());
            result.addWarning(dedupeMsg);
            System.out.println(" " + dedupeMsg);
        }

        System.out.println(" 總計提取 " + uniqueOps.size() + " 個唯一操作");
        return result;
    }

    /**
     * ✅ 新增：判斷是否為 ODG JSON 格式（含有 nodes/edges 結構）
     */
    private boolean isOdgJson(String content) {
        return content.contains("\"nodes\"") && content.contains("\"edges\"");
    }

    /**
     * ✅ 新增：專門解析 JSON 格式的 ODG（nodes/edges 結構）
     */
    private List<ApiOperation> extractFromOdgJson(String jsonContent) {
        List<ApiOperation> operations = new ArrayList<>();
        try {
            // 從 "label": "GET /path" 中提取操作
            Pattern labelPattern = Pattern.compile("\"label\"\\s*:\\s*\"([^\"]+)\"");
            Matcher labelMatcher = labelPattern.matcher(jsonContent);
            while (labelMatcher.find()) {
                String label = labelMatcher.group(1);
                ApiOperation op = parseOperationFromLabel(label);
                if (op != null) {
                    operations.add(op);
                    // suppressed ODG node log
                }
            }
            // suppressed detail log
        } catch (Exception e) {
            System.err.println("   ❌ ODG JSON 解析錯誤: " + e.getMessage());
            operations.addAll(extractFromGeneric(jsonContent));
        }
        return operations;
    }

    /**
     * ✅ 新增：解析 ODG nodes 陣列裡每個節點的 id + label（保留原始順序）。
     *    extractFromOdgJson() 只抓 label，這裡額外把 id 也抓出來，
     *    才能跟 edges 裡的 source/target 對應起來做拓撲排序。
     */
    private List<String[]> parseOdgNodesIdLabel(String jsonContent) {
        List<String[]> result = new ArrayList<>(); // 每筆 = {id, label}

        Matcher nodesArrayM = Pattern.compile("\"nodes\"\\s*:\\s*\\[").matcher(jsonContent);
        if (!nodesArrayM.find()) return result;

        int start = nodesArrayM.end();
        int depth = 1;
        int i = start;
        while (i < jsonContent.length() && depth > 0) {
            char c = jsonContent.charAt(i);
            if (c == '[') depth++;
            else if (c == ']') depth--;
            i++;
        }
        String nodesBlock = jsonContent.substring(start, Math.max(start, i - 1));

        Matcher objM = Pattern.compile("\\{[^{}]*\\}").matcher(nodesBlock);
        while (objM.find()) {
            String obj = objM.group();
            String id = extractJsonValue(obj, "id");
            String label = extractJsonValue(obj, "label");
            if (id != null) result.add(new String[]{id, label});
        }
        return result;
    }

    /**
     * ✅ 新增：解析 ODG 的 edges 依賴關係，對操作做拓撲排序，
     *    回傳「已排好順序」的操作清單，供後續 Karate 生成時決定
     *    Scenario 的先後安排（例如先建立資源才能刪除）。
     *
     *    跟 extractFromOdgJson() 的差異：
     *      - extractFromOdgJson()：只回傳操作清單，不保證順序，適合拿來算覆蓋率
     *      - extractOdgOperationsInOrder()：回傳的順序考慮了 edges 定義的依賴關係，
     *        適合拿來決定 Karate 腳本裡 Scenario 該怎麼排
     *
     *    需要搭配 OdgTopologicalSorter 類別使用（同一個 Karate.tools 套件下）。
     */
    public List<ApiOperation> extractOdgOperationsInOrder(String jsonContent) {
        List<String[]> idLabelPairs = parseOdgNodesIdLabel(jsonContent);
        if (idLabelPairs.isEmpty()) {
            // 沒有 id/label 結構可用（例如舊格式 ODG），退回原本的無序解析
            return extractFromOdgJson(jsonContent);
        }

        Map<String, ApiOperation> idToOperation = new LinkedHashMap<>();
        List<String> nodeIds = new ArrayList<>();
        for (String[] pair : idLabelPairs) {
            String id = pair[0];
            String label = pair[1];
            ApiOperation op = (label != null) ? parseOperationFromLabel(label) : null;
            if (op != null) {
                idToOperation.put(id, op);
                nodeIds.add(id);
            } else {
                System.out.println("   ⚠️  ODG 節點 '" + id + "' 的 label 無法解析為操作，略過：" + label);
            }
        }

        OdgTopologicalSorter sorter = new OdgTopologicalSorter();
        List<String> orderedIds = sorter.sortSafely(jsonContent, nodeIds);

        List<ApiOperation> orderedOperations = new ArrayList<>();
        for (String id : orderedIds) {
            ApiOperation op = idToOperation.get(id);
            if (op != null) orderedOperations.add(op);
        }
        return orderedOperations;
    }

    private List<ApiOperation> extractFromSwagger(String jsonContent) {
        List<ApiOperation> operations = new ArrayList<>();

        try {
            boolean isOpenAPI3 = jsonContent.contains("\"openapi\"") &&
                    (jsonContent.contains("\"3.0") || jsonContent.contains("\"3.1"));

            if (isOpenAPI3) {
                // suppressed detail log
                operations.addAll(extractOpenAPI3Operations(jsonContent));
                if (!operations.isEmpty()) {
                    return operations;
                }
                // suppressed detail log
            }

            System.out.println("   使用 Swagger 2.0 解析");
            Pattern pathsPattern = Pattern.compile("\"paths\"\\s*:\\s*\\{(.*?)\\}(?=\\s*,\\s*\"[^\"]*\"\\s*:|\\s*\\}\\s*$)",
                    Pattern.DOTALL);
            Matcher pathsMatcher = pathsPattern.matcher(jsonContent);

            if (pathsMatcher.find()) {
                String pathsContent = pathsMatcher.group(1);
                Pattern pathPattern = Pattern.compile("\"([^\"]+)\"\\s*:\\s*\\{([^{}]*(?:\\{[^{}]*\\}[^{}]*)*)\\}",
                        Pattern.DOTALL);
                Matcher pathMatcher = pathPattern.matcher(pathsContent);

                while (pathMatcher.find()) {
                    String path = pathMatcher.group(1);
                    String pathContent = pathMatcher.group(2);
                    Pattern methodPattern = Pattern.compile("\"(get|post|put|delete|patch|head|options)\"\\s*:\\s*\\{([^{}]*(?:\\{[^{}]*\\}[^{}]*)*)\\}",
                            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
                    Matcher methodMatcher = methodPattern.matcher(pathContent);

                    while (methodMatcher.find()) {
                        String method = methodMatcher.group(1);
                        String methodContent = methodMatcher.group(2);
                        String operationId = extractJsonValue(methodContent, "operationId");
                        String summary = extractJsonValue(methodContent, "summary");
                        operations.add(new ApiOperation(method, path, operationId, summary));
                    }
                }
            }
        } catch (Exception e) {
            System.err.println("     Swagger 解析失敗: " + e.getMessage());
            operations.addAll(extractFromGeneric(jsonContent));
        }

        return operations;
    }

    /**
     * ✅ 修正：OpenAPI 3.0.x 專用解析
     *    核心修正：大括號計數時跳過 JSON 字串內容，
     *    避免路徑模板中的 {param} 被誤算為 JSON 物件括號。
     *    額外修正：為每個 HTTP 方法各自提取 operationId/summary，
     *    而不是從整個 pathBlock 取第一個。
     */
    private List<ApiOperation> extractOpenAPI3Operations(String jsonContent) {
        List<ApiOperation> operations = new ArrayList<>();

        try {
            // 找到所有以 / 開頭的路徑 key
            Pattern pathPattern = Pattern.compile("\"(/[^\"]+)\"\\s*:\\s*\\{");
            Matcher pathMatcher = pathPattern.matcher(jsonContent);

            List<String> paths = new ArrayList<>();
            while (pathMatcher.find()) {
                String path = pathMatcher.group(1);
                if (!paths.contains(path)) {
                    paths.add(path);
                }
            }

            // suppressed detail log

            for (String path : paths) {
                // 找路徑 key 的起始位置
                int pathKeyStart = jsonContent.indexOf("\"" + path + "\"");
                if (pathKeyStart == -1) continue;

                // ✅ 關鍵修正：大括號計數時忽略 JSON 字串內部的括號
                int braceCount = 0;
                int blockStart = -1;
                int blockEnd = -1;
                boolean inString = false;
                boolean escaped = false;

                for (int i = pathKeyStart; i < jsonContent.length(); i++) {
                    char c = jsonContent.charAt(i);

                    if (escaped) {
                        escaped = false;
                        continue;
                    }
                    if (c == '\\' && inString) {
                        escaped = true;
                        continue;
                    }
                    if (c == '"') {
                        inString = !inString;
                        continue;
                    }
                    // 字串內部的括號一律跳過，不計入 JSON 結構
                    if (inString) continue;

                    if (c == '{') {
                        if (blockStart == -1) blockStart = i;
                        braceCount++;
                    } else if (c == '}') {
                        braceCount--;
                        if (braceCount == 0 && blockStart != -1) {
                            blockEnd = i + 1;
                            break;
                        }
                    }
                }

                if (blockStart == -1 || blockEnd == -1) {
                    System.out.println("   ⚠️  無法提取路徑區塊: " + path);
                    continue;
                }

                String pathBlock = jsonContent.substring(blockStart, blockEnd);

                // 提取 HTTP 方法，並為每個方法分別取其 operationId/summary
                Pattern methodPattern = Pattern.compile(
                        "\"(get|post|put|delete|patch|head|options)\"\\s*:\\s*\\{",
                        Pattern.CASE_INSENSITIVE
                );
                Matcher methodMatcher = methodPattern.matcher(pathBlock);

                while (methodMatcher.find()) {
                    String method = methodMatcher.group(1);
                    int methodObjStart = methodMatcher.end() - 1; // 指向 {

                    // ✅ 修正：為每個方法各自提取其 JSON 區塊，取正確的 operationId/summary
                    String methodBlock = extractJsonBlock(pathBlock, methodObjStart);
                    String operationId = methodBlock != null
                            ? extractJsonValue(methodBlock, "operationId")
                            : null;
                    String summary = methodBlock != null
                            ? extractJsonValue(methodBlock, "summary")
                            : null;

                    ApiOperation op = new ApiOperation(method, path, operationId, summary);
                    operations.add(op);

                    System.out.println(String.format(
                            "   ✓ %s %s (operationId: %s)",
                            method.toUpperCase(),
                            path,
                            operationId != null ? operationId : "N/A"
                    ));
                }
            }

            // suppressed detail log

        } catch (Exception e) {
            System.err.println("   ❌ OpenAPI 3.0 解析錯誤: " + e.getMessage());
            e.printStackTrace();
        }

        return operations;
    }

    /**
     * ✅ 新增：從指定位置提取一個完整的 JSON 物件區塊（含字串感知）
     */
    private String extractJsonBlock(String content, int startBrace) {
        int braceCount = 0;
        boolean inString = false;
        boolean escaped = false;

        for (int i = startBrace; i < content.length(); i++) {
            char c = content.charAt(i);

            if (escaped) { escaped = false; continue; }
            if (c == '\\' && inString) { escaped = true; continue; }
            if (c == '"') { inString = !inString; continue; }
            if (inString) continue;

            if (c == '{') braceCount++;
            else if (c == '}') {
                braceCount--;
                if (braceCount == 0) {
                    return content.substring(startBrace, i + 1);
                }
            }
        }
        return null;
    }

    private List<ApiOperation> extractFromSwaggerYaml(String yamlContent) {
        List<ApiOperation> operations = new ArrayList<>();
        try {
            Pattern pathsPattern = Pattern.compile("paths:\\s*\\n(.*?)(?=\\n\\w+:|$)", Pattern.DOTALL);
            Matcher pathsMatcher = pathsPattern.matcher(yamlContent);
            if (pathsMatcher.find()) {
                String pathsContent = pathsMatcher.group(1);
                Pattern pathPattern = Pattern.compile("^\\s+(/[^:\\n]+):\\s*\\n((?:^\\s{4,}.*\\n?)*)", Pattern.MULTILINE);
                Matcher pathMatcher = pathPattern.matcher(pathsContent);
                while (pathMatcher.find()) {
                    String path = pathMatcher.group(1);
                    String pathContent = pathMatcher.group(2);
                    Pattern methodPattern = Pattern.compile("^\\s+(get|post|put|delete|patch|head|options):\\s*\\n((?:^\\s{6,}.*\\n?)*)",
                            Pattern.CASE_INSENSITIVE | Pattern.MULTILINE);
                    Matcher methodMatcher = methodPattern.matcher(pathContent);
                    while (methodMatcher.find()) {
                        String method = methodMatcher.group(1);
                        String methodContent = methodMatcher.group(2);
                        String operationId = extractYamlValue(methodContent, "operationId");
                        String summary = extractYamlValue(methodContent, "summary");
                        operations.add(new ApiOperation(method, path, operationId, summary));
                    }
                }
            }
        } catch (Exception e) {
            operations.addAll(extractFromGeneric(yamlContent));
        }
        return operations;
    }

    /**
     * ✅ 修正：ODG DOT 格式解析，並新增 JSON 格式 fallback
     */
    private List<ApiOperation> extractFromOdg(String odgContent) {
        List<ApiOperation> operations = new ArrayList<>();
        if (odgContent == null || odgContent.trim().isEmpty()) return operations;
        try {
            // 嘗試 DOT 格式
            Pattern labelPattern = Pattern.compile("\\d+\\s*\\[\\s*label=\"([^\"]+)\"\\s*\\]\\s*;?");
            Matcher labelMatcher = labelPattern.matcher(odgContent);
            while (labelMatcher.find()) {
                String label = labelMatcher.group(1);
                ApiOperation op = parseOperationFromLabel(label);
                if (op != null) operations.add(op);
            }

            // ✅ 若 DOT 格式無結果，嘗試 JSON ODG 格式
            if (operations.isEmpty()) {
                System.out.println("   ⚠️  DOT 格式無結果，嘗試 JSON ODG 格式...");
                operations.addAll(extractFromOdgJson(odgContent));
            }
        } catch (Exception e) {
            System.err.println("   ODG 解析錯誤: " + e.getMessage());
            operations.addAll(extractFromGeneric(odgContent));
        }
        return operations;
    }

    private List<ApiOperation> extractFromGeneric(String content) {
        List<ApiOperation> operations = new ArrayList<>();
        Pattern[] patterns = {
                Pattern.compile("(GET|POST|PUT|DELETE|PATCH|HEAD|OPTIONS)\\s+([/\\w{}:.\\-_~%]+)", Pattern.CASE_INSENSITIVE),
                Pattern.compile("\"(GET|POST|PUT|DELETE|PATCH|HEAD|OPTIONS)\\s+([/\\w{}:.\\-_~%]+)\"", Pattern.CASE_INSENSITIVE),
        };
        for (Pattern pattern : patterns) {
            Matcher matcher = pattern.matcher(content);
            while (matcher.find()) {
                String method = matcher.group(1);
                String path = matcher.group(2);
                if (!path.startsWith("/")) path = "/" + path;
                ApiOperation op = new ApiOperation(method, path, null, null);
                if (!operations.contains(op)) operations.add(op);
            }
        }
        return operations;
    }

    private String extractJsonValue(String content, String key) {
        Pattern pattern = Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]+)\"");
        Matcher matcher = pattern.matcher(content);
        return matcher.find() ? matcher.group(1) : null;
    }

    private String extractYamlValue(String content, String key) {
        Pattern pattern = Pattern.compile("^\\s*" + key + ":\\s*(.+)$", Pattern.MULTILINE);
        Matcher matcher = pattern.matcher(content);
        return matcher.find() ? matcher.group(1).trim() : null;
    }

    private ApiOperation parseOperationFromLabel(String label) {
        if (label == null || label.trim().isEmpty()) return null;
        Pattern pattern = Pattern.compile("(GET|POST|PUT|DELETE|PATCH|HEAD|OPTIONS)\\s+([/\\w{}:.\\-_~%]+)", Pattern.CASE_INSENSITIVE);
        Matcher matcher = pattern.matcher(label.trim());
        if (matcher.find()) {
            String method = matcher.group(1);
            String path = matcher.group(2);
            if (!path.startsWith("/")) path = "/" + path;
            return new ApiOperation(method, path, null, null);
        }
        return null;
    }

    /**
     * ✨ 從 Karate 內容中提取已實現的操作（用於覆蓋率計算）
     */
    public List<ApiOperation> extractImplementedOperations(String karateContent) {
        List<ApiOperation> implementedOps = new ArrayList<>();
        if (karateContent == null || karateContent.trim().isEmpty()) {
            return implementedOps;
        }

        try {
            Pattern pathMethodPattern = Pattern.compile(
                    "Given\\s+path\\s+['\"]([^'\"]+)['\"].*?When\\s+method\\s+(GET|POST|PUT|DELETE|PATCH)",
                    Pattern.CASE_INSENSITIVE | Pattern.DOTALL
            );
            Matcher pathMethodMatcher = pathMethodPattern.matcher(karateContent);

            while (pathMethodMatcher.find()) {
                String path = pathMethodMatcher.group(1);
                String method = pathMethodMatcher.group(2);
                implementedOps.add(new ApiOperation(method, path, null, null));
            }

        } catch (Exception e) {
            System.err.println(" 提取已實現操作時發生錯誤: " + e.getMessage());
        }

        return new ArrayList<>(new LinkedHashSet<>(implementedOps));
    }
}