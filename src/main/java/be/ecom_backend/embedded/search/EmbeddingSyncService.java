package be.ecom_backend.embedded.search;

import org.springframework.stereotype.Service;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.ai.embedding.EmbeddingModel;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;

@Service
@RequiredArgsConstructor
@Slf4j
public class EmbeddingSyncService {

    private static final String SEARCH_TEXT =
            "concat_ws('. ', name, 'Category: ' || category, description)";
    private static final String PENDING =
            "(embedding IS NULL OR updated_at > embedded_at)";
    private static final String SELECT_ROWS =
            "SELECT id, updated_at, " + SEARCH_TEXT + " AS text FROM products ";

    private final JdbcTemplate jdbc;
    private final EmbeddingModel model;

    private record Row(long id, String text, Timestamp updatedAt) {}
    private static final RowMapper<Row> MAPPER = (rs, i) ->
            new Row(rs.getLong("id"), rs.getString("text"), rs.getTimestamp("updated_at"));

    public void embedProduct(long id) {
        embed(jdbc.query(SELECT_ROWS + "WHERE id = ? AND " + PENDING, MAPPER, id));
    }

    public long embedNextBatch(long lastId, int size) {
        List<Row> rows = jdbc.query(
                SELECT_ROWS + "WHERE id > ? AND " + PENDING + " ORDER BY id LIMIT ?", MAPPER, lastId, size);
        if (rows.isEmpty()) return -1;
        try {
            embed(rows);
        } catch (Exception e) {
            log.warn("Embedding batch ending at id {} failed: {}", rows.get(rows.size() - 1).id(), e.getMessage());
        }
        return rows.get(rows.size() - 1).id();
    }

    private void embed(List<Row> rows) {
        if (rows.isEmpty()) return;
        List<float[]> vectors = model.embed(rows.stream().map(Row::text).toList());
        List<Object[]> params = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            Row r = rows.get(i);
            params.add(new Object[]{ Vectors.toPg(vectors.get(i)), r.updatedAt(), r.id(), r.updatedAt() });
        }
        jdbc.batchUpdate("""
            UPDATE products SET embedding = CAST(? AS vector), embedded_at = ?
            WHERE id = ? AND updated_at = ?""", params);
    }
}