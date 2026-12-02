package Prompts;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 所有 prompt 都放在 prompts/ 資料夾，程式只用名字取用（Agent 的在 prompts/agentprompt/）。
 *
 * 檔案格式（說明在 prompts/README.md）：
 *   一個檔案可以分成多段，每段開頭一行 &lt;&lt;&lt;段落名&gt;&gt;&gt;；沒有段落行就是整份一段。
 *   {{名稱}} 由程式代入。每段最後一個換行不算內容（讓檔案好編輯）。
 *   以 %% 開頭的行是給人看的註解，讀檔後整行拿掉，不會送給 LLM。
 *
 * 每次呼叫都重新讀檔：改 prompt 不用重新編譯或重開程式。
 */
public final class PromptLibrary {

    private PromptLibrary() {}

    private static final String BASE_DIR = System.getProperty("latga.prompts.dir", "prompts");
    private static final Pattern SECTION_LINE = Pattern.compile("(?m)^<<<([\\w.\\-]+)>>>\\n");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{([A-Za-z_][A-Za-z0-9_]*)}}");
    private static final Pattern COMMENT_LINE = Pattern.compile("(?m)^%%.*(?:\\n|\\z)");
    private static final String WHOLE_FILE = "";

    /** 沒有分段的 prompt 檔。 */
    public static String get(String file) {
        return get(file, WHOLE_FILE);
    }

    /** 取一段（這段沒有 {{名稱}}）。 */
    public static String get(String file, String section) {
        return render(file, section);
    }

    /** @param nameValues 名稱、值交錯：render("a", "part01", "name", value) */
    public static String render(String file, String section, Object... nameValues) {
        Map<String, Object> values = new LinkedHashMap<>();
        for (int i = 0; i + 1 < nameValues.length; i += 2) values.put(String.valueOf(nameValues[i]), nameValues[i + 1]);

        String template = read(file, section);
        Matcher m = PLACEHOLDER.matcher(template);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String name = m.group(1);
            if (!values.containsKey(name)) {
                throw new IllegalStateException("prompts/" + file + ".txt 的 " + describe(section)
                        + " 用到 {{" + name + "}}，但程式只提供 " + values.keySet());
            }
            m.appendReplacement(out, Matcher.quoteReplacement(String.valueOf(values.get(name))));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static String read(String file, String section) {
        Path path = Paths.get(BASE_DIR, file + ".txt");
        String text;
        try {
            text = Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("找不到 prompt 檔案 " + path.toAbsolutePath(), e);
        }
        Map<String, String> sections = parse(stripComments(text));
        String content = sections.get(section);
        if (content == null) {
            throw new IllegalStateException("prompts/" + file + ".txt 沒有 " + describe(section)
                    + "，現有段落：" + sections.keySet());
        }
        return content;
    }

    /**
     * 統一換行、去掉 BOM，再拿掉 %% 開頭的註解行（連同換行）。
     * 不經過 render 的整份 prompt 檔（Structural_prompt 等）讀檔後也要先呼叫這個。
     */
    public static String stripComments(String text) {
        text = text.replace("\r\n", "\n");
        if (text.startsWith("﻿")) text = text.substring(1);
        return COMMENT_LINE.matcher(text).replaceAll("");
    }

    private static Map<String, String> parse(String text) {
        Map<String, String> sections = new LinkedHashMap<>();
        Matcher m = SECTION_LINE.matcher(text);
        if (!m.find()) {
            sections.put(WHOLE_FILE, dropLastNewline(text));
            return sections;
        }
        String name = m.group(1);
        int start = m.end();
        while (m.find()) {
            sections.put(name, dropLastNewline(text.substring(start, m.start())));
            name = m.group(1);
            start = m.end();
        }
        sections.put(name, dropLastNewline(text.substring(start)));
        return sections;
    }

    private static String dropLastNewline(String s) {
        return s.endsWith("\n") ? s.substring(0, s.length() - 1) : s;
    }

    private static String describe(String section) {
        return section.isEmpty() ? "內容" : "段落 <<<" + section + ">>>";
    }
}
