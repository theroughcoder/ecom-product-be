package be.ecom_backend.dto.response;

/** Number of products in one category; id is the category name (the admin dashboard reads id/count). */
public record CategoryCountResponse(String id, Long count) {
}
