package com.yangbin.yangbinaiagent.rag;

import com.yangbin.yangbinaiagent.rag.MultimodalDocumentParser.ParsedBlock;
import com.yangbin.yangbinaiagent.rag.MultimodalDocumentParser.ParsedDocument;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.*;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.springframework.web.multipart.MultipartFile;

import javax.xml.stream.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.ZipInputStream;

/** Local-only readers. No formula evaluator, filesystem extraction, URL resolution or HTML rendering. */
public final class OfficeAndRepoIngestParser {
    static final int MAX_BYTES = MultimodalDocumentParser.MAX_INPUT_BYTES;
    static final int MAX_TEXT = 60_000;
    private static final int MAX_INFLATED = 16 * 1024 * 1024;
    private static final int MAX_CELLS = 10_000;
    private static final int MAX_COLUMNS = 128;
    private static final String OFFICE = "application/vnd.openxmlformats-officedocument.";
    private static final Set<String> CODE = Set.of("java", "kt", "kts", "py", "js", "mjs", "cjs", "jsx", "ts", "tsx",
            "vue", "css", "go", "rs", "c", "h", "cpp", "hpp", "cs", "rb", "php", "sh", "sql", "json", "xml", "yaml", "yml", "toml");
    private static final Pattern HTML_TAG = Pattern.compile("(?is)^(?:\\s|<!--.*?-->)*+<(?:!doctype\\s+html|[a-z][a-z0-9-]*)(?:\\s|/?>)");
    private static final Pattern HEADING = Pattern.compile("(?i)(?:heading|标题)\\s*([1-9])");
    private final List<ParsedBlock> blocks = new ArrayList<>();
    private final TreeMap<Integer,String> headings = new TreeMap<>();
    private int remaining = MAX_TEXT;
    private int cells;

    private OfficeAndRepoIngestParser() {}

    static String extension(String name) {
        if (name == null || !name.contains(".")) return "";
        return name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    }

    static boolean supports(String name) { return Set.of("docx", "xlsx", "html", "htm").contains(extension(name)); }

    static String media(String type) {
        return Objects.toString(type, "").split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
    }

    static boolean safeName(String name, boolean relative) {
        if (name == null || name.length() > 120 || name.contains("\\") || name.contains(":")
                || (!relative && name.contains("/")) || name.chars().anyMatch(Character::isISOControl)) return false;
        for (String part : name.toLowerCase(Locale.ROOT).split("/", -1)) {
            if (part.isBlank() || !part.equals(part.strip()) || part.endsWith(".") || part.startsWith(".env")
                    || part.equals(".git") || part.endsWith(".key") || part.endsWith(".pem")) return false;
        }
        return true;
    }

    private static boolean starts(byte[] bytes, int... prefix) {
        if (bytes.length < prefix.length) return false;
        for (int i=0; i<prefix.length; i++) if ((bytes[i] & 255) != prefix[i]) return false;
        return true;
    }

    static boolean matchesBinary(String name, String mime, byte[] data) {
        return switch (extension(name)) {
            case "pdf" -> mime.equals("application/pdf") && starts(data, '%','P','D','F','-');
            case "png" -> mime.equals("image/png") && starts(data, 137,80,78,71,13,10,26,10);
            case "jpg", "jpeg" -> mime.equals("image/jpeg") && starts(data, 255,216,255);
            default -> false;
        };
    }

    private static final class Rejected extends IllegalArgumentException {
        Rejected(String message) { super(message); }
    }
    private static Rejected invalid() { return new Rejected("文件格式、MIME 或内容无效"); }
    private static Rejected oversized() { return new Rejected("文档解压或解析内容超出安全预算"); }

    static byte[] read(MultipartFile file) throws IOException {
        if (file.getSize() <= 0 || file.getSize() > MAX_BYTES) throw new IllegalArgumentException("请选择不超过 5 MB 的非空文件");
        try (var stream = file.getInputStream()) {
            byte[] data = stream.readNBytes((int)file.getSize() + 1);
            if (data.length != file.getSize()) throw invalid();
            return data;
        }
    }

    private static String utf8(byte[] data) {
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString();
            if (text.startsWith("\ufeff")) text = text.substring(1);
            if (text.chars().anyMatch(c -> Character.isISOControl(c) && c!='\r' && c!='\n' && c!='\t')
                    || text.startsWith("%PDF-") || text.startsWith("GIF87a") || text.startsWith("GIF89a")) throw invalid();
            return text;
        } catch (CharacterCodingException badEncoding) { throw invalid(); }
    }

    static String plain(String ext, String mime, byte[] data) {
        boolean allowedMime = mime.isEmpty() || mime.equals("application/octet-stream") || mime.equals("text/plain")
                || (ext.equals("md") && Set.of("text/markdown", "text/x-markdown").contains(mime));
        if (!allowedMime) throw invalid();
        String result = utf8(data);
        String prefix = result.stripLeading();
        if (prefix.isEmpty() || prefix.regionMatches(true,0,"<!doctype html",0,14)
                || prefix.regionMatches(true,0,"<html",0,5)) throw invalid();
        return result;
    }

    record Source(String name, String text, String format) {}
    static Optional<Source> source(MultipartFile file) throws IOException {
        String name = file.getOriginalFilename();
        if (!safeName(name, true)) return Optional.empty(); // never open excluded files
        String ext = extension(name), mime = media(file.getContentType());
        boolean code = CODE.contains(ext);
        if (!code && !Set.of("md", "txt").contains(ext)) return Optional.empty();
        if (code && !((mime.startsWith("text/") && !mime.equals("text/html")) || Set.of("application/json", "application/xml",
                "application/javascript", "application/typescript", "application/x-sh", "application/octet-stream", "application/yaml").contains(mime))) return Optional.empty();
        byte[] data = read(file);
        try {
            String text = code ? utf8(data) : plain(ext, mime, data);
            return text.isBlank() ? Optional.empty() : Optional.of(new Source(name, text, code ? "code" : ext));
        } catch (IllegalArgumentException binary) { return Optional.empty(); }
    }

    public static ParsedDocument parse(String name, String type, byte[] data) {
        if (!safeName(name, false) || data == null || data.length == 0 || data.length > MAX_BYTES) throw invalid();
        var reader = new OfficeAndRepoIngestParser();
        String ext = extension(name), mime = media(type);
        int pages = 1;
        try {
            switch (ext) {
                case "docx" -> {
                    if (!mime.equals(OFFICE + "wordprocessingml.document")) throw invalid();
                    checkPackage(data, "word/document.xml");
                    try (var word = new XWPFDocument(new ByteArrayInputStream(data))) { reader.word(word); }
                }
                case "xlsx" -> {
                    if (!mime.equals(OFFICE + "spreadsheetml.sheet")) throw invalid();
                    checkPackage(data, "xl/workbook.xml");
                    try (var book = new XSSFWorkbook(new ByteArrayInputStream(data))) { pages = reader.excel(book); }
                }
                case "html", "htm" -> {
                    if (!mime.equals("text/html")) throw invalid();
                    reader.html(utf8(data));
                    ext = "html";
                }
                default -> throw invalid();
            }
        } catch (Rejected e) { throw e; }
        catch (Exception malformed) { throw invalid(); }
        if (reader.blocks.isEmpty()) throw new IllegalArgumentException("没有可索引文本");
        return new ParsedDocument(ext, pages, reader.blocks, Map.of());
    }

    // Inspect actual inflated bytes, not untrusted size fields. Bound XML complexity before POI builds its object graph.
    private static void checkPackage(byte[] bytes, String main) throws Exception {
        if (!starts(bytes, 'P','K',3,4) || bytes.length < 22) throw invalid();
        int end = bytes.length - 22;
        while (end >= 0 && end >= bytes.length - 65557 && !(bytes[end]=='P' && bytes[end+1]=='K' && bytes[end+2]==5
                && bytes[end+3]==6 && end+22+(bytes[end+20]&255)+256*(bytes[end+21]&255)==bytes.length)) end--;
        if (end < 0 || end < bytes.length - 65557) throw invalid();
        var directory = ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        int offset = directory.getInt(end+16);
        if (offset < 0 || offset > end-4 || directory.getInt(offset) != 0x02014b50
                || directory.getInt(end+12) != end-offset || directory.getInt(end+4) != 0) throw invalid();
        var names = new HashSet<String>();
        var factory = XMLInputFactory.newDefaultFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        int total = 0, nodes = 0, cellCount = 0;
        try (var zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                String path = entry.getName();
                if (!names.add(path) || names.size() > 512 || path.contains("..") || path.contains("\\") || path.startsWith("/")
                        || path.toLowerCase(Locale.ROOT).endsWith("vbaproject.bin")) throw invalid();
                byte[] part = zip.readNBytes(MAX_INFLATED - total + 1);
                total += part.length;
                if (total > MAX_INFLATED) throw oversized();
                if (!(path.endsWith(".xml") || path.endsWith(".rels"))) continue;
                var xml = factory.createXMLStreamReader(new ByteArrayInputStream(part));
                int depth = 0;
                try {
                    while (xml.hasNext()) {
                        switch (xml.next()) {
                            case XMLStreamConstants.DTD -> throw invalid();
                            case XMLStreamConstants.START_ELEMENT -> {
                                if (++depth > 128 || ++nodes > 300_000) throw oversized();
                                String tag = xml.getLocalName();
                                if ((tag.equals("tc") || tag.equals("c")) && ++cellCount > (main.startsWith("word/") ? MAX_CELLS : 100_000)) throw oversized();
                            }
                            case XMLStreamConstants.END_ELEMENT -> depth--;
                        }
                    }
                } finally { xml.close(); }
            }
        }
        if (!names.contains(main) || !names.contains("[Content_Types].xml") || !names.contains("_rels/.rels")
                || names.size() != (bytes[end+10]&255)+256*(bytes[end+11]&255)) throw invalid();
    }

    private void add(String modality, String value) {
        if (value.isBlank()) return;
        String heading = String.join(" / ", headings.values());
        if (blocks.size() >= 1000 || (remaining -= value.length()+heading.length()+4) < 0) throw oversized();
        blocks.add(new ParsedBlock("local-" + (blocks.size()+1), modality, 1, heading, "", value, ""));
    }

    private void paragraph(int level, String value) {
        if (value.isBlank()) return;
        if (level > 0) {
            headings.tailMap(level).clear();
            headings.put(level, value);
        }
        add("text", value);
    }

    private void word(XWPFDocument doc) {
        for (var item : doc.getBodyElements()) {
            if (item instanceof XWPFParagraph p) {
                String style = Objects.toString(p.getStyle(), "");
                var definition = doc.getStyles() == null ? null : doc.getStyles().getStyle(style);
                var match = HEADING.matcher(definition == null || definition.getName() == null ? style : definition.getName());
                paragraph(match.matches() ? Integer.parseInt(match.group(1)) : 0, p.getText());
            } else if (item instanceof XWPFTable table) wordTable(table);
        }
    }

    private void wordTable(XWPFTable table) {
        List<List<String>> rows = new ArrayList<>();
        List<XWPFTable> nested = new ArrayList<>();
        for (var row : table.getRows()) {
            var values = new ArrayList<String>();
            for (var cell : row.getTableCells()) {
                var props = cell.getCTTc().getTcPr();
                int span = props != null && props.isSetGridSpan() ? props.getGridSpan().getVal().intValueExact() : 1;
                if (span < 1 || span > MAX_CELLS - cells) throw oversized();
                cells += span;
                values.add(cell.getParagraphs().stream().map(XWPFParagraph::getText)
                        .collect(java.util.stream.Collectors.joining("\n")));
                for (int col=1; col<span; col++) values.add("");
                nested.addAll(cell.getTables());
            }
            rows.add(values);
        }
        table(rows);
        nested.forEach(this::wordTable);
    }

    private static String markdownRow(List<String> values, int width) {
        var out = new StringBuilder("|");
        for (int c=0; c<width; c++) {
            String value = c < values.size() ? values.get(c) : "";
            value = value.strip().replace("\\", "\\\\").replace("|", "\\|").replace("｜", "\\｜")
                    .replace("<", "&lt;").replace(">", "&gt;").replaceAll("\\R", "<br>");
            out.append(' ').append(value).append(" |");
            if (out.length() > MAX_TEXT) break; // callers reject or truncate the entire row
        }
        return out.toString();
    }

    private void table(List<List<String>> rows) {
        int width = rows.stream().mapToInt(List::size).max().orElse(0);
        if (width == 0 || rows.stream().flatMap(Collection::stream).allMatch(String::isBlank)) return;
        if ((long)width * rows.size() > MAX_CELLS) throw oversized();
        var text = new StringBuilder();
        for (var row : rows) {
            if (text.isEmpty()) text.append(markdownRow(row, width)).append("\n|").append(" --- |".repeat(width));
            else text.append('\n').append(markdownRow(row, width));
            if (text.length() > remaining) throw oversized();
        }
        add("table", text.toString());
    }

    private static boolean present(Cell cell) {
        return switch (cell.getCellType()) {
            case BLANK, _NONE -> false;
            case STRING -> !cell.getStringCellValue().isBlank();
            default -> true;
        };
    }

    private static String formatted(Cell cell, DataFormatter formatter) {
        if (cell == null) return "";
        // Cached results may be stale or forged. Do not expose formulas or dereference links.
        if (cell.getCellType() == CellType.FORMULA) return "[formula omitted]";
        String value = formatter.formatCellValue(cell);
        if (cell.getCellType() == CellType.STRING && !value.isBlank() && "=+-@".indexOf(value.stripLeading().charAt(0)) >= 0)
            return "'" + value;
        return value;
    }

    private int excel(XSSFWorkbook book) {
        if (book.getNumberOfSheets() > 100) throw oversized();
        var formatter = new DataFormatter(Locale.US);
        var tables = new LinkedHashMap<Sheet,List<Row>>();
        for (Sheet sheet : book) {
            List<Row> rows = new ArrayList<>();
            for (Row row : sheet) {
                for (Cell cell : row) if (present(cell)) { rows.add(row); break; }
            }
            if (!rows.isEmpty()) tables.put(sheet, rows);
        }
        for (var entry : tables.entrySet()) {
            var sheet = entry.getKey();
            var rows = entry.getValue();
            int left = Integer.MAX_VALUE, right = -1;
            for (Row row : rows) for (Cell cell : row) if (present(cell)) {
                left = Math.min(left, cell.getColumnIndex());
                right = Math.max(right, cell.getColumnIndex());
            }
            // Reserve space for later sheets; never split a row, silently shift sparse cells or drop the header.
            int budget = remaining / (tables.size() - blocks.size()) - sheet.getSheetName().length() - 4;
            int width = Math.min(MAX_COLUMNS, right-left+1);
            int start = rows.getFirst().getRowNum()+1, end = start;
            boolean truncated = width < right-left+1;
            var text = new StringBuilder();
            for (int i=0; i<rows.size(); i++) {
                if (i >= 1000 || (i+1)*width > MAX_CELLS) { truncated = true; break; }
                var row = rows.get(i);
                var values = new ArrayList<String>(width);
                for (int c=0; c<width; c++) values.add(formatted(row.getCell(left+c), formatter));
                String line = markdownRow(values, width);
                if (i==0) line += "\n|" + " --- |".repeat(width);
                else line = "\n" + line;
                if (text.length()+line.length() > budget) {
                    if (i==0) throw oversized();
                    truncated = true;
                    break;
                }
                text.append(line);
                end = row.getRowNum()+1;
            }
            remaining -= text.length()+sheet.getSheetName().length()+4;
            int page = book.getSheetIndex(sheet)+1;
            blocks.add(new ParsedBlock("sheet-"+page, "table", page, sheet.getSheetName(), "", text.toString(), "",
                    sheet.getSheetName(), start, end, truncated));
        }
        return book.getNumberOfSheets();
    }

    private static final Pattern HIDDEN_STYLE = Pattern.compile("(?:^|;)(?:display:none|visibility:(?:hidden|collapse)|opacity:0(?:\\.0+)?|content-visibility:hidden)(?:!important)?(?:;|$)");
    private static final Pattern CSS_RULE = Pattern.compile("(?:^|(?<=[{}]))([^{}]++)\\{([^{}]*+)\\}");
    private static final Pattern SIMPLE_SELECTOR = Pattern.compile("[.#]?[a-zA-Z_][a-zA-Z0-9_-]*");

    private static boolean hiddenStyle(String value) {
        if (value.length() > 65_536) throw oversized();
        String style = value.toLowerCase(Locale.ROOT).replaceAll("(?s)/\\*.*?\\*/|\\s+", "");
        return HIDDEN_STYLE.matcher(style).find();
    }

    // Honor simple local hiding rules without executing arbitrary CSS selectors or fetching stylesheets.
    private static Set<String> hiddenSelectors(Element document) {
        Set<String> selectors = new HashSet<>(Set.of(".hidden", ".d-none"));
        for (var style : document.select("style")) {
            String css = style.data();
            if (css.length() > 65_536) throw oversized();
            var rules = CSS_RULE.matcher(css);
            while (rules.find()) if (hiddenStyle(rules.group(2))) {
                for (String raw : rules.group(1).split(",")) {
                    String selector = raw.strip();
                    if (SIMPLE_SELECTOR.matcher(selector).matches()) selectors.add(selector);
                }
            }
        }
        return selectors;
    }

    private static boolean hidden(Element e, Set<String> selectors) {
        return e.hasAttr("hidden") || e.attr("aria-hidden").strip().equalsIgnoreCase("true")
                || hiddenStyle(e.attr("style")) || selectors.contains(e.normalName()) || selectors.contains("#" + e.id())
                || e.classNames().stream().anyMatch(name -> selectors.contains("." + name));
    }

    private void html(String source) {
        if (!HTML_TAG.matcher(source.stripLeading()).find()) throw invalid();
        if (source.chars().filter(ch -> ch == '<').limit(50_001).count() > 50_000) throw oversized();
        // Parse a String, never a URL. Only text nodes survive; no attribute (including on* and href) is rendered.
        var doc = Jsoup.parse(source);
        var selectors = hiddenSelectors(doc);
        var body = doc.body();
        body.select("script,style,iframe,frame,object,embed,template,noscript,svg,math,form,link,meta,base").remove();
        if (hidden(body, selectors) || hidden(body.parent(), selectors)) throw invalid();
        for (var e : body.getAllElements()) {
            if (hidden(e, selectors)) e.remove();
            else if (e.normalName().equals("td") || e.normalName().equals("th")) {
                String cols = e.attr("colspan"), rows = e.attr("rowspan");
                e.clearAttributes();
                e.attr("colspan", cols).attr("rowspan", rows);
            } else e.clearAttributes();
        }
        var pending = new StringBuilder();
        walk(body, pending, 0);
        flush(pending);
    }

    private void flush(StringBuilder pending) {
        paragraph(0, pending.toString().strip());
        pending.setLength(0);
    }

    private void walk(Node node, StringBuilder pending, int depth) {
        if (depth > 128) throw oversized();
        if (node instanceof TextNode text) {
            pending.append(text.text());
        } else if (node instanceof Element e) {
            String tag = e.normalName();
            if (e.isBlock() || tag.equals("br")) flush(pending);
            if (tag.equals("table")) {
                htmlTable(e, depth);
            } else if (tag.matches("h[1-6]")) {
                paragraph(tag.charAt(1)-'0', e.text());
            } else {
                for (Node child : e.childNodes()) walk(child, pending, depth+1);
            }
            if (e.isBlock()) flush(pending);
        }
    }

    private static int span(String attribute) {
        if (attribute.isBlank()) return 1;
        int size = Integer.parseInt(attribute.strip());
        if (size < 1 || size > MAX_CELLS) throw oversized();
        return size;
    }

    private void htmlTable(Element table, int depth) {
        if (depth > 128) throw oversized();
        var nested = table.select("table").stream().filter(t -> t != table && t.parent().closest("table") == table).toList();
        nested.forEach(Element::remove);
        var rows = new ArrayList<List<String>>();
        // Keep a slot for each spanned column. Propagate a row label only where the source actually spans rows.
        record Span(int until, String value) {}
        var spans = new TreeMap<Integer,Span>();
        for (var tr : table.select("tr")) {
            int row = rows.size();
            spans.values().removeIf(s -> s.until() <= row);
            List<String> values = new ArrayList<>();
            for (var cell : tr.children()) {
                if (!cell.is("th, td")) continue;
                while (spans.containsKey(values.size())) values.add(spans.get(values.size()).value());
                int width = span(cell.attr("colspan")), height = span(cell.attr("rowspan"));
                if (width > MAX_CELLS - cells - values.size()) throw oversized();
                for (int i=0; i<width; i++) {
                    if (spans.containsKey(values.size())) throw invalid();
                    String value = i==0 ? cell.text() : "";
                    if (height > 1) spans.put(values.size(), new Span(row+height, value));
                    values.add(value);
                }
            }
            while (!spans.isEmpty() && values.size() <= spans.lastKey()) {
                var active = spans.get(values.size());
                values.add(active == null ? "" : active.value());
            }
            cells += values.size();
            if (cells > MAX_CELLS) throw oversized();
            if (!values.isEmpty()) rows.add(values);
        }
        table(rows);
        for (var child : nested) htmlTable(child, depth+1);
    }
}
