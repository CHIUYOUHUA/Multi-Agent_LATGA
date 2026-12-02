package Prompts;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class PromptLibraryTest {

    @Test
    void readsSectionsAndFillsPlaceholders() {
        assertEquals("(無)", PromptLibrary.get("shared/fragments", "none"));
        assertEquals("\n...(截略)", PromptLibrary.get("shared/fragments", "truncated"));
        assertTrue(PromptLibrary.render("swagger/completeness_hint", "issue", "location", "GET /a", "description", "d")
                .startsWith("   [HIGH] GET /a — d\n"));
    }

    @Test
    void missingValueOrSectionFailsLoudly() {
        assertThrows(IllegalStateException.class, () -> PromptLibrary.render("swagger/completeness_hint", "issue"));
        assertThrows(IllegalStateException.class, () -> PromptLibrary.get("shared/fragments", "noSuchSection"));
        assertThrows(IllegalStateException.class, () -> PromptLibrary.get("noSuchFile"));
    }

    /** %% 開頭的行是給人看的註解：整行（連換行）拿掉，其他內容和換行一個字都不變。 */
    @Test
    void commentLinesAreRemovedAndNothingElseChanges() {
        assertEquals("a\n  %% 不在行首的不是註解\nb\n", PromptLibrary.stripComments("%% 說明\na\n  %% 不在行首的不是註解\n%% {{x}}\nb\n%% 最後一行"));
        assertEquals("a\nb\n", PromptLibrary.stripComments("a\r\n%% 註解\r\nb\r\n"));
        assertEquals("x", PromptLibrary.stripComments("﻿%% 註解\nx"));
        assertEquals("", PromptLibrary.stripComments("%% 只有註解"));
    }

    /** 每個 prompt 檔開頭都有註解，每段上面都有一行說明；拿掉註解後不會留下 %% 行。 */
    @Test
    void everyPromptFileHasNotesThatAreNotSent() throws IOException {
        Pattern section = Pattern.compile("(?m)^<<<[\\w.\\-]+>>>$");
        List<String> problems = new ArrayList<>();
        int files = 0;
        try (Stream<Path> all = Files.walk(Paths.get("prompts"))) {
            for (Path f : (Iterable<Path>) all.filter(x -> x.toString().endsWith(".txt"))::iterator) {
                files++;
                String raw = Files.readString(f);
                if (!raw.startsWith("%%")) problems.add(f + " 開頭沒有註解");
                List<String> lines = raw.lines().toList();
                for (int i = 0; i < lines.size(); i++)
                    if (section.matcher(lines.get(i)).matches() && (i == 0 || !lines.get(i - 1).startsWith("%% ▼")))
                        problems.add(f + " " + lines.get(i) + " 上面沒有說明");
                if (PromptLibrary.stripComments(raw).lines().anyMatch(l -> l.startsWith("%%")))
                    problems.add(f + " 拿掉註解後還有 %% 行");
            }
        }
        assertTrue(files > 40, "只找到 " + files + " 個檔案");
        assertEquals(List.of(), problems);
    }

    /** 程式碼裡寫的每個檔案和段落都要真的存在，否則要等到跑到那一行才會發現。 */
    @Test
    void everyPromptReferencedInCodeExists() throws IOException {
        Pattern call = Pattern.compile("PromptLibrary\\.(?:render|get)\\(\"([^\"]+)\"(?:,\\s*\"([^\"]+)\")?");
        List<String> missing = new ArrayList<>();
        int found = 0;
        try (Stream<Path> files = Files.walk(Paths.get("src/main/java"))) {
            for (Path f : (Iterable<Path>) files.filter(x -> x.toString().endsWith(".java"))::iterator) {
                if (f.endsWith("PromptLibrary.java")) continue;
                Matcher m = call.matcher(Files.readString(f));
                while (m.find()) {
                    found++;
                    Path prompt = Paths.get("prompts", m.group(1) + ".txt");
                    if (!Files.exists(prompt)) missing.add(m.group(1));
                    else if (m.group(2) != null && !Files.readString(prompt).contains("<<<" + m.group(2) + ">>>"))
                        missing.add(m.group(1) + " / " + m.group(2));
                }
            }
        }
        assertTrue(found > 100, "只找到 " + found + " 個呼叫");
        assertEquals(List.of(), missing);
    }
}
