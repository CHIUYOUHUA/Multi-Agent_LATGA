package Karate;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 工具要能測任何 API：程式和 prompt 不能出現實驗用 API 的領域詞，否則結果會偏向那些 API。
 * 測試資料（src/test）不在檢查範圍。
 */
class GeneralizationTest {

    private static final Pattern DOMAIN_WORDS = Pattern.compile(
            "(?i)breed|retriever|bulldog|hound|akita|dog\\.ceo|dogceo|doggie|petstore|holiday|\\bnager\\b"
                    + "|countrycode|countryinfo|\\bcountry\\b|\\byear\\b|品種|寵物|假日|國家|國碼|年份");

    @Test
    void programAndPromptsHaveNoDomainWordsFromTestApis() throws IOException {
        List<String> found = new ArrayList<>();
        scan(Paths.get("src/main/java"), ".java", found);
        scan(Paths.get("prompts"), ".txt", found);
        scan(Paths.get("prompts"), ".md", found);
        scan(Paths.get("fewshot"), "", found);
        assertEquals(List.of(), found);
    }

    private static void scan(Path dir, String extension, List<String> found) throws IOException {
        try (Stream<Path> files = Files.walk(dir)) {
            for (Path f : (Iterable<Path>) files.filter(x -> x.toString().endsWith(extension))::iterator) {
                if (!Files.isRegularFile(f)) continue;
                int n = 0;
                for (String line : Files.readAllLines(f)) {
                    n++;
                    if (DOMAIN_WORDS.matcher(line).find())
                        found.add(f + ":" + n + " " + line.trim().substring(0, Math.min(line.trim().length(), 80)));
                }
            }
        }
    }
}
