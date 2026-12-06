package be.ecom_backend.service;

import be.ecom_backend.dto.request.SearchRequestDto;
import be.ecom_backend.dto.response.ProductResponse;
import be.ecom_backend.dto.response.SearchResponseDto;
import be.ecom_backend.embedded.search.ParsedQuery;
import be.ecom_backend.embedded.search.ProductHit;
import be.ecom_backend.embedded.search.QueryParser;
import be.ecom_backend.embedded.search.Vectors;
import be.ecom_backend.model.Product;

import be.ecom_backend.repository.ProductRepository;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Types;
import java.util.List;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class SearchService {

    private final ProductRepository productRepository;

    private final NamedParameterJdbcTemplate jdbc;
    private final EmbeddingModel model;
    private final QueryParser parser;

    // Cosine distance cutoff for semantic matches (0 = identical, 2 = opposite).
    @Value("${search.semantic.max-distance:0.6}")
    private double maxDistance;

    private static final int MAX_PAGE_SIZE = 50;

    private static final String FILTERS = """
        AND count_in_stock > 0
        AND (CAST(:minPrice AS double precision) IS NULL OR price >= CAST(:minPrice AS double precision))
        AND (CAST(:maxPrice AS double precision) IS NULL OR price <= CAST(:maxPrice AS double precision))
        AND (CAST(:category AS text) IS NULL OR LOWER(category) = LOWER(CAST(:category AS text)))
        AND (CAST(:minRating AS double precision) IS NULL OR rating >= CAST(:minRating AS double precision))
        """;

    // Reciprocal-rank-fusion score of the semantic and keyword rankings.
    private static final String RELEVANCE =
            "COALESCE(1.0 / (60 + s.rnk), 0) + COALESCE(1.0 / (60 + k.rnk), 0) DESC";

    // %2$s = ORDER BY clause, chosen from a fixed whitelist in orderBy() (never user text).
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
           p.num_reviews, p.count_in_stock, p.category, p.description,
           COUNT(*) OVER () AS total
    FROM semantic s
    FULL OUTER JOIN keyword k ON k.id = s.id
    JOIN products p ON p.id = COALESCE(s.id, k.id)
    ORDER BY %2$s
    LIMIT :size OFFSET :offset
    """;

    private static final String FILTER_ONLY_SQL = """
        SELECT p.id, p.name, p.slug, p.image, p.price, p.rating,
               p.num_reviews, p.count_in_stock, p.category, p.description,
               COUNT(*) OVER () AS total
        FROM products p
        WHERE TRUE %1$s
        ORDER BY %2$s
        LIMIT :size OFFSET :offset
        """;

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

    /**
     * Embedded (semantic + keyword) search with storefront filters.
     * Price limits typed in q ("under 1000") are combined with the price filter, keeping the tighter bound.
     */
    public SearchResponseDto<ProductResponse> search(String raw, SearchRequestDto f) {
        String q = (raw == null || raw.isBlank() || raw.trim().equalsIgnoreCase("all")) ? "" : raw;
        ParsedQuery pq = parser.parse(q);

        Double[] range = parseOptionalPriceRange(f.getPrice());
        Double minPrice = tighter(pq.minPrice(), range[0], true);
        Double maxPrice = tighter(pq.maxPrice(), range[1], false);

        int page = Math.max(1, f.getPage());
        int size = Math.min(Math.max(1, f.getSize()), MAX_PAGE_SIZE);

        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("minPrice", minPrice, Types.DOUBLE)
                .addValue("maxPrice", maxPrice, Types.DOUBLE)
                .addValue("category", isAll(f.getCategory()) ? null : f.getCategory().trim(), Types.VARCHAR)
                .addValue("minRating", parseOptionalRating(f.getRating()), Types.DOUBLE)
                .addValue("size", size)
                .addValue("offset", (page - 1) * size);

        boolean hasText = !pq.text().isBlank();
        String sql;
        if (hasText) {
            params.addValue("vec", Vectors.toPg(model.embed(pq.text())))
                    .addValue("text", pq.text())
                    .addValue("maxDistance", maxDistance, Types.DOUBLE);
            sql = HYBRID_SQL.formatted(FILTERS, orderBy(f.getOrder(), true));
        } else {
            sql = FILTER_ONLY_SQL.formatted(FILTERS, orderBy(f.getOrder(), false));
        }

        long[] total = {0};
        List<ProductResponse> products = jdbc.query(sql, params, (rs, i) -> {
            total[0] = rs.getLong("total");
            return HIT.mapRow(rs, i);
        });

        SearchResponseDto<ProductResponse> response = new SearchResponseDto<>();
        response.setProducts(products);
        response.setPage(page);
        response.setPages((int) Math.ceil((double) total[0] / size));
        response.setCountProducts(total[0]);
        return response;
    }

    // Whitelisted ORDER BY clauses; user input only selects one of these.
    private static String orderBy(String order, boolean hasText) {
        String key = order == null ? "featured" : order.toLowerCase();
        return switch (key) {
            case "lowest"   -> "p.price ASC, p.id DESC";
            case "highest"  -> "p.price DESC, p.id DESC";
            case "toprated" -> "p.rating DESC, p.num_reviews DESC, p.id DESC";
            case "newest"   -> "p.id DESC";
            // featured / unknown: best match first when there is text, otherwise best rated.
            default -> hasText ? RELEVANCE + ", p.id DESC" : "p.rating DESC, p.num_reviews DESC, p.id DESC";
        };
    }

    private static boolean isAll(String v) {
        return v == null || v.isBlank() || v.trim().equalsIgnoreCase("all");
    }

    private static Double[] parseOptionalPriceRange(String price) {
        if (isAll(price)) return new Double[]{null, null};
        String[] parts = price.split("-");
        try {
            if (parts.length != 2) throw new NumberFormatException();
            return new Double[]{Double.valueOf(parts[0].trim()), Double.valueOf(parts[1].trim())};
        } catch (NumberFormatException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "price must be 'all' or 'min-max'");
        }
    }

    private static Double parseOptionalRating(String rating) {
        if (isAll(rating)) return null;
        try {
            return Double.valueOf(rating.trim());
        } catch (NumberFormatException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "rating must be 'all' or a number");
        }
    }

    // Combine two optional bounds, keeping the stricter one.
    private static Double tighter(Double a, Double b, boolean isMin) {
        if (a == null) return b;
        if (b == null) return a;
        return isMin ? Math.max(a, b) : Math.min(a, b);
    }

    public SearchResponseDto<ProductResponse> search(SearchRequestDto searchProduct) {

        double[] priceRange = parsePriceRange(searchProduct.getPrice());
        double minRating = parseMinRating(searchProduct.getRating());
        Sort sort = parseOrder(searchProduct.getOrder());
        PageRequest pageable = PageRequest.of(searchProduct.getPage() - 1, searchProduct.getSize(), sort);

        Page<Product> productPage = productRepository.searchByFilter(
                searchProduct.getQuery(),
                searchProduct.getCategory(),
                priceRange[0],
                priceRange[1],
                minRating,
                pageable
        );

        SearchResponseDto<ProductResponse> response = new SearchResponseDto<ProductResponse>();
        response.setProducts(productPage.getContent().stream().map(this::mapToProductResponse).collect(Collectors.toList()));
        response.setPage(searchProduct.getPage());
        response.setPages(productPage.getTotalPages());
        response.setCountProducts((int) productPage.getTotalElements());

        return response;
    }

    private double[] parsePriceRange(String price) {
        if (price == null || price.equals("all")) {
            return new double[]{0, Double.MAX_VALUE};
        }
        String[] parts = price.split("-");
        return new double[]{Double.parseDouble(parts[0]), Double.parseDouble(parts[1])};
    }

    private double parseMinRating(String rating) {
        if (rating == null || rating.equals("all")) {
            return 0;
        }
        return Double.parseDouble(rating);
    }

    private Sort parseOrder(String order) {
        if (order == null) return Sort.by(Sort.Direction.DESC, "id");
        return switch (order) {
            case "lowest"   -> Sort.by(Sort.Direction.ASC,  "price");
            case "highest"  -> Sort.by(Sort.Direction.DESC, "price");
            case "toprated" -> Sort.by(Sort.Direction.DESC, "rating");
            default         -> Sort.by(Sort.Direction.DESC, "id"); // featured, newest, or unknown
        };
    }

    public ProductResponse mapToProductResponse(Product product) {
        ProductResponse response = new ProductResponse();
        response.setId(product.getId());
        response.setName(product.getName());
        response.setPrice(product.getPrice());
        response.setImage(product.getImage());
        response.setSlug(product.getSlug());
        response.setRating(product.getRating());
        response.setNumReviews(product.getNumReviews());
        response.setCountInStock(product.getCountInStock());
        response.setCategory(product.getCategory());
        response.setDescription(product.getDescription());
        return response;
    }
}
