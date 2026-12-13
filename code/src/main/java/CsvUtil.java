import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class CsvUtil {
    private CsvUtil() {}

    static List<List<String>> read(Path path) throws IOException {
        String input = Files.readString(path, StandardCharsets.UTF_8);
        if (!input.isEmpty() && input.charAt(0) == '\uFEFF') input = input.substring(1);
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (quoted) {
                if (c == '"' && i + 1 < input.length() && input.charAt(i + 1) == '"') {
                    field.append('"');
                    i++;
                } else if (c == '"') {
                    quoted = false;
                } else {
                    field.append(c);
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == ',') {
                row.add(field.toString());
                field.setLength(0);
            } else if (c == '\n') {
                row.add(stripCr(field.toString()));
                field.setLength(0);
                if (!(row.size() == 1 && row.get(0).isEmpty())) rows.add(row);
                row = new ArrayList<>();
            } else {
                field.append(c);
            }
        }
        if (quoted) throw new IOException("Unclosed quoted CSV field in " + path);
        if (field.length() > 0 || !row.isEmpty()) {
            row.add(stripCr(field.toString()));
            rows.add(row);
        }
        return rows;
    }

    static List<Map<String, String>> readObjects(Path path) throws IOException {
        List<List<String>> rows = read(path);
        if (rows.isEmpty()) return List.of();
        List<String> headers = rows.get(0);
        List<Map<String, String>> result = new ArrayList<>();
        for (int r = 1; r < rows.size(); r++) {
            List<String> values = rows.get(r);
            if (values.size() != headers.size()) throw new IOException("CSV row " + (r + 1) + " has " + values.size() + " fields, expected " + headers.size());
            java.util.LinkedHashMap<String, String> object = new java.util.LinkedHashMap<>();
            for (int c = 0; c < headers.size(); c++) object.put(headers.get(c), values.get(c));
            result.add(object);
        }
        return result;
    }

    static String writeField(String value) {
        if (value == null) value = "";
        if (value.indexOf(',') >= 0 || value.indexOf('"') >= 0 || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            return '"' + value.replace("\"", "\"\"") + '"';
        }
        return value;
    }

    private static String stripCr(String value) {
        return value.endsWith("\r") ? value.substring(0, value.length() - 1) : value;
    }
}
