package be.ecom_backend.embedded.search;
import java.util.List;
import be.ecom_backend.dto.response.ProductResponse;
import be.ecom_backend.dto.response.SearchResponseDto;
import org.springframework.ai.embedding.EmbeddingModel;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Types;


@Service
@RequiredArgsConstructor
public class ProductSearchService {
    private final NamedParameterJdbcTemplate jdbc;
    private final EmbeddingModel model;
    private final QueryParser parser;

    // Cosine distance cutoff for semantic matches (0 = identical, 2 = opposite).
    @Value("${search.semantic.max-distance:0.6}")
    private double maxDistance;

    private static final String FILTERS = """
        AND count_in_stock > 0
        AND (CAST(:minPrice AS double precision) IS NULL OR price >= CAST(:minPrice AS double precision))
        AND (CAST(:maxPrice AS double precision) IS NULL OR price <= CAST(:maxPrice AS double precision))
        """;

    private static final String HYBRID_SQL = """
    WITH semantic_candidates AS MATERIALIZED (
      SELECT id, embedding <=> CAST(:vec AS vector) AS dist
      FROM products
      WHERE embedding IS NOT NULL %1$s
      ORDER BY dist
      LIMIT 50
    ),
    semantic AS (
      SELECT id, dist, ROW_NUMBER() OVER (ORDER BY dist) AS rnk
      FROM semantic_candidates
      WHERE dist < :maxDistance
    ),
    keyword AS (
      SELECT id, ROW_NUMBER() OVER (ORDER BY ts_rank_cd(search_tsv, q) DESC) AS rnk
      FROM products, websearch_to_tsquery('english', :text) q
      WHERE search_tsv @@ q %1$s
      ORDER BY ts_rank_cd(search_tsv, q) DESC
      LIMIT 50
    )
    SELECT p.id, p.name, p.slug, p.image, p.price, p.rating,
           p.num_reviews, p.count_in_stock, p.category, p.description
    FROM semantic s
    FULL OUTER JOIN keyword k ON k.id = s.id
    JOIN products p ON p.id = COALESCE(s.id, k.id)
    ORDER BY COALESCE(1.0 / (60 + s.rnk), 0) + COALESCE(1.0 / (60 + k.rnk), 0) DESC
    LIMIT 20
    """.formatted(FILTERS);

    private static final String FILTER_ONLY_SQL = """
        SELECT id, name, slug, image, price, rating,
               num_reviews, count_in_stock, category, description
        FROM products
        WHERE TRUE %s
        ORDER BY rating DESC, num_reviews DESC
        LIMIT 20
        """.formatted(FILTERS);

    private static final RowMapper<ProductResponse> HIT = (rs, i) -> {
        ProductResponse r = new ProductResponse();
        r.setId(rs.getLong("id"));
        r.setName(rs.getString("name"));
        r.setSlug(rs.getString("slug"));
        r.setImage(rs.getString("image"));
        r.setPrice(rs.getDouble("price"));
        r.setRating(rs.getDouble("rating"));
        r.setNumReviews(rs.getInt("num_reviews"));
        r.setCountInStock(rs.getInt("count_in_stock"));
        r.setCategory(rs.getString("category"));
        r.setDescription(rs.getString("description"));
        return r;
    };

    public SearchResponseDto<ProductResponse> search(String raw) {
        List<ProductResponse> products = findProducts(raw);
        // Results are capped at LIMIT 20 in SQL, so everything fits on a single page.
        SearchResponseDto<ProductResponse> response = new SearchResponseDto<>();
        response.setProducts(products);
        response.setPage(1);
        response.setPages(products.isEmpty() ? 0 : 1);
        response.setCountProducts(products.size());
        return response;
    }

    private List<ProductResponse> findProducts(String raw) {
        ParsedQuery pq = parser.parse(raw);
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("minPrice", pq.minPrice(), Types.DOUBLE)
                .addValue("maxPrice", pq.maxPrice(), Types.DOUBLE);

        if (pq.text().isBlank()) {
            return jdbc.query(FILTER_ONLY_SQL, params, HIT);
        }
        params.addValue("vec", Vectors.toPg(model.embed(pq.text())))
                .addValue("text", pq.text())
                .addValue("maxDistance", maxDistance, Types.DOUBLE);
        return jdbc.query(HYBRID_SQL, params, HIT);
    }
}
