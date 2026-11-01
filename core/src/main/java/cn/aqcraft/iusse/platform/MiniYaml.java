package cn.aqcraft.iusse.platform;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 只支持本插件配置用到的 YAML 子集：缩进映射、块列表（含列表元素为映射）、
 * 行内列表 [a, b]、单/双引号标量、注释。
 */
public final class MiniYaml {

    private static final Charset UTF_8 = Charset.forName("UTF-8");

    private final List<Line> lines = new ArrayList<Line>();
    private int pos;

    private MiniYaml() {
    }

    public static Map<String, Object> parse(InputStream in) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, UTF_8));
        StringBuilder all = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            all.append(line).append('\n');
        }
        return parse(all.toString());
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> parse(String text) {
        MiniYaml yaml = new MiniYaml();
        if (text.startsWith("\uFEFF")) {
            text = text.substring(1);
        }
        int number = 0;
        for (String raw : text.split("\r?\n", -1)) {
            number++;
            String stripped = stripComment(raw);
            if (stripped.trim().isEmpty() || stripped.trim().equals("---")) {
                continue;
            }
            int indent = 0;
            while (indent < stripped.length() && stripped.charAt(indent) == ' ') {
                indent++;
            }
            yaml.lines.add(new Line(indent, stripped.trim(), number));
        }
        if (yaml.lines.isEmpty()) {
            return new LinkedHashMap<String, Object>();
        }
        Object root = yaml.parseBlock(yaml.lines.get(0).indent);
        return root instanceof Map ? (Map<String, Object>) root : new LinkedHashMap<String, Object>();
    }

    private Object parseBlock(int indent) {
        Line first = lines.get(pos);
        if (first.text.startsWith("- ") || first.text.equals("-")) {
            return parseList(indent);
        }
        return parseMap(indent);
    }

    private Map<String, Object> parseMap(int indent) {
        Map<String, Object> map = new LinkedHashMap<String, Object>();
        while (pos < lines.size()) {
            Line line = lines.get(pos);
            if (line.indent < indent || (line.indent == indent && line.text.startsWith("-"))) {
                break;
            }
            if (line.indent > indent) {
                throw error(line, "缩进不正确");
            }
            pos++;
            putEntry(map, line.text, line, indent);
        }
        return map;
    }

    private void putEntry(Map<String, Object> map, String text, Line line, int indent) {
        int colon = findColon(text);
        if (colon < 0) {
            throw error(line, "缺少冒号");
        }
        String key = unquote(text.substring(0, colon).trim());
        String rest = text.substring(colon + 1).trim();
        if (!rest.isEmpty()) {
            map.put(key, scalarOrFlow(rest));
            return;
        }
        if (pos < lines.size()) {
            Line next = lines.get(pos);
            boolean listSameIndent = next.indent == indent && next.text.startsWith("-");
            if (next.indent > indent || listSameIndent) {
                map.put(key, parseBlock(next.indent));
                return;
            }
        }
        map.put(key, null);
    }

    private List<Object> parseList(int indent) {
        List<Object> list = new ArrayList<Object>();
        while (pos < lines.size()) {
            Line line = lines.get(pos);
            if (line.indent != indent || !(line.text.startsWith("- ") || line.text.equals("-"))) {
                break;
            }
            pos++;
            String item = line.text.length() > 1 ? line.text.substring(2).trim() : "";
            if (item.isEmpty()) {
                if (pos < lines.size() && lines.get(pos).indent > indent) {
                    list.add(parseBlock(lines.get(pos).indent));
                } else {
                    list.add(null);
                }
                continue;
            }
            if (findColon(item) > 0 && !item.startsWith("[") && !item.startsWith("\"") && !item.startsWith("'")) {
                // 列表元素是映射：「- key: value」后续同级键缩进 = indent + 2
                int childIndent = indent + 2;
                Map<String, Object> map = new LinkedHashMap<String, Object>();
                putEntry(map, item, line, childIndent);
                if (pos < lines.size() && lines.get(pos).indent > indent) {
                    childIndent = lines.get(pos).indent;
                    map.putAll(parseMap(childIndent));
                }
                list.add(map);
                continue;
            }
            list.add(scalarOrFlow(item));
        }
        return list;
    }

    private static Object scalarOrFlow(String text) {
        if (text.startsWith("[") && text.endsWith("]")) {
            List<Object> list = new ArrayList<Object>();
            String inner = text.substring(1, text.length() - 1).trim();
            if (inner.isEmpty()) {
                return list;
            }
            for (String part : splitFlow(inner)) {
                list.add(scalar(part.trim()));
            }
            return list;
        }
        if (text.equals("{}")) {
            return new LinkedHashMap<String, Object>();
        }
        return scalar(text);
    }

    private static List<String> splitFlow(String text) {
        List<String> parts = new ArrayList<String>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quote != 0) {
                current.append(c);
                if (c == quote) {
                    quote = 0;
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
                current.append(c);
            } else if (c == ',') {
                parts.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        parts.add(current.toString());
        return parts;
    }

    private static Object scalar(String text) {
        if (text.startsWith("\"") || text.startsWith("'")) {
            return unquote(text);
        }
        if (text.equals("~") || text.equalsIgnoreCase("null")) {
            return null;
        }
        if (text.equalsIgnoreCase("true") || text.equalsIgnoreCase("yes") || text.equalsIgnoreCase("on")) {
            return Boolean.TRUE;
        }
        if (text.equalsIgnoreCase("false") || text.equalsIgnoreCase("no") || text.equalsIgnoreCase("off")) {
            return Boolean.FALSE;
        }
        if (text.matches("[-+]?\\d+")) {
            try {
                long value = Long.parseLong(text);
                if (value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE) {
                    return Integer.valueOf((int) value);
                }
                return Long.valueOf(value);
            } catch (NumberFormatException ignored) {
                return text;
            }
        }
        if (text.matches("[-+]?(\\d+\\.\\d*|\\.\\d+)([eE][-+]?\\d+)?")) {
            return Double.valueOf(text);
        }
        return text;
    }

    private static String unquote(String text) {
        if (text.length() >= 2 && text.startsWith("'") && text.endsWith("'")) {
            return text.substring(1, text.length() - 1).replace("''", "'");
        }
        if (text.length() >= 2 && text.startsWith("\"") && text.endsWith("\"")) {
            String inner = text.substring(1, text.length() - 1);
            StringBuilder out = new StringBuilder(inner.length());
            for (int i = 0; i < inner.length(); i++) {
                char c = inner.charAt(i);
                if (c == '\\' && i + 1 < inner.length()) {
                    char n = inner.charAt(++i);
                    switch (n) {
                        case 'n': out.append('\n'); break;
                        case 't': out.append('\t'); break;
                        case 'r': out.append('\r'); break;
                        case '"': out.append('"'); break;
                        case '\\': out.append('\\'); break;
                        case '/': out.append('/'); break;
                        case 'u':
                            if (i + 4 < inner.length()) {
                                out.append((char) Integer.parseInt(inner.substring(i + 1, i + 5), 16));
                                i += 4;
                                break;
                            }
                            out.append("\\u");
                            break;
                        default: out.append('\\').append(n);
                    }
                } else {
                    out.append(c);
                }
            }
            return out.toString();
        }
        return text;
    }

    /** 找出键值分隔冒号（跳过引号内与 URL 里的 "://"）。 */
    private static int findColon(String text) {
        char quote = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                }
                continue;
            }
            if ((c == '"' || c == '\'') && i == 0) {
                quote = c;
                continue;
            }
            if (c == '[' || c == '{') {
                return -1;
            }
            if (c == ':' && (i + 1 == text.length() || text.charAt(i + 1) == ' ')) {
                return i;
            }
        }
        return -1;
    }

    private static String stripComment(String line) {
        char quote = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quote != 0) {
                if (c == '\\' && quote == '"') {
                    i++;
                } else if (c == quote) {
                    quote = 0;
                }
            } else if (c == '"' || c == '\'') {
                if (i == 0 || " :-[,".indexOf(line.charAt(i - 1)) >= 0) {
                    quote = c;
                }
            } else if (c == '#' && (i == 0 || line.charAt(i - 1) == ' ')) {
                return line.substring(0, i);
            }
        }
        return line;
    }

    private static IllegalArgumentException error(Line line, String message) {
        return new IllegalArgumentException("YAML 第 " + line.number + " 行" + message + "：" + line.text);
    }

    private static final class Line {
        final int indent;
        final String text;
        final int number;

        Line(int indent, String text, int number) {
            this.indent = indent;
            this.text = text;
            this.number = number;
        }
    }
}
