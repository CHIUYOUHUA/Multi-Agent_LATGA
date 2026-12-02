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

        // 同一個檔案裡重複才是問題；Swagger 和 ODG 列出同一批操作是正常的
        int duplicatedInsideFile = 0;
        for (FileData fileData : fileDataList) {
            int before = allOperations.size();
            String fileName = fileData.getFileName().toLowerCase();
            String content = fileData.getContent();
            System.out.println(" 處理文件: " + fileName);

            try {
                if (fileName.endsWith(".json") || fileName.contains("swagger")) {
                    // ✅ 修正：先嘗試 ODG JSON 格式，再嘗試 Swagger
                    if (isOdgJson(content) && !content.contains("\"paths\"")) {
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
                    List<ApiOperation> yamlOps = extractFromSwagger(content);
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
            List<ApiOperation> fileOps = allOperations.subList(before, allOperations.size());
            duplicatedInsideFile += fileOps.size() - new LinkedHashSet<>(fileOps).size();
        }

        Set<ApiOperation> uniqueOps = new LinkedHashSet<>(allOperations);
        ApiAnalysisResult result = new ApiAnalysisResult(new ArrayList<>(uniqueOps), sourceType);
        warnings.forEach(result::addWarning);

        int acrossFiles = allOperations.size() - uniqueOps.size() - duplicatedInsideFile;
        if (duplicatedInsideFile > 0) {
            String dedupeMsg = String.format("同一個檔案裡有 %d 個重複的操作，已自動去重", duplicatedInsideFile);
            result.addWarning(dedupeMsg);
            System.out.println(" " + dedupeMsg);
        }
        if (acrossFiles > 0)
            System.out.println(" " + acrossFiles + " 個操作在不同檔案都有列出（例如 Swagger 和 ODG），合併成一個");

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

    /** Swagger / OpenAPI（JSON 或 YAML）交給 SwaggerSpec；解析不了才用通用比對。 */
    private List<ApiOperation> extractFromSwagger(String content) {
        List<ApiOperation> operations = new ArrayList<>();
        SwaggerSpec spec = SwaggerSpec.parse(content);
        if (!spec.isValid()) {
            System.err.println("     Swagger 解析失敗: " + spec.parseError());
            return extractFromGeneric(content);
        }
        for (SwaggerSpec.Endpoint ep : spec.endpoints()) {
            operations.add(new ApiOperation(ep.method, ep.path, ep.operationId, ep.summary));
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