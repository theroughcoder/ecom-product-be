package be.ecom_backend.embedded.search;

import org.springframework.stereotype.Component;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class QueryParser {
    private static final Pattern MAX = Pattern.compile(
            "(?:under|below|less than|up ?to)\\s*(?:₹|rs\\.?|inr)?\\s*(\\d[\\d,]*)", Pattern.CASE_INSENSITIVE);
    private static final Pattern MIN = Pattern.compile(
            "(?:above|over|more than)\\s*(?:₹|rs\\.?|inr)?\\s*(\\d[\\d,]*)", Pattern.CASE_INSENSITIVE);

    public ParsedQuery parse(String raw) {
        String q = raw.trim();
        Double max = find(MAX, q); q = MAX.matcher(q).replaceAll(" ");
        Double min = find(MIN, q); q = MIN.matcher(q).replaceAll(" ");
        return new ParsedQuery(q.replaceAll("\\s+", " ").trim(), min, max);
    }

    private static Double find(Pattern p, String q) {
        Matcher m = p.matcher(q);
        return m.find() ? Double.valueOf(m.group(1).replace(",", "")) : null;
    }
}