package com.untold.backend.example.eval;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import com.untold.backend.question.LlmAnswer;

/**
 * 평가 실행기
 *
 * 입력 엑셀 (첫 시트, 첫 줄 = 헤더):
 *   id | scenario_id | question | label | type
 *   - scenario_id 열이 없으면 모든 질문이 같은 사건("")으로 처리됨
 *   - label 은 "예", "아니오", "관련없음", "부분적", "재질문" (LLM 답변 원문으로 적어도 됨)
 *
 * 결과: results/result_{방식이름}_{날짜시간}.xlsx
 *   - 결과 시트: 질문별 답변, O/X
 *   - 요약 시트: type별 / 정답 라벨별 정확도
 *   - 혼동표 시트: 정답 라벨(행) vs 실제 답(열) 개수 → 어떤 답을 어떤 답으로 헷갈리는지
 */
public class EvalRunner {

    static final String[] RESULT_HEADER = {"id", "question", "type", "label",
            "answer_raw", "answer", "correct", "matched_keywords"};

    private final QuestionJudge judge;
    private final Scenario scenario;

    public EvalRunner(QuestionJudge judge, Scenario scenario) {
        this.judge = judge;
        this.scenario = scenario;
    }

    // ---------------- 답변 정규화: 5가지 답을 짧은 라벨로 ----------------
    static String normalize(String text) {
        if (text == null) return "";
        String s = text.replaceAll("\\s", "");
        // 주의: "예/아니오로 답할 수 있는..."은 "예"로 시작하므로 재질문을 가장 먼저 검사
        if (s.contains("다시물어")) return "재질문";
        if (s.contains("관련없")) return "관련없음";
        if (s.contains("부분적")) return "부분적";
        if (s.startsWith("아니")) return "아니오";
        if (s.startsWith("예") || s.startsWith("네")) return "예";
        return text.trim(); // 알 수 없는 답 → 그대로 (오답 처리)
    }

    // ---------------- 실행 + 저장 ----------------
    public Path run(Path input) throws IOException {
    	List<Map<String, String>> cases = input.toString().toLowerCase().endsWith(".csv")
    	        ? readCsv(input) : readXlsx(input);
    	List<String[]> out = new ArrayList<>();
    	int i = 0;
        for (Map<String, String> c : cases) {
            String raw;
            String keywords = "";
            try {
                LlmAnswer ans = judge.judge(scenario, c.get("question"));
                raw = ans.getAnswer();
                keywords = String.join(", ", ans.getMatchedKeywords());
            } catch (Exception e) {
                raw = "ERROR: " + e.getMessage();
            }
            String label = normalize(c.get("label"));
            String answer = normalize(raw);
            boolean ok = answer.equals(label);
            out.add(new String[]{c.get("id"), c.get("question"), c.get("type"), label,
                    raw, answer, ok ? "O" : "X", keywords});
            System.out.printf("[%s %d/%d] id=%s 정답=%s 답=%s %s%n",
                    judge.name(), ++i, cases.size(), c.get("id"), label, answer, ok ? "O" : "X");
        }

        Files.createDirectories(Path.of("results"));
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
        Path outFile = Path.of("results", "result_" + judge.name() + "_" + stamp + ".xlsx");
        writeResultXlsx(outFile, out);

        System.out.println("\n저장됨: " + outFile);
        printSummary(toMaps(out));
        return outFile;
    }

    // ---------------- 요약 ----------------
    /** groupKey 열 기준으로 [맞음, 전체] 집계. "(전체)" 포함 */
    static Map<String, int[]> summarize(List<Map<String, String>> rows, String groupKey) {
        Map<String, int[]> m = new TreeMap<>();
        for (Map<String, String> r : rows) {
            boolean ok = "O".equals(r.get("correct"));
            for (String key : new String[]{"(전체)", r.get(groupKey)}) {
                int[] t = m.computeIfAbsent(key, k -> new int[2]);
                t[1]++;
                if (ok) t[0]++;
            }
        }
        return m;
    }

    static void printSummary(List<Map<String, String>> rows) {
        for (String key : new String[]{"type", "label"}) {
            System.out.println("[" + key + "별 정확도]");
            summarize(rows, key).forEach((k, t) ->
                    System.out.printf("  %s: %d/%d (%.1f%%)%n", k, t[0], t[1], pct(t[0], t[1])));
        }
    }

    // ---------------- 두 결과 비교 (LLM vs LLM+NLI, 수정 전 vs 후 등) ----------------
    public static void compare(Path before, Path after) throws IOException {
        Map<String, Map<String, String>> a = byId(readXlsx(before));
        Map<String, Map<String, String>> b = byId(readXlsx(after));

        System.out.println("=== A: " + before.getFileName() + " ===");
        printSummary(new ArrayList<>(a.values()));
        System.out.println("=== B: " + after.getFileName() + " ===");
        printSummary(new ArrayList<>(b.values()));

        List<String> fixed = new ArrayList<>(), broken = new ArrayList<>();
        for (String id : b.keySet()) {
            if (!a.containsKey(id)) continue;
            boolean was = "O".equals(a.get(id).get("correct"));
            boolean now = "O".equals(b.get(id).get("correct"));
            Map<String, String> r = b.get(id);
            String line = String.format("  id=%s | %s | 정답=%s | A=%s → B=%s",
                    id, r.get("question"), r.get("label"), a.get(id).get("answer"), r.get("answer"));
            if (!was && now) fixed.add(line);
            if (was && !now) broken.add(line);
        }
        System.out.println("\n✅ A는 틀리고 B는 맞힌 문제 (" + fixed.size() + "개)");
        fixed.forEach(System.out::println);
        System.out.println("\n❌ A는 맞히고 B는 틀린 문제 (" + broken.size() + "개)");
        broken.forEach(System.out::println);
    }

    static Map<String, Map<String, String>> byId(List<Map<String, String>> rows) {
        Map<String, Map<String, String>> m = new LinkedHashMap<>();
        for (Map<String, String> r : rows) m.put(r.get("id"), r);
        return m;
    }

    static List<Map<String, String>> toMaps(List<String[]> rows) {
        List<Map<String, String>> list = new ArrayList<>();
        for (String[] r : rows) {
            Map<String, String> m = new HashMap<>();
            for (int j = 0; j < RESULT_HEADER.length; j++) m.put(RESULT_HEADER[j], r[j]);
            list.add(m);
        }
        return list;
    }

    static double pct(int a, int b) { return b == 0 ? 0 : a * 100.0 / b; }

    // ---------------- 엑셀 읽기 (첫 시트, 첫 줄 = 헤더) ----------------
    static List<Map<String, String>> readXlsx(Path path) throws IOException {
        List<Map<String, String>> result = new ArrayList<>();
        try (InputStream in = Files.newInputStream(path); Workbook wb = new XSSFWorkbook(in)) {
            Sheet sheet = wb.getSheetAt(0);
            DataFormatter fmt = new DataFormatter();

            Row headerRow = sheet.getRow(sheet.getFirstRowNum());
            List<String> header = new ArrayList<>();
            for (int j = 0; j < headerRow.getLastCellNum(); j++)
                header.add(fmt.formatCellValue(headerRow.getCell(j)).trim());

            for (int i = sheet.getFirstRowNum() + 1; i <= sheet.getLastRowNum(); i++) {
                Row row = sheet.getRow(i);
                if (row == null) continue;
                Map<String, String> m = new LinkedHashMap<>();
                boolean empty = true;
                for (int j = 0; j < header.size(); j++) {
                    String v = fmt.formatCellValue(row.getCell(j)).trim();
                    if (!v.isEmpty()) empty = false;
                    m.put(header.get(j), v);
                }
                if (!empty) result.add(m);
            }
        }
        return result;
    }

 // ---------------- CSV 읽기 (UTF-8 / 엑셀 기본 CSV(MS949) 둘 다 지원) ----------------
    static List<Map<String, String>> readCsv(Path path) throws IOException {
        String text = readText(path);
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        List<List<String>> rows = parseCsv(text);
        List<Map<String, String>> result = new ArrayList<>();
        if (rows.isEmpty()) return result;
        List<String> header = rows.get(0);
        for (int i = 1; i < rows.size(); i++) {
            List<String> r = rows.get(i);
            Map<String, String> m = new LinkedHashMap<>();
            boolean empty = true;
            for (int j = 0; j < header.size(); j++) {
                String v = j < r.size() ? r.get(j).trim() : "";
                if (!v.isEmpty()) empty = false;
                m.put(header.get(j).trim(), v);
            }
            if (!empty) result.add(m);
        }
        return result;
    }

    static String readText(Path path) throws IOException {
        byte[] bytes = Files.readAllBytes(path);
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            return new String(bytes, Charset.forName("MS949"));
        }
    }

    static List<List<String>> parseCsv(String s) {
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder f = new StringBuilder();
        boolean q = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (q) {
                if (c == '"') {
                    if (i + 1 < s.length() && s.charAt(i + 1) == '"') { f.append('"'); i++; }
                    else q = false;
                } else f.append(c);
            } else if (c == '"') q = true;
            else if (c == ',') { row.add(f.toString()); f.setLength(0); }
            else if (c == '\n') { row.add(f.toString()); f.setLength(0); rows.add(row); row = new ArrayList<>(); }
            else if (c != '\r') f.append(c);
        }
        if (f.length() > 0 || !row.isEmpty()) { row.add(f.toString()); rows.add(row); }
        return rows;
    }
    
    // ---------------- 결과 엑셀 쓰기 ----------------
    static void writeResultXlsx(Path path, List<String[]> rows) throws IOException {
        try (Workbook wb = new XSSFWorkbook()) {
            CellStyle head = fillStyle(wb, IndexedColors.GREY_25_PERCENT);
            Font bold = wb.createFont();
            bold.setBold(true);
            head.setFont(bold);
            CellStyle okStyle = fillStyle(wb, IndexedColors.LIGHT_GREEN);
            CellStyle ngStyle = fillStyle(wb, IndexedColors.ROSE);
            int correctCol = Arrays.asList(RESULT_HEADER).indexOf("correct");

            // 시트 1: 결과
            Sheet sheet = wb.createSheet("결과");
            writeRow(sheet, 0, RESULT_HEADER, head);
            for (int i = 0; i < rows.size(); i++) {
                String[] r = rows.get(i);
                writeRow(sheet, i + 1, r, null);
                sheet.getRow(i + 1).getCell(correctCol)
                        .setCellStyle("O".equals(r[correctCol]) ? okStyle : ngStyle);
            }
            int[] widths = {6, 45, 10, 10, 30, 10, 8, 30};
            for (int j = 0; j < widths.length; j++) sheet.setColumnWidth(j, widths[j] * 256);
            sheet.createFreezePane(0, 1);
            sheet.setAutoFilter(new CellRangeAddress(0, rows.size(), 0, RESULT_HEADER.length - 1));

            // 시트 2: 요약
            List<Map<String, String>> maps = toMaps(rows);
            Sheet sum = wb.createSheet("요약");
            int rowIdx = 0;
            for (String key : new String[]{"type", "label"}) {
                writeRow(sum, rowIdx++, new String[]{key, "맞음", "전체", "정확도(%)"}, head);
                for (Map.Entry<String, int[]> e : summarize(maps, key).entrySet()) {
                    int[] t = e.getValue();
                    Row row = sum.createRow(rowIdx++);
                    row.createCell(0).setCellValue(e.getKey());
                    row.createCell(1).setCellValue(t[0]);
                    row.createCell(2).setCellValue(t[1]);
                    row.createCell(3).setCellValue(Math.round(pct(t[0], t[1]) * 10) / 10.0);
                }
                rowIdx++; // 빈 줄
            }
            for (int j = 0; j < 4; j++) sum.setColumnWidth(j, 12 * 256);

            // 시트 3: 혼동표 (행 = 정답, 열 = 실제 답)
            Map<String, Map<String, Integer>> matrix = new TreeMap<>();
            Set<String> answers = new TreeSet<>();
            for (Map<String, String> r : maps) {
                matrix.computeIfAbsent(r.get("label"), k -> new TreeMap<>())
                        .merge(r.get("answer"), 1, Integer::sum);
                answers.add(r.get("answer"));
            }
            Sheet cm = wb.createSheet("혼동표");
            List<String> cols = new ArrayList<>(answers);
            String[] cmHeader = new String[cols.size() + 1];
            cmHeader[0] = "정답 \\ 실제답";
            for (int j = 0; j < cols.size(); j++) cmHeader[j + 1] = cols.get(j);
            writeRow(cm, 0, cmHeader, head);
            int r = 1;
            for (Map.Entry<String, Map<String, Integer>> e : matrix.entrySet()) {
                Row row = cm.createRow(r++);
                row.createCell(0).setCellValue(e.getKey());
                for (int j = 0; j < cols.size(); j++)
                    row.createCell(j + 1).setCellValue(e.getValue().getOrDefault(cols.get(j), 0));
            }
            for (int j = 0; j <= cols.size(); j++) cm.setColumnWidth(j, 14 * 256);

            try (OutputStream os = Files.newOutputStream(path)) {
                wb.write(os);
            }
        }
    }

    static void writeRow(Sheet sheet, int idx, String[] values, CellStyle style) {
        Row row = sheet.createRow(idx);
        for (int j = 0; j < values.length; j++) {
            Cell cell = row.createCell(j);
            cell.setCellValue(values[j] == null ? "" : values[j]);
            if (style != null) cell.setCellStyle(style);
        }
    }

    static CellStyle fillStyle(Workbook wb, IndexedColors color) {
        CellStyle s = wb.createCellStyle();
        s.setFillForegroundColor(color.getIndex());
        s.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        return s;
    }
}
